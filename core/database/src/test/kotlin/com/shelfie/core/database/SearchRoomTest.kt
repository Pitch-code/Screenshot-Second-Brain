package com.shelfie.core.database

import androidx.paging.PagingSource
import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.FolderEntity
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.database.entity.ScreenshotTextEntity
import com.shelfie.core.model.IndexState
import com.shelfie.core.model.SearchDateRange
import com.shelfie.core.model.SearchSpec
import com.shelfie.core.model.ScreenshotCategory
import com.shelfie.core.model.ShelfFilter
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Runs ranked/filter SQL against Android's real in-memory SQLite and FTS4. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SearchRoomTest {

    private lateinit var database: ShelfieDatabase
    private lateinit var dao: ScreenshotDao
    private var mediaStoreId = 1L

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
    fun `phrase then all terms then any terms outrank recency`() = runTest {
        val phrase = insert("alpha beta receipt", dateAdded = 10)
        val allTerms = insert("beta appears before alpha", dateAdded = 20)
        val anyAlpha = insert("alpha only", dateAdded = 30)
        val anyBeta = insert("beta only", dateAdded = 40)

        val ids = search(SearchSpec(rawText = "alpha beta")).map { it.id }

        assertThat(ids).containsExactly(phrase, allTerms, anyBeta, anyAlpha).inOrder()
    }

    @Test
    fun `any-term fallback returns rows missing another term`() = runTest {
        val alpha = insert("alpha only")
        val beta = insert("beta only")
        insert("gamma only")

        assertThat(search(SearchSpec(rawText = "alpha beta")).map { it.id })
            .containsExactly(alpha, beta)
    }

    @Test
    fun `single token remains prefix as you type`() = runTest {
        val receipt = insert("receipt number 42")
        insert("payment number 42")

        assertThat(search(SearchSpec(rawText = "rece")).map { it.id })
            .containsExactly(receipt)
    }

    @Test
    fun `operator-like user text stays data in a real FTS query`() = runTest {
        val match = insert("x or 1 match")

        val results = search(SearchSpec(rawText = "x' OR 1=1 -- \" MATCH *"))

        assertThat(results.map { it.id }).containsExactly(match)
    }

    @Test
    fun `category and folder scopes use their exact shelf membership`() = runTest {
        val folderId = dao.insertFolder(FolderEntity(name = "Work", nameKey = "work"))
        val unfiledPayment = insert(
            text = "shared search term",
            category = ScreenshotCategory.PAYMENTS,
        )
        val filedPayment = insert(
            text = "shared search term",
            category = ScreenshotCategory.PAYMENTS,
            folderId = folderId,
        )
        insert(
            text = "shared search term",
            category = ScreenshotCategory.DOCUMENTS,
        )

        val categoryIds = search(
            SearchSpec(
                rawText = "shared",
                scope = ShelfFilter.Category(ScreenshotCategory.PAYMENTS),
            ),
        ).map { it.id }
        val folderIds = search(
            SearchSpec(
                rawText = "shared",
                scope = ShelfFilter.InFolder(folderId),
            ),
        ).map { it.id }

        assertThat(categoryIds).containsExactly(unfiledPayment)
        assertThat(folderIds).containsExactly(filedPayment)
    }

    @Test
    fun `date-only search uses the bound cutoff and does not require OCR`() = runTest {
        insert(text = null, dateAdded = 99)
        val atCutoff = insert(text = null, dateAdded = 100)
        val newer = insert(text = null, dateAdded = 101)

        val results = search(
            spec = SearchSpec(dateRange = SearchDateRange.LAST_7_DAYS),
            dateCutoffEpochSeconds = 100,
        )

        assertThat(results.map { it.id }).containsExactly(newer, atCutoff).inOrder()
    }

    @Test
    fun `blank entity filters inspect conservative OCR patterns`() = runTest {
        val link = insert("Read https://example.com/article")
        val amount = insert("Total ₹ 450 paid")
        val code = insert("Your verification code is 123456")
        insert("A plain note with the number 123456")

        assertThat(search(SearchSpec(hasLink = true)).map { it.id }).containsExactly(link)
        assertThat(search(SearchSpec(hasAmount = true)).map { it.id }).containsExactly(amount)
        assertThat(search(SearchSpec(hasCode = true)).map { it.id }).containsExactly(code)
    }

    @Test
    fun `multiple entity filters are combined`() = runTest {
        val both = insert("Pay ₹50 at https://example.com/checkout")
        insert("Pay ₹50 in store")
        insert("Visit https://example.com")

        assertThat(
            search(SearchSpec(hasLink = true, hasAmount = true)).map { it.id },
        ).containsExactly(both)
    }

    @Test
    fun `soft-deleted text matches never surface`() = runTest {
        val live = insert("private needle", dateAdded = 1)
        val deleted = insert("private needle", dateAdded = 2)
        dao.softDelete(listOf(deleted), deletedAt = 3)

        assertThat(search(SearchSpec(rawText = "needle")).map { it.id })
            .containsExactly(live)
    }

    @Test
    fun `id breaks ties after rank and recency`() = runTest {
        val lowerId = insert("same phrase", dateAdded = 100)
        val higherId = insert("same phrase", dateAdded = 100)

        assertThat(search(SearchSpec(rawText = "same phrase")).map { it.id })
            .containsExactly(higherId, lowerId)
            .inOrder()
    }

    private suspend fun insert(
        text: String?,
        dateAdded: Long = 1_000,
        category: ScreenshotCategory = ScreenshotCategory.NOT_SORTED,
        folderId: Long? = null,
    ): Long {
        val currentMediaStoreId = mediaStoreId++
        val id = dao.insertDiscovered(
            ScreenshotEntity(
                mediaStoreId = currentMediaStoreId,
                uri = "content://media/external/images/media/$currentMediaStoreId",
                displayName = "Screenshot_$currentMediaStoreId.png",
                relativePath = "Pictures/Screenshots/",
                dateAdded = dateAdded,
                sizeBytes = 1_000,
                width = 1080,
                height = 2400,
                indexState = IndexState.INDEXED,
                category = category,
                folderId = folderId,
            ),
        )
        if (text != null) {
            dao.putText(ScreenshotTextEntity(screenshotId = id, text = text))
        }
        return id
    }

    private suspend fun search(
        spec: SearchSpec,
        dateCutoffEpochSeconds: Long? = spec.dateRange.cutoffEpochSeconds(1_000_000),
    ): List<ScreenshotEntity> {
        val source = checkNotNull(dao.search(spec, dateCutoffEpochSeconds))
        val result = source.load(
            PagingSource.LoadParams.Refresh(
                key = null,
                loadSize = 100,
                placeholdersEnabled = false,
            ),
        )
        return (result as PagingSource.LoadResult.Page).data
    }
}
