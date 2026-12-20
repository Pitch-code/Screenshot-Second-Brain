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

/**
 * Persists and schedules ordinary one-time WorkManager reminders.
 *
 * No exact alarm or network capability is involved. Each screenshot owns one unique
 * request. User rescheduling and startup repair use REPLACE, recalculating only the
 * remaining delay to the same persisted wall-clock target.
 */
@Singleton
class ReminderScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: ScreenshotDao,
) {
    private val workManager: WorkManager get() = WorkManager.getInstance(context)

    /** Returns false only when the screenshot is no longer live. */
    suspend fun setReminder(
        screenshotId: Long,
        targetEpochSeconds: Long,
        nowEpochSeconds: Long = System.currentTimeMillis() / 1_000,
    ): Boolean {
        require(targetEpochSeconds > nowEpochSeconds) {
            "New reminders must be in the future"
        }
        if (dao.setReminderAt(screenshotId, targetEpochSeconds) != 1) return false

        return try {
            enqueue(
                spec = ReminderScheduleSpec(
                    screenshotId = screenshotId,
                    targetEpochSeconds = targetEpochSeconds,
                    nowEpochSeconds = nowEpochSeconds,
                ),
                policy = ExistingWorkPolicy.REPLACE,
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

    /**
     * Clears persistence first. Any request that survives a cancellation failure is
     * harmless because the worker compare-and-clears the same persisted timestamp.
     */
    suspend fun removeReminder(screenshotId: Long): Boolean {
        val rowExisted = dao.setReminderAt(screenshotId, null) == 1
        try {
            workManager.cancelUniqueWork(reminderWorkName(screenshotId)).await()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            // Persistence is authoritative. A stale worker will claim zero rows.
        }
        return rowExisted
    }

    /**
     * Repairs requests after app-data restore, WorkManager database loss, or a crash
     * between Room persistence and enqueue. REPLACE is safe here because the request
     * uses the remaining delay to the unchanged persisted target, not a fresh preset
     * duration. Past targets receive zero delay.
     */
    suspend fun reconcilePersistedReminders(
        nowEpochSeconds: Long = System.currentTimeMillis() / 1_000,
    ): Int {
        var enqueued = 0
        for (reminder in dao.persistedReminders()) {
            try {
                enqueue(
                    spec = ReminderScheduleSpec(
                        screenshotId = reminder.id,
                        targetEpochSeconds = reminder.reminderAt,
                        nowEpochSeconds = nowEpochSeconds,
                    ),
                    policy = ExistingWorkPolicy.REPLACE,
                )
                enqueued++
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                // One broken WorkManager row must not block repair for every other
                // screenshot. The persisted reminder remains for the next startup.
            }
        }
        return enqueued
    }

    private suspend fun enqueue(spec: ReminderScheduleSpec, policy: ExistingWorkPolicy) {
        workManager.enqueueUniqueWork(
            spec.uniqueWorkName,
            policy,
            reminderRequest(spec),
        ).await()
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

internal const val REMINDER_SCREENSHOT_ID_KEY = "screenshot_id"
internal const val REMINDER_TARGET_EPOCH_SECONDS_KEY = "reminder_target_epoch_seconds"
