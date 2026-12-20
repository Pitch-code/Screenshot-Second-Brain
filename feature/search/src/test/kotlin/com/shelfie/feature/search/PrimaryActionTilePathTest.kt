package com.shelfie.feature.search

import com.google.common.truth.Truth.assertThat
import com.shelfie.core.designsystem.action.ActionResult
import com.shelfie.core.model.IndexState
import com.shelfie.core.model.Screenshot
import com.shelfie.core.model.ScreenshotAction
import com.shelfie.core.model.ScreenshotCategory
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** Verifies Find tiles execute the action carried by their persisted domain model. */
class PrimaryActionTilePathTest {

    @Test
    fun `Find tile forwards persisted action value and OCR context`() = runTest {
        val screenshot = screenshot(
            primaryValue = "482913",
            primaryAction = ScreenshotAction.COPY_CODE,
        )
        var received: Triple<ScreenshotAction, String?, String?>? = null

        val result = performFindTileAction(
            screenshot = screenshot,
            action = checkNotNull(screenshot.primaryAction),
            loadText = { id -> "OCR text for $id" },
            launch = { action, value, text ->
                received = Triple(action, value, text)
                ActionResult.Copied(showConfirmation = false)
            },
        )

        assertThat(result).isEqualTo(ActionResult.Copied(showConfirmation = false))
        assertThat(received).isEqualTo(
            Triple(ScreenshotAction.COPY_CODE, "482913", "OCR text for 7"),
        )
    }

    private fun screenshot(
        primaryValue: String?,
        primaryAction: ScreenshotAction?,
    ) = Screenshot(
        id = 7,
        mediaStoreId = 70,
        uri = "content://test/70",
        displayName = "Screenshot_70.png",
        dateAdded = 1,
        sizeBytes = 100,
        width = 100,
        height = 200,
        indexState = IndexState.INDEXED,
        category = ScreenshotCategory.OTP_CODES,
        primaryValue = primaryValue,
        primaryAction = primaryAction,
        indexedAt = 2,
    )
}
