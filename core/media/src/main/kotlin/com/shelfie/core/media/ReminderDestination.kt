package com.shelfie.core.media

import android.content.Intent
import android.os.Bundle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Shared contract between reminder notifications and the app entry activity. */
const val ACTION_OPEN_SCREENSHOT_REMINDER = "com.shelfie.action.OPEN_SCREENSHOT_REMINDER"
const val EXTRA_SCREENSHOT_ID = "com.shelfie.core.media.extra.SCREENSHOT_ID"
const val EXTRA_REMINDER_TOKEN = "com.shelfie.core.media.extra.REMINDER_TOKEN"
const val REMINDER_ACTIVITY_ALIAS_CLASS_NAME = "com.shelfie.app.ReminderActivityAlias"

private const val MAX_SAVED_CONSUMED_REQUESTS = 32
private const val PENDING_SCREENSHOT_ID_KEY =
    "com.shelfie.core.media.state.PENDING_SCREENSHOT_ID"
private const val PENDING_REMINDER_TOKEN_KEY =
    "com.shelfie.core.media.state.PENDING_REMINDER_TOKEN"
private const val CONSUMED_SCREENSHOT_IDS_KEY =
    "com.shelfie.core.media.state.CONSUMED_SCREENSHOT_IDS"
private const val CONSUMED_REMINDER_TOKENS_KEY =
    "com.shelfie.core.media.state.CONSUMED_REMINDER_TOKENS"

/** One logical reminder destination. The target timestamp distinguishes later reminders. */
data class ScreenshotOpenRequest(
    val screenshotId: Long,
    val reminderToken: Long,
) {
    init {
        require(screenshotId > 0L) { "A screenshot request needs a persisted id" }
        require(reminderToken > 0L) { "A screenshot request needs a positive token" }
    }
}

/** Returns only complete, valid Shelfie reminder routes. */
fun reminderOpenRequestFromIntent(intent: Intent?): ScreenshotOpenRequest? {
    if (
        intent == null ||
        intent.component?.className != REMINDER_ACTIVITY_ALIAS_CLASS_NAME ||
        intent.action != ACTION_OPEN_SCREENSHOT_REMINDER ||
        !intent.hasExtra(EXTRA_SCREENSHOT_ID) ||
        !intent.hasExtra(EXTRA_REMINDER_TOKEN)
    ) {
        return null
    }

    return runCatching {
        val screenshotId = intent.getLongExtra(EXTRA_SCREENSHOT_ID, 0L)
        val reminderToken = intent.getLongExtra(EXTRA_REMINDER_TOKEN, 0L)
        if (screenshotId <= 0L || reminderToken <= 0L) null else {
            ScreenshotOpenRequest(screenshotId, reminderToken)
        }
    }.getOrNull()
}

/**
 * Observable hand-off from cold and warm Activity intents to the Compose shell.
 *
 * Pending and recently consumed identities are saved across Activity recreation. A
 * complete request, rather than only a screenshot id, means a later reminder for the
 * same screenshot can still open while an older restored task intent cannot replay.
 */
class ScreenshotOpenRequestState(restoredState: Bundle? = null) {
    private val consumedRequests = restoredState.readConsumedRequests().toCollection(
        linkedSetOf(),
    )
    private val mutablePendingRequest = MutableStateFlow(
        restoredState
            .readRequest(PENDING_SCREENSHOT_ID_KEY, PENDING_REMINDER_TOKEN_KEY)
            ?.takeUnless { it in consumedRequests },
    )

    val pendingRequest: StateFlow<ScreenshotOpenRequest?> =
        mutablePendingRequest.asStateFlow()

    /** Latest valid tap wins; exact pending or consumed redelivery is idempotent. */
    fun accept(intent: Intent?): Boolean {
        val request = reminderOpenRequestFromIntent(intent) ?: return false
        if (request == mutablePendingRequest.value || request in consumedRequests) return false
        mutablePendingRequest.value?.let(::rememberConsumed)
        mutablePendingRequest.value = request
        return true
    }

    /**
     * Claims exactly the request the shell is about to open.
     *
     * Extras are removed only when the Activity still holds that same request. A stale
     * effect must never strip a newer warm intent that arrived for the same screenshot.
     */
    fun consume(request: ScreenshotOpenRequest, sourceIntent: Intent? = null): Boolean {
        if (!mutablePendingRequest.compareAndSet(request, null)) return false
        rememberConsumed(request)
        if (reminderOpenRequestFromIntent(sourceIntent) == request) {
            sourceIntent?.removeExtra(EXTRA_SCREENSHOT_ID)
            sourceIntent?.removeExtra(EXTRA_REMINDER_TOKEN)
        }
        return true
    }

    /** Saves both sides of the one-slot hand-off for Activity and process recreation. */
    fun saveState(outState: Bundle) {
        outState.writeRequest(
            mutablePendingRequest.value,
            PENDING_SCREENSHOT_ID_KEY,
            PENDING_REMINDER_TOKEN_KEY,
        )
        outState.putLongArray(
            CONSUMED_SCREENSHOT_IDS_KEY,
            consumedRequests.map { it.screenshotId }.toLongArray(),
        )
        outState.putLongArray(
            CONSUMED_REMINDER_TOKENS_KEY,
            consumedRequests.map { it.reminderToken }.toLongArray(),
        )
    }

    private fun rememberConsumed(request: ScreenshotOpenRequest) {
        // Reinsert to keep the set ordered from oldest to newest.
        consumedRequests.remove(request)
        consumedRequests.add(request)
        while (consumedRequests.size > MAX_SAVED_CONSUMED_REQUESTS) {
            consumedRequests.remove(consumedRequests.first())
        }
    }
}

private fun Bundle?.readRequest(idKey: String, tokenKey: String): ScreenshotOpenRequest? {
    if (this == null || !containsKey(idKey) || !containsKey(tokenKey)) return null
    return runCatching {
        val screenshotId = getLong(idKey, 0L)
        val reminderToken = getLong(tokenKey, 0L)
        if (screenshotId <= 0L || reminderToken <= 0L) null else {
            ScreenshotOpenRequest(screenshotId, reminderToken)
        }
    }.getOrNull()
}

private fun Bundle?.readConsumedRequests(): List<ScreenshotOpenRequest> {
    if (this == null) return emptyList()
    val screenshotIds = getLongArray(CONSUMED_SCREENSHOT_IDS_KEY) ?: return emptyList()
    val reminderTokens = getLongArray(CONSUMED_REMINDER_TOKENS_KEY) ?: return emptyList()
    return screenshotIds.zip(reminderTokens)
        .mapNotNull { (screenshotId, token) ->
            if (screenshotId > 0L && token > 0L) {
                ScreenshotOpenRequest(screenshotId, token)
            } else {
                null
            }
        }
        .takeLast(MAX_SAVED_CONSUMED_REQUESTS)
}

private fun Bundle.writeRequest(
    request: ScreenshotOpenRequest?,
    idKey: String,
    tokenKey: String,
) {
    if (request == null) {
        remove(idKey)
        remove(tokenKey)
    } else {
        putLong(idKey, request.screenshotId)
        putLong(tokenKey, request.reminderToken)
    }
}
