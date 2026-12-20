package com.shelfie.core.media.work

import android.app.Notification
import android.app.PendingIntent
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.media.ACTION_OPEN_SCREENSHOT_REMINDER
import com.shelfie.core.media.EXTRA_REMINDER_TOKEN
import com.shelfie.core.media.EXTRA_SCREENSHOT_ID
import com.shelfie.core.media.R
import com.shelfie.core.media.REMINDER_ACTIVITY_ALIAS_CLASS_NAME
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReminderNotificationPrivacyTest {

    @Test
    fun `notification copy is generic and independent of private screenshot fields`() {
        val context = RuntimeEnvironment.getApplication()
        val content = reminderNotificationContent(context)
        val rendered = "${content.title} ${content.text}"

        assertThat(content.title).isEqualTo(context.getString(R.string.reminder_notification_title))
        assertThat(content.text).isEqualTo(context.getString(R.string.reminder_notification_text))
        listOf(
            "private note 9482",
            "one-time password",
            "PAYMENTS",
            "₹1,240",
            "Screenshot_2026.png",
            "content://private/thumbnail",
        ).forEach { privateValue ->
            assertThat(rendered).doesNotContain(privateValue)
        }
    }

    @Test
    fun `built notification is private generic and carries no image`() {
        val context = RuntimeEnvironment.getApplication()
        val pendingIntent = PendingIntent.getActivity(
            context,
            1,
            Intent("com.shelfie.test.OPEN").setPackage(context.packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = buildReminderNotification(context, pendingIntent)
        val content = reminderNotificationContent(context)

        assertThat(notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            .isEqualTo(content.title)
        assertThat(notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            .isEqualTo(content.text)
        assertThat(notification.visibility).isEqualTo(NotificationCompat.VISIBILITY_PRIVATE)
        assertThat(notification.flags and Notification.FLAG_ONLY_ALERT_ONCE).isNotEqualTo(0)
        assertThat(notification.largeIcon).isNull()
        assertThat(notification.contentView).isNull()
        assertThat(notification.bigContentView).isNull()
    }

    @Test
    fun `launch intent carries only the exact private reminder route`() {
        val screenshotId = 42L
        val reminderToken = 1_000L
        val packageName = "com.pitchcode.shelfie.debug"
        val intent = configureReminderLaunchIntent(
            intent = Intent(),
            packageName = packageName,
            screenshotId = screenshotId,
            reminderToken = reminderToken,
        )

        assertThat(intent.component?.packageName).isEqualTo(packageName)
        assertThat(intent.component?.className).isEqualTo(REMINDER_ACTIVITY_ALIAS_CLASS_NAME)
        assertThat(intent.action).isEqualTo(ACTION_OPEN_SCREENSHOT_REMINDER)
        assertThat(intent.getLongExtra(EXTRA_SCREENSHOT_ID, 0L)).isEqualTo(screenshotId)
        assertThat(intent.getLongExtra(EXTRA_REMINDER_TOKEN, 0L)).isEqualTo(reminderToken)
        assertThat(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK).isNotEqualTo(0)
        assertThat(intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP).isNotEqualTo(0)
        assertThat(intent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP).isNotEqualTo(0)
    }
}
