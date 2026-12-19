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

/** Locks old/new dHash compatibility into the cleanup candidate path. */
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
    fun `two unique but near hashes form a duplicate group`() = runTest {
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

        val report = CleanupAnalyzer(dao).analyze(nowSeconds = 1_000)

        assertThat(report.duplicateGroups).hasSize(1)
        assertThat(report.duplicateGroups.single().keep.id).isEqualTo(oldest)
        assertThat(report.duplicateGroups.single().removable.map { it.id })
            .containsExactly(recompressed)
    }

    private suspend fun insert(
        mediaStoreId: Long,
        dateAdded: Long,
        hash: String,
    ): Long = dao.insertDiscovered(
        ScreenshotEntity(
            mediaStoreId = mediaStoreId,
            uri = "content://media/$mediaStoreId",
            displayName = "Screenshot_$mediaStoreId.png",
            relativePath = "Pictures/Screenshots/",
            dateAdded = dateAdded,
            sizeBytes = 1_000,
            width = 1080,
            height = 2400,
            indexState = IndexState.INDEXED,
            perceptualHash = hash,
            blurScore = 100f,
        ),
    )
}
