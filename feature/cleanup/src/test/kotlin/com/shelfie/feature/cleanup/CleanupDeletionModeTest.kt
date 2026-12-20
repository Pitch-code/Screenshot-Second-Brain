package com.shelfie.feature.cleanup

import com.google.common.truth.Truth.assertThat
import com.shelfie.core.model.IndexState
import com.shelfie.core.model.Screenshot
import com.shelfie.core.model.ScreenshotCategory
import com.shelfie.core.model.ScreenshotSource
import org.junit.Test

class CleanupDeletionModeTest {

    @Test
    fun `Android 11 media selection uses system confirmation`() {
        assertThat(
            cleanupDeletionMode(
                screenshots = listOf(screenshot(1, ScreenshotSource.MEDIA_STORE)),
                canDeleteMediaStoreFiles = true,
            ),
        ).isEqualTo(CleanupDeletionMode.SYSTEM_CONFIRMATION)
    }

    @Test
    fun `picker-only selection uses immediate permanent deletion`() {
        assertThat(
            cleanupDeletionMode(
                screenshots = listOf(screenshot(1, ScreenshotSource.PICKER)),
                canDeleteMediaStoreFiles = true,
            ),
        ).isEqualTo(CleanupDeletionMode.PICKER_ONLY)
    }

    @Test
    fun `legacy media selection uses index-only copy`() {
        assertThat(
            cleanupDeletionMode(
                screenshots = listOf(screenshot(1, ScreenshotSource.MEDIA_STORE)),
                canDeleteMediaStoreFiles = false,
            ),
        ).isEqualTo(CleanupDeletionMode.INDEX_ONLY)
    }

    @Test
    fun `legacy mixed selection distinguishes picker deletion from retained media`() {
        assertThat(
            cleanupDeletionMode(
                screenshots = listOf(
                    screenshot(1, ScreenshotSource.PICKER),
                    screenshot(2, ScreenshotSource.MEDIA_STORE),
                ),
                canDeleteMediaStoreFiles = false,
            ),
        ).isEqualTo(CleanupDeletionMode.MIXED_LEGACY)
    }

    private fun screenshot(id: Long, source: ScreenshotSource) = Screenshot(
        id = id,
        mediaStoreId = id,
        uri = "content://test/$id",
        displayName = "Screenshot_$id.png",
        dateAdded = 1,
        sizeBytes = 100,
        width = 100,
        height = 200,
        indexState = IndexState.INDEXED,
        category = ScreenshotCategory.NOT_SORTED,
        source = source,
    )
}
