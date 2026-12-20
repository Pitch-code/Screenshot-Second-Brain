package com.shelfie.core.media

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
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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

/** Stable one-work-per-screenshot identity. */
fun reminderWorkName(screenshotId: Long): String = "shelfie_reminder_$screenshotId"

/** Pure request facts, kept separate from WorkManager so timing is unit-testable. */
data class ReminderScheduleSpec(
    val screenshotId: Long,
    val targetEpochSeconds: Long,
    val nowEpochSeconds: Long,
) {
    init {
        require(screenshotId > 0) { "A reminder needs a persisted screenshot id" }
    }

    val uniqueWorkName: String = reminderWorkName(screenshotId)
    val initialDelayMillis: Long = reminderInitialDelayMillis(
        targetEpochSeconds = targetEpochSeconds,
        nowEpochSeconds = nowEpochSeconds,
    )
}

/** Injectable WorkManager boundary used to control enqueue races in unit tests. */
interface ReminderWorkOperations {
    suspend fun replace(spec: ReminderScheduleSpec)
    suspend fun cancel(screenshotId: Long)
}

/** Production WorkManager implementation of [ReminderWorkOperations]. */
@Singleton
class AndroidReminderWorkOperations @Inject constructor(
    @ApplicationContext context: Context,
) : ReminderWorkOperations {
    private val workManager = WorkManager.getInstance(context)

    override suspend fun replace(spec: ReminderScheduleSpec) {
        workManager.enqueueUniqueWork(
            spec.uniqueWorkName,
            ExistingWorkPolicy.REPLACE,
            reminderRequest(spec),
        ).await()
    }

    override suspend fun cancel(screenshotId: Long) {
        workManager.cancelUniqueWork(reminderWorkName(screenshotId)).await()
    }

    private fun reminderRequest(spec: ReminderScheduleSpec): OneTimeWorkRequest =
        OneTimeWorkRequestBuilder<ReminderWorker>()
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
 * Persists and schedules ordinary one-time WorkManager reminders.
 *
 * No exact alarm or network capability is involved. Each screenshot owns one unique
 * request. A single mutex covers each Room mutation/snapshot and its corresponding
 * WorkManager operation. Reconciliation therefore cannot read an old target, pause,
 * and replace work that a newer user action has already enqueued.
 */
@Singleton
class ReminderScheduler @Inject constructor(
    private val dao: ScreenshotDao,
    private val workOperations: ReminderWorkOperations,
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
        return operationMutex.withLock {
            if (dao.setReminderAt(screenshotId, targetEpochSeconds) != 1) return@withLock false

            try {
                workOperations.replace(
                    ReminderScheduleSpec(
                        screenshotId = screenshotId,
                        targetEpochSeconds = targetEpochSeconds,
                        nowEpochSeconds = nowEpochSeconds,
                    ),
                )
                true
            } catch (error: CancellationException) {
                dao.clearReminderIfMatches(screenshotId, targetEpochSeconds)
                throw error
            } catch (error: Throwable) {
                // Do not leave UI-visible persisted state that has no durable request.
                dao.clearReminderIfMatches(screenshotId, targetEpochSeconds)
                throw error
            }
        }
    }

    /**
     * Clears persistence first. Any request that survives a cancellation failure is
     * harmless because the worker verifies the persisted timestamp before notifying.
     */
    suspend fun removeReminder(screenshotId: Long): Boolean = operationMutex.withLock {
        val rowExisted = dao.setReminderAt(screenshotId, null) == 1
        try {
            workOperations.cancel(screenshotId)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            // Persistence is authoritative. A stale worker will find no matching row.
        }
        rowExisted
    }

    /**
     * Repairs requests after app-data restore, WorkManager database loss, or a crash
     * between Room persistence and enqueue. The snapshot is taken while holding the
     * same mutex as user set/remove operations, so stale repair can never run last.
     */
    suspend fun reconcilePersistedReminders(
        nowEpochSeconds: Long = System.currentTimeMillis() / 1_000,
    ): Int = operationMutex.withLock {
        var enqueued = 0
        for (reminder in dao.persistedReminders()) {
            try {
                workOperations.replace(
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
}

internal const val REMINDER_SCREENSHOT_ID_KEY = "screenshot_id"
internal const val REMINDER_TARGET_EPOCH_SECONDS_KEY = "reminder_target_epoch_seconds"
