package com.shelfie.core.database

import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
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

/** Category ownership invariants exercised against real Room-generated SQL. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CategoryProvenanceTest {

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
    fun `manual category move clears folder rule and classifier evidence atomically`() = runTest {
        val id = insert(
            category = ScreenshotCategory.PAYMENTS,
            categorySource = CategorySource.USER_RULE,
            matchedRuleId = 41,
            classifierVersion = 1,
            categoryScore = 8f,
            categoryMargin = 5f,
            folderId = 9,
        )

        dao.setCategory(id, ScreenshotCategory.DOCUMENTS)

        val moved = row(id)
        assertThat(moved.category).isEqualTo(ScreenshotCategory.DOCUMENTS)
        assertThat(moved.categoryConfidence).isEqualTo(1f)
        assertThat(moved.categorySource).isEqualTo(CategorySource.MANUAL)
        assertThat(moved.matchedRuleId).isNull()
        assertThat(moved.classifierVersion).isEqualTo(0)
        assertThat(moved.categoryScore).isEqualTo(0f)
        assertThat(moved.categoryMargin).isEqualTo(0f)
        assertThat(moved.folderId).isNull()
    }

    @Test
    fun `bulk category move gives every row manual ownership and clears folders`() = runTest {
        val first = insert(
            category = ScreenshotCategory.PAYMENTS,
            categorySource = CategorySource.AUTOMATIC_TEXT,
            categoryScore = 6f,
            categoryMargin = 2f,
            folderId = 7,
        )
        val second = insert(
            category = ScreenshotCategory.PRODUCTS,
            categorySource = CategorySource.USER_RULE,
            matchedRuleId = 22,
            classifierVersion = 1,
            folderId = 8,
        )

        dao.setCategoryForIds(listOf(first, second), ScreenshotCategory.STUDY)

        dao.byIds(listOf(first, second)).forEach { moved ->
            assertThat(moved.category).isEqualTo(ScreenshotCategory.STUDY)
            assertThat(moved.categoryConfidence).isEqualTo(1f)
            assertThat(moved.categorySource).isEqualTo(CategorySource.MANUAL)
            assertThat(moved.matchedRuleId).isNull()
            assertThat(moved.classifierVersion).isEqualTo(0)
            assertThat(moved.categoryScore).isEqualTo(0f)
            assertThat(moved.categoryMargin).isEqualTo(0f)
            assertThat(moved.folderId).isNull()
        }
    }

    @Test
    fun `manual move during in-flight automatic result preserves owned fields`() = runTest {
        val id = insert(
            state = IndexState.PENDING,
            category = ScreenshotCategory.PAYMENTS,
            categorySource = CategorySource.AUTOMATIC_TEXT,
            classifierVersion = 1,
            categoryScore = 9f,
            categoryMargin = 6f,
            primaryValue = "₹100",
            primaryAction = ScreenshotAction.COPY_TEXT,
        )
        dao.setLastError(id, "old failure")

        // The automatic pipeline has already claimed and classified this row.
        assertThat(dao.claimForIndexing(id)).isEqualTo(1)

        // The user moves it before that stale automatic result reaches Room.
        dao.setCategory(id, ScreenshotCategory.DOCUMENTS)
        dao.saveIndexResult(
            screenshotId = id,
            text = "999999 is your OTP",
            category = ScreenshotCategory.OTP_CODES,
            confidence = 0.9f,
            categorySource = CategorySource.AUTOMATIC_TEXT,
            categoryScore = 10f,
            categoryMargin = 8f,
            matchedRuleId = null,
            classifierVersion = 1,
            primaryValue = "999999",
            primaryAction = ScreenshotAction.COPY_CODE,
            perceptualHash = "fedcba9876543210",
            blurScore = 55f,
            indexedAt = 1_900_000_000L,
        )

        val saved = row(id)
        assertThat(saved.category).isEqualTo(ScreenshotCategory.DOCUMENTS)
        assertThat(saved.categoryConfidence).isEqualTo(1f)
        assertThat(saved.categorySource).isEqualTo(CategorySource.MANUAL)
        assertThat(saved.matchedRuleId).isNull()
        assertThat(saved.classifierVersion).isEqualTo(0)
        assertThat(saved.categoryScore).isEqualTo(0f)
        assertThat(saved.categoryMargin).isEqualTo(0f)
        assertThat(saved.primaryValue).isEqualTo("₹100")
        assertThat(saved.primaryAction).isEqualTo(ScreenshotAction.COPY_TEXT)

        // Non-category indexing work still commits.
        assertThat(saved.indexState).isEqualTo(IndexState.INDEXED)
        assertThat(dao.textFor(id)).isEqualTo("999999 is your OTP")
        assertThat(saved.perceptualHash).isEqualTo("fedcba9876543210")
        assertThat(saved.blurScore).isEqualTo(55f)
        assertThat(saved.indexedAt).isEqualTo(1_900_000_000L)
        assertThat(saved.lastError).isNull()
    }

    @Test
    fun `rule assignment and removal affect only rows owned by that rule`() = runTest {
        val first = insert(state = IndexState.INDEXED)
        val second = insert(state = IndexState.INDEXED)
        val manual = insert(
            state = IndexState.INDEXED,
            categorySource = CategorySource.MANUAL,
            confidence = 1f,
        )
        val filedUnsorted = insert(
            state = IndexState.INDEXED,
            folderId = 12,
        )
        val otherRule = insert(state = IndexState.INDEXED)

        val assigned = dao.setCategoryForRule(
            ids = listOf(first, second, manual, filedUnsorted),
            category = ScreenshotCategory.PRODUCTS,
            ruleId = 42,
            classifierVersion = 1,
        )
        dao.setCategoryForRule(
            ids = listOf(otherRule),
            category = ScreenshotCategory.TICKETS,
            ruleId = 99,
            classifierVersion = 1,
        )

        assertThat(assigned).isEqualTo(2)
        assertThat(row(first).categorySource).isEqualTo(CategorySource.USER_RULE)
        assertThat(row(first).categoryConfidence).isEqualTo(1f)
        assertThat(row(first).matchedRuleId).isEqualTo(42)
        assertThat(row(first).classifierVersion).isEqualTo(1)
        assertThat(row(second).matchedRuleId).isEqualTo(42)
        assertThat(row(manual).categorySource).isEqualTo(CategorySource.MANUAL)
        val stillFiled = row(filedUnsorted)
        assertThat(stillFiled.category).isEqualTo(ScreenshotCategory.NOT_SORTED)
        assertThat(stillFiled.categorySource).isEqualTo(CategorySource.UNSORTED)
        assertThat(stillFiled.folderId).isEqualTo(12)

        // A direct move wins even before the rule is removed.
        dao.setCategory(second, ScreenshotCategory.DOCUMENTS)
        val requeued = dao.clearRuleAndRequeue(42)

        assertThat(requeued).isEqualTo(1)
        val released = row(first)
        assertThat(released.indexState).isEqualTo(IndexState.PENDING)
        assertThat(released.category).isEqualTo(ScreenshotCategory.NOT_SORTED)
        assertThat(released.categoryConfidence).isEqualTo(0f)
        assertThat(released.categorySource).isEqualTo(CategorySource.UNSORTED)
        assertThat(released.matchedRuleId).isNull()

        val manuallyMoved = row(second)
        assertThat(manuallyMoved.indexState).isEqualTo(IndexState.INDEXED)
        assertThat(manuallyMoved.category).isEqualTo(ScreenshotCategory.DOCUMENTS)
        assertThat(manuallyMoved.categorySource).isEqualTo(CategorySource.MANUAL)

        assertThat(row(manual).categorySource).isEqualTo(CategorySource.MANUAL)
        assertThat(row(otherRule).categorySource).isEqualTo(CategorySource.USER_RULE)
        assertThat(row(otherRule).matchedRuleId).isEqualTo(99)
    }

    @Test
    fun `rule repoint refreshes owned rows and protects manual rows`() = runTest {
        val owned = insert(
            state = IndexState.INDEXED,
            category = ScreenshotCategory.DOCUMENTS,
            categorySource = CategorySource.USER_RULE,
            confidence = 1f,
            matchedRuleId = 42,
            classifierVersion = 1,
            primaryValue = "old document value",
            primaryAction = ScreenshotAction.COPY_TEXT,
            folderId = 7,
        )
        val manual = insert(
            state = IndexState.INDEXED,
            category = ScreenshotCategory.DOCUMENTS,
            categorySource = CategorySource.MANUAL,
            confidence = 1f,
            // Deliberately malformed legacy evidence: source remains authoritative.
            matchedRuleId = 42,
            primaryValue = "manual value",
        )
        val otherRule = insert(
            state = IndexState.INDEXED,
            category = ScreenshotCategory.TICKETS,
            categorySource = CategorySource.USER_RULE,
            confidence = 1f,
            matchedRuleId = 99,
        )

        val refreshed = dao.repointRuleAndRequeue(
            ruleId = 42,
            category = ScreenshotCategory.PAYMENTS,
            classifierVersion = 1,
        )

        assertThat(refreshed).isEqualTo(1)
        val repointed = row(owned)
        assertThat(repointed.category).isEqualTo(ScreenshotCategory.PAYMENTS)
        assertThat(repointed.categorySource).isEqualTo(CategorySource.USER_RULE)
        assertThat(repointed.matchedRuleId).isEqualTo(42)
        assertThat(repointed.indexState).isEqualTo(IndexState.PENDING)
        assertThat(repointed.attemptCount).isEqualTo(0)
        assertThat(repointed.primaryValue).isNull()
        assertThat(repointed.primaryAction).isNull()
        assertThat(repointed.folderId).isEqualTo(7)

        assertThat(row(manual).category).isEqualTo(ScreenshotCategory.DOCUMENTS)
        assertThat(row(manual).categorySource).isEqualTo(CategorySource.MANUAL)
        assertThat(row(manual).primaryValue).isEqualTo("manual value")
        assertThat(row(otherRule).category).isEqualTo(ScreenshotCategory.TICKETS)
    }

    private suspend fun insert(
        state: IndexState = IndexState.PENDING,
        category: ScreenshotCategory = ScreenshotCategory.NOT_SORTED,
        categorySource: CategorySource = CategorySource.UNSORTED,
        confidence: Float = 0f,
        matchedRuleId: Long? = null,
        classifierVersion: Int = 0,
        categoryScore: Float = 0f,
        categoryMargin: Float = 0f,
        primaryValue: String? = null,
        primaryAction: ScreenshotAction? = null,
        folderId: Long? = null,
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
                category = category,
                categoryConfidence = confidence,
                categorySource = categorySource,
                matchedRuleId = matchedRuleId,
                classifierVersion = classifierVersion,
                categoryScore = categoryScore,
                categoryMargin = categoryMargin,
                primaryValue = primaryValue,
                primaryAction = primaryAction,
                folderId = folderId,
            ),
        )
    }

    private suspend fun row(id: Long): ScreenshotEntity = dao.byIds(listOf(id)).single()
}
