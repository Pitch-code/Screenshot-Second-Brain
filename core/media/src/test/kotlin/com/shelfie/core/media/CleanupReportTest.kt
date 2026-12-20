package com.shelfie.core.media

import com.google.common.truth.Truth.assertThat
import com.shelfie.core.model.IndexState
import com.shelfie.core.model.Screenshot
import com.shelfie.core.model.ScreenshotCategory
import org.junit.Test

class CleanupReportTest {

    @Test
    fun `overview count and bytes use unique screenshot ids across categories`() {
        val kept = screenshot(id = 1, sizeBytes = 50)
        val duplicate = screenshot(id = 2, sizeBytes = 100)
        val blurryOnly = screenshot(id = 3, sizeBytes = 200)
        val olderOnly = screenshot(id = 4, sizeBytes = 300)
        val report = CleanupReport(
            duplicateGroups = listOf(
                DuplicateGroup(
                    id = 1,
                    kind = DuplicateKind.EXACT,
                    keep = kept,
                    allMembers = listOf(kept, duplicate),
                ),
            ),
            blurry = listOf(duplicate, blurryOnly),
            olderScreenshots = listOf(duplicate, blurryOnly, olderOnly),
        )

        // Category cards intentionally retain their own totals.
        assertThat(report.duplicateBytes).isEqualTo(100)
        assertThat(report.blurryBytes).isEqualTo(300)
        assertThat(report.olderBytes).isEqualTo(600)

        assertThat(report.totalCandidateCount).isEqualTo(3)
        assertThat(report.totalReclaimableBytes).isEqualTo(600)
    }

    @Test
    fun `truncated comparison result is never treated as definitive empty cleanup`() {
        val report = CleanupReport(comparisonLimitReached = true)

        assertThat(report.isEmpty).isFalse()
        assertThat(report.totalCandidateCount).isEqualTo(0)
    }

    private fun screenshot(id: Long, sizeBytes: Long) = Screenshot(
        id = id,
        mediaStoreId = id,
        uri = "content://media/$id",
        displayName = "Screenshot_$id.png",
        dateAdded = id,
        sizeBytes = sizeBytes,
        width = 1080,
        height = 2400,
        indexState = IndexState.INDEXED,
        category = ScreenshotCategory.NOT_SORTED,
    )
}
