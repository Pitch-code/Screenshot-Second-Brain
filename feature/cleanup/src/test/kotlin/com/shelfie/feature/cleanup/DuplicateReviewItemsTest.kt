package com.shelfie.feature.cleanup

import com.google.common.truth.Truth.assertThat
import com.shelfie.core.media.DuplicateGroup
import com.shelfie.core.media.DuplicateKind
import com.shelfie.core.model.IndexState
import com.shelfie.core.model.Screenshot
import com.shelfie.core.model.ScreenshotCategory
import com.shelfie.core.model.ScreenshotSource
import org.junit.Test

class DuplicateReviewItemsTest {

    @Test
    fun `flattening gives every header and member a separate stable item`() {
        val oldest = screenshot(id = 1, dateAdded = 100)
        val keeper = screenshot(id = 2, dateAdded = 300)
        val newest = screenshot(id = 3, dateAdded = 400)
        val group = DuplicateGroup(
            id = 1,
            kind = DuplicateKind.NEAR,
            keep = keeper,
            allMembers = listOf(newest, oldest, keeper),
        )

        val items = flattenDuplicateReviewGroups(listOf(group))

        assertThat(items).hasSize(4)
        assertThat(items.first()).isInstanceOf(DuplicateReviewListItem.Header::class.java)
        val members = items.filterIsInstance<DuplicateReviewListItem.Member>()
        assertThat(members.map { it.screenshot.id }).containsExactly(2L, 1L, 3L).inOrder()
        assertThat(members.map { it.position }).containsExactly(1, 2, 3).inOrder()
        assertThat(members.map { it.memberCount }).containsExactly(3, 3, 3)
        assertThat(items.map { it.stableKey }.distinct()).hasSize(items.size)
        assertThat(members.single { it.screenshot.id == keeper.id }.isKeeper).isTrue()
    }

    @Test
    fun `large group remains one lazy item per member`() {
        val members = (1L..500L).map { id -> screenshot(id = id, dateAdded = id) }
        val group = DuplicateGroup(
            id = 1,
            kind = DuplicateKind.EXACT,
            keep = members.first(),
            allMembers = members,
        )

        val items = flattenDuplicateReviewGroups(listOf(group))

        assertThat(items.filterIsInstance<DuplicateReviewListItem.Header>()).hasSize(1)
        assertThat(items.filterIsInstance<DuplicateReviewListItem.Member>()).hasSize(500)
        assertThat(items.map { it.stableKey }.distinct()).hasSize(501)
    }

    @Test
    fun `preview identity retains display name and durable display URI`() {
        val screenshot = screenshot(
            id = 9,
            dateAdded = 100,
            source = ScreenshotSource.PICKER,
            localThumbnailPath = "/private/picked/9.jpg",
        )

        val preview = screenshot.toDuplicatePreviewIdentity()

        assertThat(preview.screenshotId).isEqualTo(9)
        assertThat(preview.displayName).isEqualTo("Screenshot_9.png")
        assertThat(preview.model).isEqualTo("/private/picked/9.jpg")
    }

    private fun screenshot(
        id: Long,
        dateAdded: Long,
        source: ScreenshotSource = ScreenshotSource.MEDIA_STORE,
        localThumbnailPath: String? = null,
    ) = Screenshot(
        id = id,
        mediaStoreId = id,
        uri = "content://media/$id",
        displayName = "Screenshot_$id.png",
        dateAdded = dateAdded,
        sizeBytes = 1_000,
        width = 1080,
        height = 2400,
        indexState = IndexState.INDEXED,
        category = ScreenshotCategory.NOT_SORTED,
        source = source,
        localThumbnailPath = localThumbnailPath,
    )
}
