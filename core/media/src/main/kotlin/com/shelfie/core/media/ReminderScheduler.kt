package com.shelfie.core.media

import android.app.NotificationManager
import android.content.Context
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.await
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.media.work.ReminderWorker
import com.shelfie.core.media.work.reminderNotificationId
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** User-facing relative choices for a one-time, fully local reminder. */
enum class ReminderPreset {
    TOMORROW,
    ONE_WEEK,
    ONE_MONTH,
}

/**
 * Calculates preset targets in local calendar time.
 *
 * Calendar arithmetic keeps “one month” honest and preserves the local wall-clock
 * time across daylight-saving changes instead of treating every month as 30 days.
 */
fun reminderTargetEpochSeconds(
    preset: ReminderPreset,
    nowEpochSeconds: Long,
    zoneId: ZoneId = ZoneId.systemDefault(),
): Long {
    val now = Instant.ofEpochSecond(nowEpochSeconds).atZone(zoneId)
    return when (preset) {
        ReminderPreset.TOMORROW -> now.plusDays(1)
        ReminderPreset.ONE_WEEK -> now.plusWeeks(1)
        ReminderPreset.ONE_MONTH -> now.plusMonths(1)
    }.toEpochSecond()
}

/** WorkManager accepts zero delay, which makes restored past reminders run promptly. */
fun reminderInitialDelayMillis(targetEpochSeconds: Long, nowEpochSeconds: Long): Long {
    val delaySeconds = (targetEpochSeconds - nowEpochSeconds).coerceAtLeast(0)
    return if (delaySeconds > Long.MAX_VALUE / 1_000L) {
        Long.MAX_VALUE
    } else {
        delaySeconds * 1_000L
    }
}

/** One immutable WorkManager generation per screenshot and persisted target. */
fun reminderWorkName(screenshotId: Long, targetEpochSeconds: Long): String =
    "shelfie_reminder_${screenshotId}_$targetEpochSeconds"

/** Groups every generation owned by one screenshot for removal and deletion cleanup. */
fun reminderOwnerTag(screenshotId: Long): String = "shelfie_reminder_owner_$screenshotId"

/** Pure request facts, kept separate from WorkManager so timing is unit-testable. */
data class ReminderScheduleSpec(
    val screenshotId: Long,
    val targetEpochSeconds: Long,
    val nowEpochSeconds: Long,
) {
    init {
        require(screenshotId > 0) { "A reminder needs a persisted screenshot id" }
        require(targetEpochSeconds > 0) { "A reminder needs a positive target" }
    }

    val uniqueWorkName: String = reminderWorkName(screenshotId, targetEpochSeconds)
    val ownerTag: String = reminderOwnerTag(screenshotId)
    val initialDelayMillis: Long = reminderInitialDelayMillis(
        targetEpochSeconds = targetEpochSeconds,
        nowEpochSeconds = nowEpochSeconds,
    )
}

/** Injectable WorkManager boundary used to control enqueue races in unit tests. */
interface ReminderWorkOperations {
    suspend fun enqueue(spec: ReminderScheduleSpec)
    suspend fun cancelGeneration(screenshotId: Long, targetEpochSeconds: Long)
    suspend fun cancelNotification(screenshotId: Long)
    suspend fun cancelAll(screenshotId: Long)
}

/** Production WorkManager implementation of [ReminderWorkOperations]. */
@Singleton
class AndroidReminderWorkOperations @Inject constructor(
    @ApplicationContext context: Context,
) : ReminderWorkOperations {
    private val workManager = WorkManager.getInstance(context)
    private val notificationManager = context.getSystemService(NotificationManager::class.java)

    override suspend fun enqueue(spec: ReminderScheduleSpec) {
        workManager.enqueueUniqueWork(
            spec.uniqueWorkName,
            ExistingWorkPolicy.KEEP,
            reminderRequest(spec),
        ).await()
    }

    override suspend fun cancelGeneration(screenshotId: Long, targetEpochSeconds: Long) {
        workManager.cancelUniqueWork(reminderWorkName(screenshotId, targetEpochSeconds)).await()
    }

    override suspend fun cancelNotification(screenshotId: Long) {
        notificationManager?.cancel(reminderNotificationId(screenshotId))
    }

    override suspend fun cancelAll(screenshotId: Long) {
        try {
            workManager.cancelAllWorkByTag(reminderOwnerTag(screenshotId)).await()
        } finally {
            cancelNotification(screenshotId)
        }
    }

    private fun reminderRequest(spec: ReminderScheduleSpec): OneTimeWorkRequest =
        OneTimeWorkRequestBuilder<ReminderWorker>()
            .addTag(spec.ownerTag)
            .setInitialDelay(spec.initialDelayMillis, TimeUnit.MILLISECONDS)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
                    .build(),
            )
            .setInputData(
                Data.Builder()
                    .putLong(REMINDER_SCREENSHOT_ID_KEY, spec.screenshotId)
                    .putLong(REMINDER_TARGET_EPOCH_SECONDS_KEY, spec.targetEpochSeconds)
                    .build(),
            )
            .build()
}

/**
 * Process-local ordering boundary shared by reminder state changes, delivery, and deletion.
 * Shelfie has no multi-process components; moving work to another process would require a
 * Room-backed generation claim instead.
 */
@Singleton
class ReminderStateCoordinator @Inject constructor() {
    private val mutex = Mutex()

    suspend fun <T> withLock(block: suspend () -> T): T = mutex.withLock { block() }
}

/**
 * Persists and schedules ordinary one-time WorkManager reminders.
 *
 * Every target has its own immutable work name. A replacement is enqueued before Room
 * changes, so an enqueue failure cannot destroy the prior reminder. Room remains the
 * authority: uncancelled old or partially-enqueued new generations stay silent when their
 * target no longer matches. The scheduler mutex also prevents reconciliation cleanup from
 * running after a newer user action.
 */
@Singleton
class ReminderScheduler @Inject constructor(
    private val dao: ScreenshotDao,
    private val workOperations: ReminderWorkOperations,
    private val stateCoordinator: ReminderStateCoordinator,
) {
    private val operationMutex = Mutex()

    /** Returns false only when the screenshot is no longer live. */
    suspend fun setReminder(
        screenshotId: Long,
        targetEpochSeconds: Long,
        nowEpochSeconds: Long = System.currentTimeMillis() / 1_000,
    ): Boolean {
        require(targetEpochSeconds > nowEpochSeconds) {
            "New reminders must be in the future"
        }
        val spec = ReminderScheduleSpec(
            screenshotId = screenshotId,
            targetEpochSeconds = targetEpochSeconds,
            nowEpochSeconds = nowEpochSeconds,
        )

        return operationMutex.withLock operation@{
            var previousTarget: Long? = null
            var enqueueAttempted = false
            var committed = false

            try {
                val rowExisted = stateCoordinator.withLock state@{
                    val row = dao.entityById(screenshotId)
                        ?.takeUnless { it.isDeleted }
                        ?: return@state false
                    previousTarget = row.reminderAt

                    // A generation-specific KEEP never removes the previous request.
                    // If await is cancelled after WorkManager accepted it, Room still
                    // rejects that generation until the commit below succeeds.
                    enqueueAttempted = true
                    workOperations.enqueue(spec)

                    // Once enqueue returned, finish notification cleanup and the
                    // authoritative Room commit even if the UI coroutine is cancelled.
                    // The state lock keeps the new worker from posting between them.
                    withContext(NonCancellable) {
                        cancelVisibleNotificationsBeforeStateChange(listOf(screenshotId))
                        committed = dao.setReminderAt(screenshotId, targetEpochSeconds) == 1
                    }
                    committed
                }

                if (!rowExisted) {
                    cancelUncommittedGeneration(
                        enqueueAttempted = enqueueAttempted,
                        committed = committed,
                        screenshotId = screenshotId,
                        targetEpochSeconds = targetEpochSeconds,
                        previousTarget = previousTarget,
                    )
                    return@operation false
                }
            } catch (error: CancellationException) {
                cancelUncommittedGeneration(
                    enqueueAttempted = enqueueAttempted,
                    committed = committed,
                    screenshotId = screenshotId,
                    targetEpochSeconds = targetEpochSeconds,
                    previousTarget = previousTarget,
                )
                throw error
            } catch (error: Throwable) {
                cancelUncommittedGeneration(
                    enqueueAttempted = enqueueAttempted,
                    committed = committed,
                    screenshotId = screenshotId,
                    targetEpochSeconds = targetEpochSeconds,
                    previousTarget = previousTarget,
                )
                throw error
            }

            // Work cancellation is cleanup only. The new Room target and generation are
            // already consistent, and any surviving old worker fails its target check.
            previousTarget
                ?.takeIf { it != targetEpochSeconds }
                ?.let { oldTarget ->
                    try {
                        workOperations.cancelGeneration(screenshotId, oldTarget)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Throwable) {
                        // Stale work is harmless because Room owns delivery eligibility.
                    }
                }
            true
        }
    }

    /**
     * Clears persistence before cancelling all generations. A request that survives a
     * cancellation failure is harmless because the worker checks Room while holding the
     * same state coordinator.
     */
    suspend fun removeReminder(screenshotId: Long): Boolean = operationMutex.withLock {
        val rowExisted = stateCoordinator.withLock {
            cancelVisibleNotificationsBeforeStateChange(listOf(screenshotId))
            dao.setReminderAt(screenshotId, null) == 1
        }
        try {
            workOperations.cancelAll(screenshotId)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            // Persistence is authoritative. Every stale worker now fails verification.
        }
        rowExisted
    }

    /**
     * Retracts posted notifications before a caller removes their authoritative Room
     * state. Callers hold [ReminderStateCoordinator], so a worker cannot post between
     * this cancellation and the following mutation.
     */
    internal suspend fun cancelVisibleNotificationsBeforeStateChange(ids: List<Long>) {
        withContext(NonCancellable) {
            ids.distinct().forEach { screenshotId ->
                workOperations.cancelNotification(screenshotId)
            }
        }
    }

    /**
     * Cancels delayed work after deletion has atomically cleared reminder metadata.
     * The caller's deletion lock keeps Undo from racing this best-effort cleanup.
     */
    internal suspend fun cancelWorkForDeletedScreenshots(ids: List<Long>) {
        operationMutex.withLock {
            ids.distinct().forEach { screenshotId ->
                try {
                    workOperations.cancelAll(screenshotId)
                } catch (_: Throwable) {
                    // The deleted row is authoritative, so stale work stays silent.
                }
            }
        }
    }

    /**
     * Repairs requests after app-data restore, WorkManager database loss, or a crash
     * between durable enqueue and Room commit. KEEP is idempotent for the same target,
     * and the operation mutex ensures a stale snapshot cannot run after a user action.
     */
    suspend fun reconcilePersistedReminders(
        nowEpochSeconds: Long = System.currentTimeMillis() / 1_000,
    ): Int = operationMutex.withLock {
        var enqueued = 0
        for (reminder in dao.persistedReminders()) {
            try {
                workOperations.enqueue(
                    ReminderScheduleSpec(
                        screenshotId = reminder.id,
                        targetEpochSeconds = reminder.reminderAt,
                        nowEpochSeconds = nowEpochSeconds,
                    ),
                )
                enqueued++
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                // One broken WorkManager row must not block repair for every other
                // screenshot. The persisted reminder remains for the next startup.
            }
        }
        enqueued
    }

    private suspend fun cancelUncommittedGeneration(
        enqueueAttempted: Boolean,
        committed: Boolean,
        screenshotId: Long,
        targetEpochSeconds: Long,
        previousTarget: Long?,
    ) {
        if (!enqueueAttempted || committed || previousTarget == targetEpochSeconds) return
        withContext(NonCancellable) {
            try {
                workOperations.cancelGeneration(screenshotId, targetEpochSeconds)
            } catch (_: Throwable) {
                // Room still points to the previous target. This generation is stale
                // even when WorkManager accepted it before reporting a failure.
            }
        }
    }
}

internal const val REMINDER_SCREENSHOT_ID_KEY = "screenshot_id"
internal const val REMINDER_TARGET_EPOCH_SECONDS_KEY = "reminder_target_epoch_seconds"
