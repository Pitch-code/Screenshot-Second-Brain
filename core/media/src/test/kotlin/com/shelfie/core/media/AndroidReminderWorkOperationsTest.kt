package com.shelfie.core.media

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.media.work.buildReminderNotification
import com.shelfie.core.media.work.createReminderChannel
import com.shelfie.core.media.work.reminderNotificationId
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidReminderWorkOperationsTest {

    @Test
    fun `generations coexist idempotently and owner cancellation reaches all work`() = runTest {
        val context: Context = RuntimeEnvironment.getApplication()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        val manager = WorkManager.getInstance(context)
        val operations = AndroidReminderWorkOperations(context)
        val old = ReminderScheduleSpec(
            screenshotId = 42L,
            targetEpochSeconds = 2_000L,
            nowEpochSeconds = 1_000L,
        )
        val replacement = ReminderScheduleSpec(
            screenshotId = 42L,
            targetEpochSeconds = 3_000L,
            nowEpochSeconds = 1_000L,
        )

        operations.enqueue(old)
        operations.enqueue(replacement)
        operations.enqueue(old)

        assertThat(manager.getWorkInfosForUniqueWork(old.uniqueWorkName).get()).hasSize(1)
        assertThat(manager.getWorkInfosForUniqueWork(replacement.uniqueWorkName).get()).hasSize(1)
        assertThat(manager.getWorkInfosByTag(old.ownerTag).get()).hasSize(2)

        operations.cancelGeneration(old.screenshotId, old.targetEpochSeconds)
        assertThat(manager.getWorkInfosForUniqueWork(old.uniqueWorkName).get().single().state)
            .isEqualTo(WorkInfo.State.CANCELLED)
        assertThat(
            manager.getWorkInfosForUniqueWork(replacement.uniqueWorkName).get().single().state,
        ).isEqualTo(WorkInfo.State.ENQUEUED)

        val notificationManager = context.getSystemService(NotificationManager::class.java)
        createReminderChannel(context, notificationManager)
        val contentIntent = PendingIntent.getActivity(
            context,
            42,
            Intent("com.shelfie.test.REMINDER"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        notificationManager.notify(
            reminderNotificationId(replacement.screenshotId),
            buildReminderNotification(context, contentIntent),
        )
        assertThat(
            notificationManager.activeNotifications.map { it.id },
        ).contains(reminderNotificationId(replacement.screenshotId))

        operations.cancelAll(replacement.screenshotId)
        assertThat(
            manager.getWorkInfosForUniqueWork(replacement.uniqueWorkName).get().single().state,
        ).isEqualTo(WorkInfo.State.CANCELLED)
        assertThat(
            notificationManager.activeNotifications.map { it.id },
        ).doesNotContain(reminderNotificationId(replacement.screenshotId))
    }
}
