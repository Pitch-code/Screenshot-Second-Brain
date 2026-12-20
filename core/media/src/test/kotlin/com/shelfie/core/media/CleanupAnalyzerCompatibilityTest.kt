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

        val report = analyzer(
            ContentDigestService { _, _ -> ContentDigestResult.Unavailable() },
        ).analyze(nowSeconds = 1_000)

        assertThat(report.duplicateGroups).hasSize(1)
        val group = report.duplicateGroups.single()
        assertThat(group.id).isEqualTo(oldest)
        assertThat(group.kind).isEqualTo(DuplicateKind.NEAR)
        assertThat(group.keep.id).isEqualTo(oldest)
        assertThat(group.removable.map { it.id }).containsExactly(recompressed)
        assertThat(group.allMembers.map { it.id }).containsExactly(oldest, recompressed).inOrder()
        assertThat(group.readableMemberIds).isEmpty()
    }

    @Test
    fun `all successful shared digests mark a candidate group exact`() = runTest {
        val first = insert(mediaStoreId = 10, dateAdded = 100, hash = "aaaaaaaaaaaaaaaa")
        val second = insert(mediaStoreId = 11, dateAdded = 200, hash = "aaaaaaaaaaaaaaaa")
        insert(mediaStoreId = 12, dateAdded = 300, hash = "ffffffffffffffff")
        val digestedLocations = mutableListOf<String>()

        val report = analyzer(
            ContentDigestService { location, _ ->
                digestedLocations += location
                complete("shared-sha256")
            },
        ).analyze(nowSeconds = 1_000)

        val group = report.duplicateGroups.single()
        assertThat(group.kind).isEqualTo(DuplicateKind.EXACT)
        assertThat(group.allMembers.map { it.id }).containsExactly(first, second).inOrder()
        assertThat(group.readableMemberIds).containsExactly(first, second)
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
            ContentDigestService { location, _ -> complete("digest-$location") },
        ).analyze(nowSeconds = 1_000)

        assertThat(report.duplicateGroups.single().kind).isEqualTo(DuplicateKind.NEAR)
    }

    @Test
    fun `digest failure falls back to near and never exact`() = runTest {
        insert(mediaStoreId = 30, dateAdded = 100, hash = "cccccccccccccccc")
        insert(mediaStoreId = 31, dateAdded = 200, hash = "cccccccccccccccc")

        val nullReport = analyzer(
            ContentDigestService { _, _ -> ContentDigestResult.Unavailable() },
        ).analyze(nowSeconds = 1_000)
        assertThat(nullReport.duplicateGroups.single().kind).isEqualTo(DuplicateKind.NEAR)

        val throwingReport = analyzer(
            ContentDigestService { _, _ -> throw IllegalStateException("read failed") },
        ).analyze(nowSeconds = 1_000)
        assertThat(throwingReport.duplicateGroups.single().kind).isEqualTo(DuplicateKind.NEAR)
    }

    @Test
    fun `comparison truncation is carried into cleanup report`() = runTest {
        insert(mediaStoreId = 40, dateAdded = 100, hash = "0000000000000000")
        insert(mediaStoreId = 41, dateAdded = 200, hash = "0000000000000000")
        insert(mediaStoreId = 42, dateAdded = 300, hash = "0000000000000001")

        val report = analyzer(
            ContentDigestService { _, _ -> complete("same") },
        ).analyze(
            nowSeconds = 1_000,
            limits = CleanupAnalysisLimits(maxNearComparisons = 0),
        )

        assertThat(report.comparisonLimitReached).isTrue()
        assertThat(report.duplicateGroups).hasSize(1)
    }

    @Test
    fun `member cap prevents exact classification and reports verification limit`() = runTest {
        val ids = listOf(
            insert(mediaStoreId = 50, dateAdded = 100, hash = "dddddddddddddddd"),
            insert(mediaStoreId = 51, dateAdded = 200, hash = "dddddddddddddddd"),
            insert(mediaStoreId = 52, dateAdded = 300, hash = "dddddddddddddddd"),
        )
        var digestAttempts = 0

        val report = analyzer(
            ContentDigestService { _, _ ->
                digestAttempts++
                complete("same")
            },
        ).analyze(
            nowSeconds = 1_000,
            limits = CleanupAnalysisLimits(maxDigestMembersPerGroup = 2),
        )

        val group = report.duplicateGroups.single()
        assertThat(group.kind).isEqualTo(DuplicateKind.NEAR)
        assertThat(group.verificationLimitReached).isTrue()
        assertThat(group.readableMemberIds).containsExactlyElementsIn(ids.take(2))
        assertThat(digestAttempts).isEqualTo(2)
        assertThat(report.verificationLimitReached).isTrue()
    }

    @Test
    fun `total digest bytes stop verification without accepting a prefix`() = runTest {
        insert(mediaStoreId = 60, dateAdded = 100, hash = "eeeeeeeeeeeeeeee")
        insert(mediaStoreId = 61, dateAdded = 200, hash = "eeeeeeeeeeeeeeee")
        val receivedLimits = mutableListOf<Long>()

        val report = analyzer(
            ContentDigestService { _, maxBytes ->
                receivedLimits += maxBytes
                if (maxBytes >= 4) {
                    ContentDigestResult.Complete("same", bytesRead = 4)
                } else {
                    ContentDigestResult.LimitReached(bytesRead = maxBytes)
                }
            },
        ).analyze(
            nowSeconds = 1_000,
            limits = CleanupAnalysisLimits(
                maxDigestBytesPerFile = 10,
                maxTotalDigestBytes = 5,
            ),
        )

        val group = report.duplicateGroups.single()
        assertThat(group.kind).isEqualTo(DuplicateKind.NEAR)
        assertThat(group.verificationLimitReached).isTrue()
        assertThat(group.readableMemberIds).hasSize(1)
        assertThat(receivedLimits).containsExactly(5L, 1L).inOrder()
    }

    @Test
    fun `throwing digest implementation is charged against total byte budget`() = runTest {
        repeat(5) { offset ->
            insert(
                mediaStoreId = 80L + offset,
                dateAdded = 100L + offset,
                hash = "f0f0f0f0f0f0f0f0",
            )
        }
        val receivedLimits = mutableListOf<Long>()

        val report = analyzer(
            ContentDigestService { _, maxBytes ->
                receivedLimits += maxBytes
                throw IllegalStateException("failed without a result")
            },
        ).analyze(
            nowSeconds = 1_000,
            limits = CleanupAnalysisLimits(
                maxDigestBytesPerFile = 10,
                maxTotalDigestBytes = 25,
            ),
        )

        val group = report.duplicateGroups.single()
        assertThat(group.kind).isEqualTo(DuplicateKind.NEAR)
        assertThat(group.verificationLimitReached).isTrue()
        assertThat(group.readableMemberIds).isEmpty()
        assertThat(receivedLimits).containsExactly(10L, 10L, 5L).inOrder()
    }

    @Test
    fun `readable lower score becomes keeper when high score row is stale`() = runTest {
        val stale = insert(
            mediaStoreId = 70,
            dateAdded = 100,
            hash = "abababababababab",
            blurScore = 500f,
            width = 2_000,
            height = 3_000,
            sizeBytes = 9_000,
        )
        val readable = insert(
            mediaStoreId = 71,
            dateAdded = 200,
            hash = "abababababababab",
            blurScore = 1f,
            width = 100,
            height = 150,
            sizeBytes = 100,
        )

        val report = analyzer(
            ContentDigestService { location, _ ->
                if (location.endsWith("/70")) {
                    ContentDigestResult.Unavailable()
                } else {
                    complete("readable")
                }
            },
        ).analyze(nowSeconds = 1_000)

        val group = report.duplicateGroups.single()
        assertThat(group.kind).isEqualTo(DuplicateKind.NEAR)
        assertThat(group.readableMemberIds).containsExactly(readable)
        assertThat(group.keep.id).isEqualTo(readable)
        assertThat(group.removable.map { it.id }).containsExactly(stale)
    }

    private fun analyzer(digestService: ContentDigestService) = CleanupAnalyzer(
        dao = dao,
        contentDigestService = digestService,
    )

    private fun complete(digest: String): ContentDigestResult =
        ContentDigestResult.Complete(digest = digest, bytesRead = 1)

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
