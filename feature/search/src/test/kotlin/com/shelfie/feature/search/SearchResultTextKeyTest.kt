package com.shelfie.feature.search

import com.google.common.truth.Truth.assertThat
import com.shelfie.core.model.IndexState
import com.shelfie.core.model.Screenshot
import com.shelfie.core.model.ScreenshotCategory
import org.junit.Test

class SearchResultTextKeyTest {

    @Test
    fun `date-only row gaining OCR changes its text-loading key`() {
        val beforeIndexing = screenshot(
            indexState = IndexState.PENDING,
            indexedAt = null,
        )
        val afterIndexing = beforeIndexing.copy(
            indexState = IndexState.INDEXED,
            indexedAt = 1_800_000_000L,
        )

        assertThat(searchResultTextKey(afterIndexing))
            .isNotEqualTo(searchResultTextKey(beforeIndexing))
    }

    @Test
    fun `same id and indexing revision keep a stable text-loading key`() {
        val screenshot = screenshot(
            indexState = IndexState.INDEXED,
            indexedAt = 1_800_000_000L,
        )

        assertThat(searchResultTextKey(screenshot.copy(category = ScreenshotCategory.RECIPES)))
            .isEqualTo(searchResultTextKey(screenshot))
    }

    private fun screenshot(indexState: IndexState, indexedAt: Long?) = Screenshot(
        id = 7,
        mediaStoreId = 70,
        uri = "content://test/70",
        displayName = "Screenshot_70.png",
        dateAdded = 1,
        sizeBytes = 100,
        width = 100,
        height = 200,
        indexState = indexState,
        category = ScreenshotCategory.NOT_SORTED,
        indexedAt = indexedAt,
    )
}
