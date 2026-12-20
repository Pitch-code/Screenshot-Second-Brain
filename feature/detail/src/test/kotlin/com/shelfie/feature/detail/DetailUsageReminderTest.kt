package com.shelfie.feature.detail

import com.google.common.truth.Truth.assertThat
import com.shelfie.core.media.MAX_USER_NOTE_LENGTH
import com.shelfie.core.media.ReminderNotificationAvailability
import org.junit.Test

class DetailUsageReminderTest {

    @Test
    fun `recomposition and Detail data load do not add an open`() {
        val presentation = ViewerPresentationOpenTracker()

        assertThat(presentation.shouldRecordOpen(7)).isTrue()
        assertThat(presentation.shouldRecordOpen(7)).isFalse()
        assertThat(isNewScreenshotDataLoad(currentId = 7, requestedId = 7)).isFalse()
        assertThat(presentation.shouldRecordOpen(7)).isFalse()
    }

    @Test
    fun `Activity recreation preserves the counted presentation`() {
        val beforeRecreation = ViewerPresentationOpenTracker()
        assertThat(beforeRecreation.shouldRecordOpen(7)).isTrue()

        val restored = ViewerPresentationOpenTracker(
            checkNotNull(beforeRecreation.snapshotForSave()),
        )

        assertThat(restored.shouldRecordOpen(7)).isFalse()
        assertThat(restored.shouldRecordOpen(8)).isTrue()
    }

    @Test
    fun `dismiss and reopen same id records once in each presentation`() {
        val firstPresentation = ViewerPresentationOpenTracker()
        assertThat(firstPresentation.shouldRecordOpen(7)).isTrue()
        assertThat(firstPresentation.shouldRecordOpen(7)).isFalse()

        val reopenedPresentation = ViewerPresentationOpenTracker()
        assertThat(reopenedPresentation.shouldRecordOpen(7)).isTrue()
        assertThat(reopenedPresentation.shouldRecordOpen(7)).isFalse()
    }

    @Test
    fun `changing screenshot id records each newly presented id`() {
        val presentation = ViewerPresentationOpenTracker()

        assertThat(presentation.shouldRecordOpen(7)).isTrue()
        assertThat(presentation.shouldRecordOpen(8)).isTrue()
        assertThat(presentation.shouldRecordOpen(8)).isFalse()
        assertThat(presentation.shouldRecordOpen(7)).isTrue()
    }

    @Test
    fun `data loading remains independently keyed by screenshot id`() {
        assertThat(isNewScreenshotDataLoad(currentId = null, requestedId = 7)).isTrue()
        assertThat(isNewScreenshotDataLoad(currentId = 7, requestedId = 7)).isFalse()
        assertThat(isNewScreenshotDataLoad(currentId = 7, requestedId = 8)).isTrue()
    }

    @Test
    fun `note draft is capped before entering state`() {
        val oversized = "x".repeat(MAX_USER_NOTE_LENGTH + 25)

        assertThat(limitNoteDraft(oversized)).hasLength(MAX_USER_NOTE_LENGTH)
        assertThat(limitNoteDraft("short note")).isEqualTo("short note")
    }

    @Test
    fun `notification availability selects permission settings or scheduling`() {
        assertThat(
            reminderPermissionAction(
                ReminderNotificationAvailability.RUNTIME_PERMISSION_REQUIRED,
            ),
        ).isEqualTo(ReminderPermissionAction.REQUEST_PERMISSION)
        assertThat(
            reminderPermissionAction(ReminderNotificationAvailability.AVAILABLE),
        ).isEqualTo(ReminderPermissionAction.SCHEDULE)
        assertThat(
            reminderPermissionAction(
                ReminderNotificationAvailability.APP_NOTIFICATIONS_DISABLED,
            ),
        ).isEqualTo(ReminderPermissionAction.OPEN_SETTINGS)
        assertThat(
            reminderPermissionAction(ReminderNotificationAvailability.CHANNEL_DISABLED),
        ).isEqualTo(ReminderPermissionAction.OPEN_SETTINGS)
    }
}
