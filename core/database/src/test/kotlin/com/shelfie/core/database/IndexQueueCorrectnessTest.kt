package com.shelfie.core.database

import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.shelfie.core.database.dao.MAX_INDEX_ATTEMPTS
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.database.entity.ScreenshotTextEntity
import com.shelfie.core.model.CategorySource
import com.shelfie.core.model.IndexState
import com.shelfie.core.model.ScreenshotAction
import com.shelfie.core.model.ScreenshotCategory
import com.shelfie.core.model.ScreenshotSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Queue claims and process-start recovery exercised against real SQLite. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class IndexQueueCorrectnessTest {

    private lateinit var database: ShelfieDatabase
    private lateinit var dao: ScreenshotDao
    private var nextMediaStoreId = 1L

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
    fun `only one concurrent caller can claim a pending row`() = runTest {
        val id = insert()

        val results = coroutineScope {
            List(2) {
                async(Dispatchers.IO) { dao.claimForIndexing(id) }
            }.awaitAll()
        }

        assertThat(results).containsExactly(1, 0)
        assertThat(row(id).indexState).isEqualTo(IndexState.IN_PROGRESS)
    }

    @Test
    fun `indexed in-progress deleted and retry-exhausted rows cannot be claimed`() = runTest {
        val rows = listOf(
            "indexed" to insert(state = IndexState.INDEXED),
            "in progress" to insert(state = IndexState.IN_PROGRESS),
            "deleted pending" to insert(isDeleted = true),
            "pending at retry limit" to insert(attemptCount = MAX_INDEX_ATTEMPTS),
            "failed at retry limit" to insert(
                state = IndexState.FAILED,
                attemptCount = MAX_INDEX_ATTEMPTS,
            ),
            "skipped" to insert(state = IndexState.SKIPPED),
            "quota held" to insert(state = IndexState.QUOTA_HELD),
        )

        rows.forEach { (description, id) ->
            assertWithMessage(description)
                .that(dao.claimForIndexing(id))
                .isEqualTo(0)
        }
    }

    @Test
    fun `failed row below retry limit can be claimed`() = runTest {
        val id = insert(
            state = IndexState.FAILED,
            attemptCount = MAX_INDEX_ATTEMPTS - 1,
        )

        assertThat(dao.claimForIndexing(id)).isEqualTo(1)
        assertThat(row(id).indexState).isEqualTo(IndexState.IN_PROGRESS)
        assertThat(row(id).attemptCount).isEqualTo(MAX_INDEX_ATTEMPTS - 1)
    }

    @Test
    fun `duplicate MediaStore identity is ignored without resetting indexed state`() = runTest {
        val id = insert(state = IndexState.INDEXED)
        val existing = row(id)

        val duplicateResult = dao.insertDiscovered(
            existing.copy(
                id = 0,
                displayName = "Rediscovered.png",
                indexState = IndexState.PENDING,
            ),
        )

        assertThat(duplicateResult).isEqualTo(-1L)
        assertThat(dao.totalCount()).isEqualTo(1)
        assertThat(row(id).indexState).isEqualTo(IndexState.INDEXED)
        assertThat(row(id).displayName).isEqualTo(existing.displayName)
    }

    @Test
    fun `picker re-import restores visibility retries and removes stale text`() = runTest {
        val original = ScreenshotEntity(
            mediaStoreId = -99L,
            uri = "/old/local.jpg",
            displayName = "Old.jpg",
            relativePath = "",
            dateAdded = 1_700_000_000L,
            sizeBytes = 100,
            width = 100,
            height = 200,
            indexState = IndexState.SKIPPED,
            category = ScreenshotCategory.PRODUCTS,
            categoryConfidence = 1f,
            categorySource = CategorySource.MANUAL,
            primaryValue = "stale",
            perceptualHash = "old-hash",
            blurScore = 12f,
            indexedAt = 1_700_000_001L,
            attemptCount = MAX_INDEX_ATTEMPTS,
            isDeleted = true,
            deletedAt = 1_700_000_002L,
            source = ScreenshotSource.PICKER,
            localThumbnailPath = "/old/local.jpg",
        )
        val id = dao.insertDiscovered(original)
        dao.putText(ScreenshotTextEntity(screenshotId = id, text = "stale OCR"))

        val refreshed = checkNotNull(
            dao.reactivatePicker(
                original.copy(
                    uri = "/new/local.jpg",
                    displayName = "New.jpg",
                    dateAdded = 1_800_000_000L,
                    sizeBytes = 200,
                    width = 200,
                    height = 400,
                    localThumbnailPath = "/new/local.jpg",
                ),
            ),
        )

        assertThat(refreshed.id).isEqualTo(id)
        assertThat(refreshed.indexState).isEqualTo(IndexState.PENDING)
        assertThat(refreshed.attemptCount).isEqualTo(0)
        assertThat(refreshed.isDeleted).isFalse()
        assertThat(refreshed.deletedAt).isNull()
        assertThat(refreshed.primaryValue).isNull()
        assertThat(refreshed.perceptualHash).isNull()
        assertThat(refreshed.blurScore).isNull()
        assertThat(refreshed.indexedAt).isNull()
        assertThat(refreshed.category).isEqualTo(ScreenshotCategory.PRODUCTS)
        assertThat(refreshed.categorySource).isEqualTo(CategorySource.MANUAL)
        assertThat(refreshed.categoryConfidence).isEqualTo(1f)
        assertThat(refreshed.matchedRuleId).isNull()
        assertThat(refreshed.uri).isEqualTo("/new/local.jpg")
        assertThat(dao.textFor(id)).isNull()
        assertThat(dao.claimForIndexing(id)).isEqualTo(1)
    }

    @Test
    fun `successful result persists text action and quality atomically`() = runTest {
        val id = insert(state = IndexState.IN_PROGRESS)
        dao.setLastError(id, "old failure")

        assertThat(
            dao.saveIndexResult(
                screenshotId = id,
                text = "₹250 paid",
                category = ScreenshotCategory.PAYMENTS,
                confidence = 0.85f,
                categorySource = CategorySource.AUTOMATIC_TEXT,
                categoryScore = 7f,
                categoryMargin = 4f,
                matchedRuleId = null,
                classifierVersion = 1,
                primaryValue = "₹250",
                primaryAction = ScreenshotAction.COPY_TEXT,
                perceptualHash = "0123456789abcdef",
                blurScore = 42.5f,
                indexedAt = 1_800_000_000L,
            ),
        ).isTrue()

        val saved = row(id)
        assertThat(dao.textFor(id)).isEqualTo("₹250 paid")
        assertThat(saved.indexState).isEqualTo(IndexState.INDEXED)
        assertThat(saved.category).isEqualTo(ScreenshotCategory.PAYMENTS)
        assertThat(saved.categoryConfidence).isEqualTo(0.85f)
        assertThat(saved.categorySource).isEqualTo(CategorySource.AUTOMATIC_TEXT)
        assertThat(saved.categoryScore).isEqualTo(7f)
        assertThat(saved.categoryMargin).isEqualTo(4f)
        assertThat(saved.classifierVersion).isEqualTo(1)
        assertThat(saved.primaryValue).isEqualTo("₹250")
        assertThat(saved.primaryAction).isEqualTo(ScreenshotAction.COPY_TEXT)
        assertThat(saved.perceptualHash).isEqualTo("0123456789abcdef")
        assertThat(saved.blurScore).isEqualTo(42.5f)
        assertThat(saved.indexedAt).isEqualTo(1_800_000_000L)
        assertThat(saved.lastError).isNull()

        // Best-effort quality can fail transiently during a later re-index. Null
        // replacements must preserve the last valid cleanup metadata.
        assertThat(dao.requeueAllIndexed()).isEqualTo(1)
        assertThat(dao.claimForIndexing(id)).isEqualTo(1)
        assertThat(
            dao.saveIndexResult(
                screenshotId = id,
                text = "₹250 paid again",
                category = ScreenshotCategory.PAYMENTS,
                confidence = 0.9f,
                categorySource = CategorySource.AUTOMATIC_TEXT,
                categoryScore = 8f,
                categoryMargin = 5f,
                matchedRuleId = null,
                classifierVersion = 1,
                primaryValue = "₹250",
                primaryAction = ScreenshotAction.COPY_TEXT,
                perceptualHash = null,
                blurScore = null,
                indexedAt = 1_800_000_100L,
            ),
        ).isTrue()
        val reindexed = row(id)
        assertThat(reindexed.perceptualHash).isEqualTo("0123456789abcdef")
        assertThat(reindexed.blurScore).isEqualTo(42.5f)
    }

    @Test
    fun `delayed index result cannot recreate FTS after hard delete`() = runTest {
        val id = insert()
        dao.putText(ScreenshotTextEntity(id, "old OCR"))
        assertThat(dao.claimForIndexing(id)).isEqualTo(1)

        assertThat(dao.hardDelete(listOf(id))).isEqualTo(1)
        assertThat(dao.textFor(id)).isNull()

        val committed = dao.saveIndexResult(
            screenshotId = id,
            text = "delayed OCR",
            category = ScreenshotCategory.DOCUMENTS,
            confidence = 0.9f,
            categorySource = CategorySource.AUTOMATIC_TEXT,
            categoryScore = 8f,
            categoryMargin = 5f,
            matchedRuleId = null,
            classifierVersion = 1,
            primaryValue = null,
            primaryAction = null,
            perceptualHash = null,
            blurScore = null,
            indexedAt = 1_800_000_200L,
        )

        assertThat(committed).isFalse()
        assertThat(dao.entityById(id)).isNull()
        assertThat(dao.textFor(id)).isNull()
    }

    @Test
    fun `undo of hidden active claim is pending and rejects delayed commit`() = runTest {
        val id = insert()
        assertThat(dao.claimForIndexing(id)).isEqualTo(1)

        dao.softDelete(listOf(id), deletedAt = 123)
        assertThat(dao.restore(listOf(id))).isEqualTo(1)
        assertThat(row(id).indexState).isEqualTo(IndexState.PENDING)

        val committed = dao.saveIndexResult(
            screenshotId = id,
            text = "delayed OCR after undo",
            category = ScreenshotCategory.DOCUMENTS,
            confidence = 0.9f,
            categorySource = CategorySource.AUTOMATIC_TEXT,
            categoryScore = 8f,
            categoryMargin = 5f,
            matchedRuleId = null,
            classifierVersion = 1,
            primaryValue = null,
            primaryAction = null,
            perceptualHash = null,
            blurScore = null,
            indexedAt = 1_800_000_300L,
        )

        assertThat(committed).isFalse()
        assertThat(row(id).indexState).isEqualTo(IndexState.PENDING)
        assertThat(dao.textFor(id)).isNull()
        assertThat(dao.claimForIndexing(id)).isEqualTo(1)
    }

    @Test
    fun `aggregate progress query matches queue state semantics`() = runTest {
        insert(state = IndexState.INDEXED)
        insert(state = IndexState.PENDING)
        insert(state = IndexState.IN_PROGRESS)
        insert(state = IndexState.FAILED, attemptCount = MAX_INDEX_ATTEMPTS - 1)
        insert(state = IndexState.FAILED, attemptCount = MAX_INDEX_ATTEMPTS)
        insert(state = IndexState.SKIPPED)
        insert(state = IndexState.QUOTA_HELD)
        insert(state = IndexState.PENDING, isDeleted = true)

        val counts = dao.observeProgressCounts().first()

        assertThat(counts.total).isEqualTo(7)
        assertThat(counts.indexedCount).isEqualTo(1)
        assertThat(counts.outstanding).isEqualTo(3)
    }

    @Test
    fun `recovery runs once and never resets a claim made afterward`() = runTest {
        val abandoned = insert(state = IndexState.IN_PROGRESS)
        val barrier = IndexRecoveryBarrier(dao)

        barrier.awaitRecovery()
        assertThat(row(abandoned).indexState).isEqualTo(IndexState.PENDING)

        assertThat(dao.claimForIndexing(abandoned)).isEqualTo(1)

        // Simulate several later entry points reaching the process barrier after
        // this process has started real work. None may run the recovery UPDATE.
        coroutineScope {
            List(4) {
                async(Dispatchers.IO) { barrier.awaitRecovery() }
            }.awaitAll()
        }

        assertThat(row(abandoned).indexState).isEqualTo(IndexState.IN_PROGRESS)
    }

    private suspend fun insert(
        state: IndexState = IndexState.PENDING,
        attemptCount: Int = 0,
        isDeleted: Boolean = false,
    ): Long {
        val mediaStoreId = nextMediaStoreId++
        return dao.insertDiscovered(
            ScreenshotEntity(
                mediaStoreId = mediaStoreId,
                uri = "content://media/external/images/media/$mediaStoreId",
                displayName = "Screenshot_$mediaStoreId.png",
                relativePath = "Pictures/Screenshots/",
                dateAdded = 1_700_000_000L + mediaStoreId,
                sizeBytes = 1_000,
                width = 1080,
                height = 2400,
                indexState = state,
                attemptCount = attemptCount,
                isDeleted = isDeleted,
            ),
        )
    }

    private suspend fun row(id: Long): ScreenshotEntity = dao.byIds(listOf(id)).single()
}
