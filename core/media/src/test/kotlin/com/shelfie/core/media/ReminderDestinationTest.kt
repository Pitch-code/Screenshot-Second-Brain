package com.shelfie.core.media

import android.content.Intent
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReminderDestinationTest {

    @Test
    fun `intent extraction accepts only a positive screenshot id`() {
        assertThat(
            screenshotIdFromReminderIntent(Intent().putExtra(EXTRA_SCREENSHOT_ID, 42L)),
        ).isEqualTo(42L)
        assertThat(screenshotIdFromReminderIntent(Intent())).isNull()
        assertThat(
            screenshotIdFromReminderIntent(Intent().putExtra(EXTRA_SCREENSHOT_ID, 0L)),
        ).isNull()
        assertThat(
            screenshotIdFromReminderIntent(Intent().putExtra(EXTRA_SCREENSHOT_ID, -7L)),
        ).isNull()
    }

    @Test
    fun `consume clears only the request that the shell actually opened`() {
        val requests = ScreenshotOpenRequestState()
        val sourceIntent = Intent().putExtra(EXTRA_SCREENSHOT_ID, 7L)

        assertThat(requests.accept(sourceIntent)).isTrue()
        assertThat(requests.requestedScreenshotId.value).isEqualTo(7L)
        assertThat(requests.consume(8L, sourceIntent)).isFalse()
        assertThat(requests.requestedScreenshotId.value).isEqualTo(7L)
        assertThat(screenshotIdFromReminderIntent(sourceIntent)).isEqualTo(7L)
        assertThat(requests.consume(7L, sourceIntent)).isTrue()
        assertThat(requests.requestedScreenshotId.value).isNull()
        assertThat(screenshotIdFromReminderIntent(sourceIntent)).isNull()
    }
}
