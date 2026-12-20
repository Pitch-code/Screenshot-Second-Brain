package com.shelfie.core.database

import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.database.entity.ScreenshotTextEntity
import com.shelfie.core.model.CategorySource
import com.shelfie.core.model.IndexState
import com.shelfie.core.model.ScreenshotAction
import com.shelfie.core.model.ScreenshotCategory
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Classification-only refresh invariants exercised against Room-generated SQL. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ClassificationRefreshDaoTest {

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
    fun `classification-only update preserves indexed state text quality folder and file metadata`() = runTest {
        val originalText = "Payment successful ₹840 paid to Neha via UPI"
        val id = insert(
            state = IndexState.INDEXED,
            category = ScreenshotCategory.NOT_SORTED,
            source = CategorySource.UNSORTED,
            classifierVersion = 1,
            folderId = 73,
        )
        dao.putText(ScreenshotTextEntity(id, originalText))

        assertThat(dao.nextClassificationRefreshCandidates(2, 10).map { it.id })
            .containsExactly(id)

        val updated = dao.updateClassificationOnly(
            id = id,
            category = ScreenshotCategory.PAYMENTS,
            confidence = 0.7f,
            categorySource = CategorySource.AUTOMATIC_TEXT,
            categoryScore = 9f,
            categoryMargin = 7f,
            matchedRuleId = null,
            classifierVersion = 2,
            primaryValue = "840",
            primaryAction = ScreenshotAction.COPY_TEXT,
        )

        assertThat(updated).isEqualTo(1)
        val saved = row(id)
        assertThat(saved.category).isEqualTo(ScreenshotCategory.PAYMENTS)
        assertThat(saved.categorySource).isEqualTo(CategorySource.AUTOMATIC_TEXT)
        assertThat(saved.classifierVersion).isEqualTo(2)
        assertThat(saved.categoryScore).isEqualTo(9f)
        assertThat(saved.categoryMargin).isEqualTo(7f)
        assertThat(saved.primaryValue).isEqualTo("840")

        assertThat(dao.textFor(id)).isEqualTo(originalText)
        assertThat(saved.indexState).isEqualTo(IndexState.INDEXED)
        assertThat(saved.attemptCount).isEqualTo(2)
        assertThat(saved.perceptualHash).isEqualTo("0123456789abcdef")
        assertThat(saved.blurScore).isEqualTo(41.5f)
        assertThat(saved.indexedAt).isEqualTo(1_800_000_123L)
        assertThat(saved.lastError).isEqualTo("old OCR diagnostic")
        assertThat(saved.folderId).isEqualTo(73)
        assertThat(saved.uri).endsWith("/$id")
        assertThat(saved.displayName).isEqualTo("Screenshot_$id.png")
        assertThat(saved.isDeleted).isFalse()
    }

    @Test
    fun `all non-indexed states are excluded from refresh and visual normalization`() = runTest {
        val rows = mutableMapOf<IndexState, Long>()
        val visualRows = mutableMapOf<IndexState, Long>()
        val snapshots = mutableMapOf<Long, ScreenshotEntity>()
        IndexState.entries
            .filterNot { it == IndexState.INDEXED }
            .forEach { state ->
                val id = insert(
                    state = state,
                    category = ScreenshotCategory.NOT_SORTED,
                    source = CategorySource.UNSORTED,
                    classifierVersion = 1,
                    folderId = state.ordinal.toLong() + 100,
                )
                dao.putText(ScreenshotTextEntity(id, "Payment successful ₹${state.ordinal + 10}"))
                rows[state] = id
                snapshots[id] = row(id)

                val visualId = insert(
                    state = state,
                    category = ScreenshotCategory.PETS_ANIMALS,
                    source = CategorySource.AUTOMATIC_TEXT,
                    classifierVersion = 0,
                    folderId = state.ordinal.toLong() + 200,
                )
                visualRows[state] = visualId
                snapshots[visualId] = row(visualId)
            }

        assertThat(dao.nextClassificationRefreshCandidates(2, 20)).isEmpty()
        assertThat(dao.classificationRefreshCandidateCount(2)).isEqualTo(0)
        assertThat(dao.normalizeLegacyVisualClassifications(2)).isEqualTo(0)

        rows.forEach { (state, id) ->
            assertThat(attemptClassificationUpdate(id)).isEqualTo(0)
            assertThat(row(id)).isEqualTo(snapshots.getValue(id))
            assertThat(row(id).indexState).isEqualTo(state)
        }
        visualRows.forEach { (state, id) ->
            assertThat(row(id)).isEqualTo(snapshots.getValue(id))
            assertThat(row(id).indexState).isEqualTo(state)
        }
    }

    @Test
    fun `update rechecks indexed state after candidate selection`() = runTest {
        val id = insert(
            state = IndexState.INDEXED,
            category = ScreenshotCategory.NOT_SORTED,
            source = CategorySource.UNSORTED,
            classifierVersion = 1,
            folderId = null,
        )
        dao.putText(ScreenshotTextEntity(id, "Payment successful ₹500 paid via UPI"))

        assertThat(dao.nextClassificationRefreshCandidates(2, 10).map { it.id })
            .containsExactly(id)
        assertThat(dao.requeueAllIndexed()).isEqualTo(1)
        assertThat(attemptClassificationUpdate(id)).isEqualTo(0)

        val saved = row(id)
        assertThat(saved.indexState).isEqualTo(IndexState.PENDING)
        assertThat(saved.category).isEqualTo(ScreenshotCategory.NOT_SORTED)
        assertThat(saved.classifierVersion).isEqualTo(1)
    }

    @Test
    fun `deleted rows are excluded from classification refresh`() = runTest {
        val id = insert(
            category = ScreenshotCategory.PAYMENTS,
            source = CategorySource.AUTOMATIC_TEXT,
            classifierVersion = 1,
            folderId = null,
            isDeleted = true,
        )
        dao.putText(ScreenshotTextEntity(id, "Payment successful ₹500"))

        assertThat(dao.nextClassificationRefreshCandidates(2, 10)).isEmpty()
        assertThat(dao.classificationRefreshCandidateCount(2)).isEqualTo(0)
        assertThat(
            dao.updateClassificationOnly(
                id = id,
                category = ScreenshotCategory.NOT_SORTED,
                confidence = 0f,
                categorySource = CategorySource.UNSORTED,
                categoryScore = 0f,
                categoryMargin = 0f,
                matchedRuleId = null,
                classifierVersion = 2,
                primaryValue = null,
                primaryAction = ScreenshotAction.COPY_TEXT,
            ),
        ).isEqualTo(0)
        assertThat(row(id).classifierVersion).isEqualTo(1)
    }

    @Test
    fun `manual ownership is excluded at selection and guarded at update`() = runTest {
        val id = insert(
            category = ScreenshotCategory.DOCUMENTS,
            source = CategorySource.MANUAL,
            classifierVersion = 0,
            folderId = 19,
        )
        dao.putText(ScreenshotTextEntity(id, "483920 is your OTP"))

        assertThat(dao.nextClassificationRefreshCandidates(2, 10)).isEmpty()
        assertThat(
            dao.updateClassificationOnly(
                id = id,
                category = ScreenshotCategory.OTP_CODES,
                confidence = 0.8f,
                categorySource = CategorySource.AUTOMATIC_TEXT,
                categoryScore = 8f,
                categoryMargin = 8f,
                matchedRuleId = null,
                classifierVersion = 2,
                primaryValue = "483920",
                primaryAction = ScreenshotAction.COPY_CODE,
            ),
        ).isEqualTo(0)

        val saved = row(id)
        assertThat(saved.category).isEqualTo(ScreenshotCategory.DOCUMENTS)
        assertThat(saved.categorySource).isEqualTo(CategorySource.MANUAL)
        assertThat(saved.classifierVersion).isEqualTo(0)
        assertThat(saved.folderId).isEqualTo(19)
        assertThat(dao.textFor(id)).isEqualTo("483920 is your OTP")
    }

    @Test
    fun `legacy visual rows are normalized and never selected for text refresh`() = runTest {
        val id = insert(
            category = ScreenshotCategory.PETS_ANIMALS,
            source = CategorySource.AUTOMATIC_TEXT,
            classifierVersion = 0,
            folderId = 31,
        )
        dao.putText(ScreenshotTextEntity(id, ""))

        assertThat(dao.normalizeLegacyVisualClassifications(2)).isEqualTo(1)
        assertThat(dao.nextClassificationRefreshCandidates(2, 10)).isEmpty()

        val saved = row(id)
        assertThat(saved.category).isEqualTo(ScreenshotCategory.PETS_ANIMALS)
        assertThat(saved.categorySource).isEqualTo(CategorySource.AUTOMATIC_VISUAL)
        assertThat(saved.classifierVersion).isEqualTo(2)
        assertThat(saved.indexState).isEqualTo(IndexState.INDEXED)
        assertThat(saved.perceptualHash).isEqualTo("0123456789abcdef")
        assertThat(saved.blurScore).isEqualTo(41.5f)
        assertThat(saved.folderId).isEqualTo(31)
        assertThat(dao.textFor(id)).isEmpty()
    }

    private suspend fun attemptClassificationUpdate(id: Long): Int =
        dao.updateClassificationOnly(
            id = id,
            category = ScreenshotCategory.PAYMENTS,
            confidence = 0.7f,
            categorySource = CategorySource.AUTOMATIC_TEXT,
            categoryScore = 9f,
            categoryMargin = 7f,
            matchedRuleId = null,
            classifierVersion = 2,
            primaryValue = "500",
            primaryAction = ScreenshotAction.COPY_TEXT,
        )

    private suspend fun insert(
        state: IndexState = IndexState.INDEXED,
        category: ScreenshotCategory,
        source: CategorySource,
        classifierVersion: Int,
        folderId: Long?,
        isDeleted: Boolean = false,
    ): Long {
        val mediaStoreId = nextMediaStoreId++
        val id = dao.insertDiscovered(
            ScreenshotEntity(
                mediaStoreId = mediaStoreId,
                uri = "content://media/external/images/media/$mediaStoreId",
                displayName = "Screenshot_$mediaStoreId.png",
                relativePath = "Pictures/Screenshots/",
                dateAdded = 1_700_000_000L + mediaStoreId,
                sizeBytes = 1_234,
                width = 1080,
                height = 2400,
                indexState = state,
                category = category,
                categoryConfidence = if (source == CategorySource.MANUAL) 1f else 0.2f,
                categorySource = source,
                classifierVersion = classifierVersion,
                categoryScore = 1f,
                categoryMargin = 0.5f,
                primaryValue = "old value",
                primaryAction = ScreenshotAction.SHARE,
                perceptualHash = "0123456789abcdef",
                blurScore = 41.5f,
                indexedAt = 1_800_000_123L,
                attemptCount = 2,
                isDeleted = isDeleted,
                deletedAt = if (isDeleted) 1_800_000_500L else null,
                lastError = "old OCR diagnostic",
                folderId = folderId,
            ),
        )
        return id
    }

    private suspend fun row(id: Long): ScreenshotEntity = dao.byIds(listOf(id)).single()
}
