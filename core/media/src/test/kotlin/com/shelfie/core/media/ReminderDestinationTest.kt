package com.shelfie.core.media

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReminderDestinationTest {

    @Test
    fun `intent extraction requires action id and logical reminder token`() {
        assertThat(reminderOpenRequestFromIntent(reminderIntent(42L, 1_000L)))
            .isEqualTo(ScreenshotOpenRequest(42L, 1_000L))
        assertThat(reminderOpenRequestFromIntent(Intent())).isNull()
        assertThat(
            reminderOpenRequestFromIntent(
                Intent(ACTION_OPEN_SCREENSHOT_REMINDER)
                    .setComponent(ComponentName(TEST_PACKAGE, "com.shelfie.app.MainActivity"))
                    .putExtra(EXTRA_SCREENSHOT_ID, 42L)
                    .putExtra(EXTRA_REMINDER_TOKEN, 1_000L),
            ),
        ).isNull()
        assertThat(
            reminderOpenRequestFromIntent(
                reminderIntent(42L, 1_000L).setAction(Intent.ACTION_MAIN),
            ),
        ).isNull()
        assertThat(
            reminderOpenRequestFromIntent(
                Intent(ACTION_OPEN_SCREENSHOT_REMINDER)
                    .setComponent(ComponentName(TEST_PACKAGE, REMINDER_ACTIVITY_ALIAS_CLASS_NAME))
                    .putExtra(EXTRA_SCREENSHOT_ID, 42L),
            ),
        ).isNull()
        assertThat(reminderOpenRequestFromIntent(reminderIntent(0L, 1_000L))).isNull()
        assertThat(reminderOpenRequestFromIntent(reminderIntent(42L, -1L))).isNull()
        assertThat(
            reminderOpenRequestFromIntent(
                Intent(ACTION_OPEN_SCREENSHOT_REMINDER)
                    .setComponent(ComponentName(TEST_PACKAGE, REMINDER_ACTIVITY_ALIAS_CLASS_NAME))
                    .putExtra(EXTRA_SCREENSHOT_ID, "wrong type")
                    .putExtra(EXTRA_REMINDER_TOKEN, 1_000L),
            ),
        ).isNull()
    }

    @Test
    fun `consume clears only the exact request and intent the shell opened`() {
        val requests = ScreenshotOpenRequestState()
        val oldRequest = ScreenshotOpenRequest(7L, 1_000L)
        val newerRequest = ScreenshotOpenRequest(7L, 2_000L)
        val newerIntent = reminderIntent(7L, 2_000L)

        assertThat(requests.accept(reminderIntent(7L, 1_000L))).isTrue()
        assertThat(requests.accept(newerIntent)).isTrue()
        assertThat(requests.pendingRequest.value).isEqualTo(newerRequest)
        assertThat(requests.consume(oldRequest, newerIntent)).isFalse()
        assertThat(requests.pendingRequest.value).isEqualTo(newerRequest)
        assertThat(reminderOpenRequestFromIntent(newerIntent)).isEqualTo(newerRequest)

        assertThat(requests.consume(newerRequest, newerIntent)).isTrue()
        assertThat(requests.pendingRequest.value).isNull()
        assertThat(reminderOpenRequestFromIntent(newerIntent)).isNull()
    }

    @Test
    fun `superseded request cannot overwrite newer pending route after recreation`() {
        val oldIntent = reminderIntent(42L, 1_000L)
        val newerRequest = ScreenshotOpenRequest(42L, 2_000L)
        val state = ScreenshotOpenRequestState()
        assertThat(state.accept(oldIntent)).isTrue()
        assertThat(state.accept(reminderIntent(42L, 2_000L))).isTrue()

        val savedState = Bundle()
        state.saveState(savedState)
        val recreated = ScreenshotOpenRequestState(savedState)

        assertThat(recreated.accept(oldIntent)).isFalse()
        assertThat(recreated.pendingRequest.value).isEqualTo(newerRequest)
    }

    @Test
    fun `superseded request cannot replay after newer route was consumed`() {
        val oldIntent = reminderIntent(42L, 1_000L)
        val newerIntent = reminderIntent(42L, 2_000L)
        val newerRequest = ScreenshotOpenRequest(42L, 2_000L)
        val state = ScreenshotOpenRequestState()
        state.accept(oldIntent)
        state.accept(newerIntent)
        assertThat(state.consume(newerRequest, newerIntent)).isTrue()

        val savedState = Bundle()
        state.saveState(savedState)
        val recreated = ScreenshotOpenRequestState(savedState)

        assertThat(recreated.accept(oldIntent)).isFalse()
        assertThat(recreated.pendingRequest.value).isNull()
    }

    @Test
    fun `pending request survives Activity state recreation before consumption`() {
        val pending = ScreenshotOpenRequest(42L, 1_000L)
        val originalIntent = reminderIntent(42L, 1_000L)
        val original = ScreenshotOpenRequestState()
        assertThat(original.accept(originalIntent)).isTrue()

        val savedState = Bundle()
        original.saveState(savedState)
        val recreated = ScreenshotOpenRequestState(savedState)

        assertThat(recreated.pendingRequest.value).isEqualTo(pending)
        assertThat(recreated.accept(originalIntent)).isFalse()
        assertThat(recreated.pendingRequest.value).isEqualTo(pending)
    }

    @Test
    fun `consumed request stays dismissed after recreation but later token opens`() {
        val first = ScreenshotOpenRequest(42L, 1_000L)
        val firstIntent = reminderIntent(42L, 1_000L)
        val original = ScreenshotOpenRequestState()
        assertThat(original.accept(firstIntent)).isTrue()
        assertThat(original.consume(first, firstIntent)).isTrue()

        val savedState = Bundle()
        original.saveState(savedState)
        val recreated = ScreenshotOpenRequestState(savedState)

        // Simulates the framework restoring an older task Intent despite in-process
        // extra removal. The saved consumed token prevents a replay.
        assertThat(recreated.accept(reminderIntent(42L, 1_000L))).isFalse()
        assertThat(recreated.pendingRequest.value).isNull()

        val later = ScreenshotOpenRequest(42L, 2_000L)
        val laterIntent = reminderIntent(42L, 2_000L)
        assertThat(recreated.accept(laterIntent)).isTrue()
        assertThat(recreated.pendingRequest.value).isEqualTo(later)
        assertThat(recreated.consume(later, laterIntent)).isTrue()

        val savedAgain = Bundle()
        recreated.saveState(savedAgain)
        val recreatedAgain = ScreenshotOpenRequestState(savedAgain)
        assertThat(recreatedAgain.accept(reminderIntent(42L, 1_000L))).isFalse()
        assertThat(recreatedAgain.accept(reminderIntent(42L, 2_000L))).isFalse()
        assertThat(recreatedAgain.pendingRequest.value).isNull()
    }

    private fun reminderIntent(screenshotId: Long, token: Long): Intent =
        Intent(ACTION_OPEN_SCREENSHOT_REMINDER)
            .setComponent(ComponentName(TEST_PACKAGE, REMINDER_ACTIVITY_ALIAS_CLASS_NAME))
            .putExtra(EXTRA_SCREENSHOT_ID, screenshotId)
            .putExtra(EXTRA_REMINDER_TOKEN, token)

    private companion object {
        const val TEST_PACKAGE = "com.pitchcode.shelfie.debug"
    }
}
