package com.shelfie.core.database

import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.database.dao.SQL_ID_CHUNK
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.database.entity.ScreenshotTextEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Permanent deletion invariants exercised against Room's real SQLite tables. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeletionIntegrityTest {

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
    fun `hard delete removes standalone FTS first and reports actual rows`() = runTest {
        val first = insertWithText("bank OTP 123456")
        val second = insertWithText("private note")
        val unaffected = insertWithText("keep this")

        val removed = dao.hardDelete(
            listOf(first, first, 999_999L, second),
        )

        assertThat(removed).isEqualTo(2)
        assertThat(dao.entityById(first)).isNull()
        assertThat(dao.entityById(second)).isNull()
        assertThat(dao.textFor(first)).isNull()
        assertThat(dao.textFor(second)).isNull()
        assertThat(dao.entityById(unaffected)).isNotNull()
        assertThat(dao.textFor(unaffected)).isEqualTo("keep this")
    }

    @Test
    fun `empty hard delete changes nothing and returns zero`() = runTest {
        val unaffected = insertWithText("still searchable")

        assertThat(dao.hardDelete(emptyList())).isEqualTo(0)

        assertThat(dao.entityById(unaffected)).isNotNull()
        assertThat(dao.textFor(unaffected)).isEqualTo("still searchable")
    }

    @Test
    fun `hard delete chunks ids beyond legacy SQLite variable limit`() = runTest {
        val count = SQL_ID_CHUNK * 2 + 17
        val entities = List(count) { entity(nextMediaStoreId++) }
        val ids = dao.insertDiscoveredAll(entities)
        val unaffected = insertWithText("unaffected")

        // Text on both sides of every chunk boundary proves the standalone FTS rows
        // are cleared along with the larger screenshot set.
        listOf(0, SQL_ID_CHUNK - 1, SQL_ID_CHUNK, count - 1).forEach { index ->
            dao.putText(ScreenshotTextEntity(ids[index], "secret-$index"))
        }

        val removed = dao.hardDelete(ids + ids.first())

        assertThat(removed).isEqualTo(count)
        assertThat(dao.entityById(ids.first())).isNull()
        assertThat(dao.entityById(ids.last())).isNull()
        listOf(0, SQL_ID_CHUNK - 1, SQL_ID_CHUNK, count - 1).forEach { index ->
            assertThat(dao.textFor(ids[index])).isNull()
        }
        assertThat(dao.entityById(unaffected)).isNotNull()
        assertThat(dao.textFor(unaffected)).isEqualTo("unaffected")
    }

    @Test
    fun `expired purge removes only rows strictly before threshold and their FTS`() = runTest {
        val expiredFirst = insertWithText("expired one", isDeleted = true, deletedAt = 98)
        val expiredSecond = insertWithText("expired two", isDeleted = true, deletedAt = 99)
        val atBoundary = insertWithText("boundary", isDeleted = true, deletedAt = 100)
        val newer = insertWithText("newer", isDeleted = true, deletedAt = 101)
        val active = insertWithText("active", isDeleted = false, deletedAt = 1)

        val removed = dao.purgeDeletedBefore(threshold = 100)

        assertThat(removed).isEqualTo(2)
        listOf(expiredFirst, expiredSecond).forEach { id ->
            assertThat(dao.entityById(id)).isNull()
            assertThat(dao.textFor(id)).isNull()
        }
        mapOf(
            atBoundary to "boundary",
            newer to "newer",
            active to "active",
        ).forEach { (id, text) ->
            assertThat(dao.entityById(id)).isNotNull()
            assertThat(dao.textFor(id)).isEqualTo(text)
        }
    }

    private suspend fun insertWithText(
        text: String,
        isDeleted: Boolean = false,
        deletedAt: Long? = null,
    ): Long {
        val id = dao.insertDiscovered(
            entity(nextMediaStoreId++).copy(
                isDeleted = isDeleted,
                deletedAt = deletedAt,
            ),
        )
        dao.putText(ScreenshotTextEntity(id, text))
        return id
    }

    private fun entity(mediaStoreId: Long) = ScreenshotEntity(
        mediaStoreId = mediaStoreId,
        uri = "content://media/external/images/media/$mediaStoreId",
        displayName = "Screenshot_$mediaStoreId.png",
        relativePath = "Pictures/Screenshots/",
        dateAdded = 1_700_000_000L + mediaStoreId,
        sizeBytes = 1_000,
        width = 1080,
        height = 2400,
    )
}
