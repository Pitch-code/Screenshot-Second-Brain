package com.shelfie.core.database

import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.shelfie.core.database.dao.MAX_INDEX_ATTEMPTS
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.model.IndexState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
