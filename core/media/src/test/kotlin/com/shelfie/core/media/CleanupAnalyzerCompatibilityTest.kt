package com.shelfie.core.media

import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.database.ShelfieDatabase
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.model.IndexState
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Locks dHash compatibility and conservative digest classification into Cleanup. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CleanupAnalyzerCompatibilityTest {

    private lateinit var database: ShelfieDatabase
    private lateinit var dao: ScreenshotDao

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            ShelfieDatabase::class.java,
        ).allowMainThreadQueries().build()
        dao = database.screenshotDao()
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun `two unique but near hashes form a near duplicate group`() = runTest {
        val oldest = insert(
            mediaStoreId = 1,
            dateAdded = 100,
            hash = "0000000000000000",
        )
        val recompressed = insert(
            mediaStoreId = 2,
            dateAdded = 200,
            hash = "0000000000000001",
        )
        insert(
            mediaStoreId = 3,
            dateAdded = 300,
            hash = "ffffffffffffffff",
        )

        val report = analyzer(ContentDigestService { null }).analyze(nowSeconds = 1_000)

        assertThat(report.duplicateGroups).hasSize(1)
        val group = report.duplicateGroups.single()
        assertThat(group.id).isEqualTo(oldest)
        assertThat(group.kind).isEqualTo(DuplicateKind.NEAR)
        assertThat(group.keep.id).isEqualTo(oldest)
        assertThat(group.removable.map { it.id }).containsExactly(recompressed)
        assertThat(group.allMembers.map { it.id }).containsExactly(oldest, recompressed).inOrder()
    }

    @Test
    fun `all successful shared digests mark a candidate group exact`() = runTest {
        val first = insert(mediaStoreId = 10, dateAdded = 100, hash = "aaaaaaaaaaaaaaaa")
        val second = insert(mediaStoreId = 11, dateAdded = 200, hash = "aaaaaaaaaaaaaaaa")
        insert(mediaStoreId = 12, dateAdded = 300, hash = "ffffffffffffffff")
        val digestedLocations = mutableListOf<String>()

        val report = analyzer(
            ContentDigestService { location ->
                digestedLocations += location
                "shared-sha256"
            },
        ).analyze(nowSeconds = 1_000)

        val group = report.duplicateGroups.single()
        assertThat(group.kind).isEqualTo(DuplicateKind.EXACT)
        assertThat(group.allMembers.map { it.id }).containsExactly(first, second).inOrder()
        assertThat(digestedLocations).containsExactly(
            "content://media/10",
            "content://media/11",
        )
    }

    @Test
    fun `different successful digests keep a candidate group near`() = runTest {
        insert(mediaStoreId = 20, dateAdded = 100, hash = "bbbbbbbbbbbbbbbb")
        insert(mediaStoreId = 21, dateAdded = 200, hash = "bbbbbbbbbbbbbbbb")

        val report = analyzer(
            ContentDigestService { location -> "digest-$location" },
        ).analyze(nowSeconds = 1_000)

        assertThat(report.duplicateGroups.single().kind).isEqualTo(DuplicateKind.NEAR)
    }

    @Test
    fun `digest failure falls back to near and never exact`() = runTest {
        insert(mediaStoreId = 30, dateAdded = 100, hash = "cccccccccccccccc")
        insert(mediaStoreId = 31, dateAdded = 200, hash = "cccccccccccccccc")

        val nullReport = analyzer(ContentDigestService { null }).analyze(nowSeconds = 1_000)
        assertThat(nullReport.duplicateGroups.single().kind).isEqualTo(DuplicateKind.NEAR)

        val throwingReport = analyzer(
            ContentDigestService { throw IllegalStateException("read failed") },
        ).analyze(nowSeconds = 1_000)
        assertThat(throwingReport.duplicateGroups.single().kind).isEqualTo(DuplicateKind.NEAR)
    }

    private fun analyzer(digestService: ContentDigestService) = CleanupAnalyzer(
        dao = dao,
        contentDigestService = digestService,
    )

    private suspend fun insert(
        mediaStoreId: Long,
        dateAdded: Long,
        hash: String,
        blurScore: Float = 100f,
        width: Int = 1080,
        height: Int = 2400,
        sizeBytes: Long = 1_000,
    ): Long = dao.insertDiscovered(
        ScreenshotEntity(
            mediaStoreId = mediaStoreId,
            uri = "content://media/$mediaStoreId",
            displayName = "Screenshot_$mediaStoreId.png",
            relativePath = "Pictures/Screenshots/",
            dateAdded = dateAdded,
            sizeBytes = sizeBytes,
            width = width,
            height = height,
            indexState = IndexState.INDEXED,
            perceptualHash = hash,
            blurScore = blurScore,
        ),
    )
}
