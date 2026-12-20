package com.shelfie.feature.detail

import com.google.common.truth.Truth.assertThat
import com.shelfie.core.media.MAX_USER_NOTE_LENGTH
import com.shelfie.core.media.ReminderPreset
import org.junit.Test

class DetailUsageReminderTest {

    @Test
    fun `same loaded id does not record another open`() {
        assertThat(isNewScreenshotLoad(currentId = null, requestedId = 7)).isTrue()
        assertThat(isNewScreenshotLoad(currentId = 7, requestedId = 7)).isFalse()
        assertThat(isNewScreenshotLoad(currentId = 7, requestedId = 8)).isTrue()
        assertThat(isNewScreenshotLoad(currentId = 8, requestedId = 7)).isTrue()
    }

    @Test
    fun `note draft is capped before entering state`() {
        val oversized = "x".repeat(MAX_USER_NOTE_LENGTH + 25)

        assertThat(limitNoteDraft(oversized)).hasLength(MAX_USER_NOTE_LENGTH)
        assertThat(limitNoteDraft("short note")).isEqualTo("short note")
    }

    @Test
    fun `Android 13 denial requests permission but older Android schedules directly`() {
        assertThat(
            reminderPermissionAction(
                sdkInt = 33,
                notificationPermissionGranted = false,
            ),
        ).isEqualTo(ReminderPermissionAction.REQUEST_PERMISSION)
        assertThat(
            reminderPermissionAction(
                sdkInt = 32,
                notificationPermissionGranted = false,
            ),
        ).isEqualTo(ReminderPermissionAction.SCHEDULE)
        assertThat(
            reminderPermissionAction(
                sdkInt = 33,
                notificationPermissionGranted = true,
            ),
        ).isEqualTo(ReminderPermissionAction.SCHEDULE)
    }

    @Test
    fun `denied permission result cannot release pending reminder for scheduling`() {
        assertThat(
            reminderPresetAfterPermissionResult(ReminderPreset.ONE_WEEK, granted = false),
        ).isNull()
        assertThat(
            reminderPresetAfterPermissionResult(ReminderPreset.ONE_WEEK, granted = true),
        ).isEqualTo(ReminderPreset.ONE_WEEK)
    }
}
