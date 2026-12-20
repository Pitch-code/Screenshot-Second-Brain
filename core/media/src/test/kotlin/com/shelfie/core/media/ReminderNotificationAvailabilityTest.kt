package com.shelfie.core.media

import android.app.NotificationManager
import android.provider.Settings
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReminderNotificationAvailabilityTest {

    @Test
    fun `Android 13 missing permission uses only the runtime permission path`() {
        assertThat(
            evaluateReminderNotificationAvailability(
                sdkInt = 33,
                postNotificationsGranted = false,
                appNotificationsEnabled = false,
                existingChannelImportance = NotificationManager.IMPORTANCE_NONE,
            ),
        ).isEqualTo(ReminderNotificationAvailability.RUNTIME_PERMISSION_REQUIRED)
    }

    @Test
    fun `app and existing channel switches are both enforced`() {
        assertThat(
            evaluateReminderNotificationAvailability(
                sdkInt = 34,
                postNotificationsGranted = true,
                appNotificationsEnabled = false,
                existingChannelImportance = NotificationManager.IMPORTANCE_DEFAULT,
            ),
        ).isEqualTo(ReminderNotificationAvailability.APP_NOTIFICATIONS_DISABLED)
        assertThat(
            evaluateReminderNotificationAvailability(
                sdkInt = 34,
                postNotificationsGranted = true,
                appNotificationsEnabled = true,
                existingChannelImportance = NotificationManager.IMPORTANCE_NONE,
            ),
        ).isEqualTo(ReminderNotificationAvailability.CHANNEL_DISABLED)
    }

    @Test
    fun `missing channel is available and a disabled channel routes to channel settings`() {
        assertThat(
            evaluateReminderNotificationAvailability(
                sdkInt = 34,
                postNotificationsGranted = true,
                appNotificationsEnabled = true,
                existingChannelImportance = null,
            ),
        ).isEqualTo(ReminderNotificationAvailability.AVAILABLE)

        val context = RuntimeEnvironment.getApplication()
        val intent = reminderNotificationSettingsIntent(
            context,
            ReminderNotificationAvailability.CHANNEL_DISABLED,
        )
        assertThat(intent.action).isEqualTo(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
        assertThat(intent.getStringExtra(Settings.EXTRA_APP_PACKAGE))
            .isEqualTo(context.packageName)
        assertThat(intent.getStringExtra(Settings.EXTRA_CHANNEL_ID))
            .isEqualTo(REMINDER_CHANNEL_ID)
    }
}
