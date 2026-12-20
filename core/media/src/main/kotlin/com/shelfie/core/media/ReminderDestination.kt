package com.shelfie.core.media

import android.content.Intent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Shared contract between reminder notifications and the app entry activity. */
const val EXTRA_SCREENSHOT_ID = "com.shelfie.core.media.extra.SCREENSHOT_ID"

/** Returns only persisted screenshot ids; absent, malformed, and sentinel values are ignored. */
fun screenshotIdFromReminderIntent(intent: Intent?): Long? {
    if (intent == null || !intent.hasExtra(EXTRA_SCREENSHOT_ID)) return null
    return runCatching { intent.getLongExtra(EXTRA_SCREENSHOT_ID, 0L) }
        .getOrNull()
        ?.takeIf { it > 0L }
}

/**
 * Observable hand-off from cold and warm Activity intents to the Compose shell.
 *
 * Requests remain pending while onboarding or the app lock owns the screen. The shell
 * consumes the exact id it opened, so a newer intent cannot be erased by an older
 * composition finishing its effect.
 */
class ScreenshotOpenRequestState {
    private val mutableRequestedScreenshotId = MutableStateFlow<Long?>(null)

    val requestedScreenshotId: StateFlow<Long?> = mutableRequestedScreenshotId.asStateFlow()

    fun accept(intent: Intent?): Boolean {
        val screenshotId = screenshotIdFromReminderIntent(intent) ?: return false
        mutableRequestedScreenshotId.value = screenshotId
        return true
    }

    fun consume(screenshotId: Long, sourceIntent: Intent? = null): Boolean {
        if (!mutableRequestedScreenshotId.compareAndSet(screenshotId, null)) return false
        sourceIntent?.removeExtra(EXTRA_SCREENSHOT_ID)
        return true
    }
}
