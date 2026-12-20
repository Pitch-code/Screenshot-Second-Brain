package com.shelfie.core.media

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/** Why a screenshot reminder can or cannot currently produce a notification. */
enum class ReminderNotificationAvailability {
    AVAILABLE,
    RUNTIME_PERMISSION_REQUIRED,
    APP_NOTIFICATIONS_DISABLED,
    CHANNEL_DISABLED,
}

/**
 * One availability decision shared by Detail and the delivery worker.
 *
 * Permission comes first so Android 13+ can use the runtime permission flow. App-wide
 * and channel-level switches require Android Settings instead; requesting the runtime
 * permission cannot change either one.
 */
fun reminderNotificationAvailability(context: Context): ReminderNotificationAvailability {
    val sdkInt = Build.VERSION.SDK_INT
    val permissionGranted = sdkInt < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    val appNotificationsEnabled = NotificationManagerCompat.from(context)
        .areNotificationsEnabled()
    val channelImportance = if (sdkInt >= Build.VERSION_CODES.O) {
        context.getSystemService(NotificationManager::class.java)
            ?.getNotificationChannel(REMINDER_CHANNEL_ID)
            ?.importance
    } else {
        null
    }

    return evaluateReminderNotificationAvailability(
        sdkInt = sdkInt,
        postNotificationsGranted = permissionGranted,
        appNotificationsEnabled = appNotificationsEnabled,
        existingChannelImportance = channelImportance,
    )
}

internal fun evaluateReminderNotificationAvailability(
    sdkInt: Int,
    postNotificationsGranted: Boolean,
    appNotificationsEnabled: Boolean,
    existingChannelImportance: Int?,
): ReminderNotificationAvailability = when {
    sdkInt >= Build.VERSION_CODES.TIRAMISU && !postNotificationsGranted ->
        ReminderNotificationAvailability.RUNTIME_PERMISSION_REQUIRED

    !appNotificationsEnabled ->
        ReminderNotificationAvailability.APP_NOTIFICATIONS_DISABLED

    sdkInt >= Build.VERSION_CODES.O &&
        existingChannelImportance == NotificationManager.IMPORTANCE_NONE ->
        ReminderNotificationAvailability.CHANNEL_DISABLED

    else -> ReminderNotificationAvailability.AVAILABLE
}

/** Opens the narrowest Android notification settings screen available for the cause. */
fun reminderNotificationSettingsIntent(
    context: Context,
    availability: ReminderNotificationAvailability,
): Intent {
    val channelDisabled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
        availability == ReminderNotificationAvailability.CHANNEL_DISABLED
    return Intent(
        if (channelDisabled) {
            Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS
        } else {
            Settings.ACTION_APP_NOTIFICATION_SETTINGS
        },
    ).apply {
        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        if (channelDisabled) putExtra(Settings.EXTRA_CHANNEL_ID, REMINDER_CHANNEL_ID)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

internal const val REMINDER_CHANNEL_ID = "screenshot_reminders"
