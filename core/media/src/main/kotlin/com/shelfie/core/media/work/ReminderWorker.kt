package com.shelfie.core.media.work

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.media.ACTION_OPEN_SCREENSHOT_REMINDER
import com.shelfie.core.media.EXTRA_REMINDER_TOKEN
import com.shelfie.core.media.EXTRA_SCREENSHOT_ID
import com.shelfie.core.media.REMINDER_CHANNEL_ID
import com.shelfie.core.media.REMINDER_SCREENSHOT_ID_KEY
import com.shelfie.core.media.REMINDER_TARGET_EPOCH_SECONDS_KEY
import com.shelfie.core.media.R
import com.shelfie.core.media.ReminderNotificationAvailability
import com.shelfie.core.media.ReminderStateCoordinator
import com.shelfie.core.media.reminderNotificationAvailability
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
    private val reminderStateCoordinator: ReminderStateCoordinator,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val screenshotId = inputData.getLong(REMINDER_SCREENSHOT_ID_KEY, 0)
        val expectedReminderAt = inputData.getLong(
            REMINDER_TARGET_EPOCH_SECONDS_KEY,
            0,
        )
        if (screenshotId <= 0 || expectedReminderAt <= 0) return Result.failure()

        var notificationManager: NotificationManager? = null
        val outcome = reminderStateCoordinator.withLock {
            deliverCurrentReminder(
                verifyCurrent = {
                    dao.reminderMatches(screenshotId, expectedReminderAt)
                },
                notificationsAvailable = availability@{
                    val manager = applicationContext
                        .getSystemService(NotificationManager::class.java)
                        ?: return@availability false
                    notificationManager = manager
                    createReminderChannel(applicationContext, manager)
                    reminderNotificationAvailability(applicationContext) ==
                        ReminderNotificationAvailability.AVAILABLE
                },
                notify = {
                    val manager = checkNotNull(notificationManager)
                    val launchIntent = applicationContext.packageManager
                        .getLaunchIntentForPackage(applicationContext.packageName)
                        ?.let {
                            configureReminderLaunchIntent(
                                intent = it,
                                screenshotId = screenshotId,
                                reminderToken = expectedReminderAt,
                            )
                        }
                        ?: error("No launch Activity for reminder")
                    val contentIntent = PendingIntent.getActivity(
                        applicationContext,
                        reminderNotificationId(screenshotId),
                        launchIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )
                    manager.notify(
                        reminderNotificationId(screenshotId),
                        buildReminderNotification(applicationContext, contentIntent),
                    )
                },
                clearIfCurrent = {
                    dao.clearReminderIfMatches(screenshotId, expectedReminderAt)
                },
            )
        }

        return when (outcome) {
            ReminderDeliveryOutcome.SUCCESS -> Result.success()
            ReminderDeliveryOutcome.RETRY -> Result.retry()
        }
    }
}

/** Result of one delivery attempt after input validation. */
internal enum class ReminderDeliveryOutcome {
    SUCCESS,
    RETRY,
}

/**
 * Durable delivery order: verify, check availability, notify, then compare-and-clear.
 *
 * Any notification or infrastructure failure returns retry before persistence is
 * cleared. If the process dies after notify, the timestamp also remains; a retry uses
 * the same notification id with ONLY_ALERT_ONCE and then clears it. A worker replaced
 * before verification exits silently, while compare-and-clear protects a replacement
 * that happens during delivery.
 */
internal suspend fun deliverCurrentReminder(
    verifyCurrent: suspend () -> Boolean,
    notificationsAvailable: suspend () -> Boolean,
    notify: suspend () -> Unit,
    clearIfCurrent: suspend () -> Unit,
): ReminderDeliveryOutcome = try {
    if (!verifyCurrent()) {
        ReminderDeliveryOutcome.SUCCESS
    } else if (!notificationsAvailable()) {
        ReminderDeliveryOutcome.RETRY
    } else {
        notify()
        clearIfCurrent()
        ReminderDeliveryOutcome.SUCCESS
    }
} catch (error: CancellationException) {
    throw error
} catch (_: Throwable) {
    ReminderDeliveryOutcome.RETRY
}

/** Adds only the private route identity; notification copy remains screenshot-independent. */
internal fun configureReminderLaunchIntent(
    intent: Intent,
    screenshotId: Long,
    reminderToken: Long,
): Intent = intent.apply {
    action = ACTION_OPEN_SCREENSHOT_REMINDER
    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
    addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
    putExtra(EXTRA_SCREENSHOT_ID, screenshotId)
    putExtra(EXTRA_REMINDER_TOKEN, reminderToken)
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
        .setOnlyAlertOnce(true)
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
