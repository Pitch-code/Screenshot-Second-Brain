package com.shelfie.core.media.work

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.media.REMINDER_SCREENSHOT_ID_KEY
import com.shelfie.core.media.REMINDER_TARGET_EPOCH_SECONDS_KEY
import com.shelfie.core.media.R
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException

/**
 * Delivers one generic, offline reminder.
 *
 * Only the row id and expected timestamp enter this worker. Notification text never
 * receives the screenshot image, OCR, note, category, filename, or extracted value.
 */
@HiltWorker
class ReminderWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val dao: ScreenshotDao,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val screenshotId = inputData.getLong(REMINDER_SCREENSHOT_ID_KEY, 0)
        val expectedReminderAt = inputData.getLong(
            REMINDER_TARGET_EPOCH_SECONDS_KEY,
            0,
        )
        if (screenshotId <= 0 || expectedReminderAt <= 0) return Result.failure()

        // Permission can be revoked after scheduling. Do not retry forever or retain
        // a reminder that can no longer be delivered.
        if (!notificationsAllowed(applicationContext)) {
            dao.clearReminderIfMatches(screenshotId, expectedReminderAt)
            return Result.success()
        }

        val launchIntent = applicationContext.packageManager
            .getLaunchIntentForPackage(applicationContext.packageName)
            ?.apply {
                addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP)
                addFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            ?: return Result.retry()

        val notificationManager = applicationContext.getSystemService(NotificationManager::class.java)
            ?: return Result.retry()
        createReminderChannel(applicationContext, notificationManager)

        val contentIntent = PendingIntent.getActivity(
            applicationContext,
            reminderNotificationId(screenshotId),
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = buildReminderNotification(applicationContext, contentIntent)

        return try {
            // A worker replaced by a newer reminder claims zero rows and stays silent.
            // Clearing before notify chooses at-most-once delivery and prevents a
            // database/worker restore loop after the reminder has fired.
            if (dao.claimReminderForDelivery(screenshotId, expectedReminderAt) != 1) {
                dao.clearReminderIfMatches(screenshotId, expectedReminderAt)
                return Result.success()
            }
            notificationManager.notify(reminderNotificationId(screenshotId), notification)
            Result.success()
        } catch (error: CancellationException) {
            throw error
        } catch (_: SecurityException) {
            // Permission may have changed between the check and notify. Persistence
            // was already cleared, so retrying would only create a loop.
            Result.success()
        } catch (_: Throwable) {
            // The reminder has already been claimed. Retrying could notify twice.
            Result.success()
        }
    }
}

/** Generic copy is intentionally independent of screenshot data. */
internal data class ReminderNotificationContent(
    val title: String,
    val text: String,
)

internal fun reminderNotificationContent(context: Context): ReminderNotificationContent =
    ReminderNotificationContent(
        title = context.getString(R.string.reminder_notification_title),
        text = context.getString(R.string.reminder_notification_text),
    )

internal fun buildReminderNotification(
    context: Context,
    contentIntent: PendingIntent,
): Notification {
    val copy = reminderNotificationContent(context)
    val publicVersion = NotificationCompat.Builder(context, REMINDER_CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_shelfie_reminder)
        .setContentTitle(copy.title)
        .setContentText(copy.text)
        .build()

    return NotificationCompat.Builder(context, REMINDER_CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_shelfie_reminder)
        .setContentTitle(copy.title)
        .setContentText(copy.text)
        .setContentIntent(contentIntent)
        .setAutoCancel(true)
        .setOnlyAlertOnce(true)
        .setCategory(NotificationCompat.CATEGORY_REMINDER)
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setPublicVersion(publicVersion)
        .build()
}

internal fun createReminderChannel(context: Context, manager: NotificationManager) {
    val channel = NotificationChannel(
        REMINDER_CHANNEL_ID,
        context.getString(R.string.reminder_channel_name),
        NotificationManager.IMPORTANCE_DEFAULT,
    ).apply {
        description = context.getString(R.string.reminder_channel_description)
        lockscreenVisibility = Notification.VISIBILITY_PRIVATE
    }
    manager.createNotificationChannel(channel)
}

internal fun reminderNotificationId(screenshotId: Long): Int {
    val folded = (screenshotId xor (screenshotId ushr 32)).toInt()
    return if (folded == 0) 1 else folded
}

private fun notificationsAllowed(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED

internal const val REMINDER_CHANNEL_ID = "screenshot_reminders"
