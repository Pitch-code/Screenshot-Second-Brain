package com.shelfie.core.database

import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.database.dao.CONFIRMATION_STAGED_AT
import com.shelfie.core.database.dao.LEGACY_MEDIA_TOMBSTONE_DELETED_AT
import com.shelfie.core.database.dao.SQL_ID_CHUNK
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.database.entity.ScreenshotTextEntity
import com.shelfie.core.model.IndexState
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

        val expiredIds = dao.deletedBefore(threshold = 100).map { it.id }
        val removed = dao.hardDelete(expiredIds)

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

    @Test
    fun `legacy tombstone blocks rediscovery restore and expiry until file is pruned`() = runTest {
        val mediaStoreId = nextMediaStoreId++
        val original = entity(mediaStoreId)
        val id = dao.insertDiscovered(original)
        dao.putText(ScreenshotTextEntity(id, "private legacy OCR"))

        assertThat(dao.markLegacyMediaTombstones(listOf(id))).isEqualTo(1)

        val tombstone = checkNotNull(dao.entityById(id))
        assertThat(tombstone.isDeleted).isTrue()
        assertThat(tombstone.deletedAt).isEqualTo(LEGACY_MEDIA_TOMBSTONE_DELETED_AT)
        assertThat(tombstone.displayName).isEmpty()
        assertThat(tombstone.uri).isEmpty()
        assertThat(tombstone.sizeBytes).isEqualTo(0)
        assertThat(dao.textFor(id)).isNull()

        // Discovery uses INSERT OR IGNORE on the unique MediaStore id. Keeping the
        // minimal row means a still-present legacy file cannot become visible again.
        val rediscovered = dao.insertDiscovered(
            original.copy(displayName = "rediscovered.png", dateAdded = original.dateAdded + 1),
        )
        assertThat(rediscovered).isEqualTo(-1L)
        assertThat(dao.entityById(id)?.deletedAt)
            .isEqualTo(LEGACY_MEDIA_TOMBSTONE_DELETED_AT)

        assertThat(dao.restore(listOf(id))).isEqualTo(0)
        assertThat(dao.softDelete(listOf(id), deletedAt = 123)).isEqualTo(0)
        assertThat(dao.entityById(id)?.deletedAt)
            .isEqualTo(LEGACY_MEDIA_TOMBSTONE_DELETED_AT)
        assertThat(dao.deletedBefore(Long.MAX_VALUE)).isEmpty()
        assertThat(dao.entityById(id)).isNotNull()

        // Once MediaStore no longer reports the file, normal prune may remove the
        // conflict row and its already-cleared FTS data.
        assertThat(dao.removeByMediaStoreIds(listOf(mediaStoreId))).isEqualTo(1)
        assertThat(dao.entityById(id)).isNull()
    }

    @Test
    fun `atomic hide and restore handle more than one SQLite chunk`() = runTest {
        val count = SQL_ID_CHUNK + 37
        val ids = dao.insertDiscoveredAll(List(count) { entity(nextMediaStoreId++) })

        assertThat(dao.softDelete(ids, deletedAt = 123)).isEqualTo(count)
        assertThat(dao.entityById(ids.first())?.isDeleted).isTrue()
        assertThat(dao.entityById(ids[SQL_ID_CHUNK])?.isDeleted).isTrue()
        assertThat(dao.entityById(ids.last())?.isDeleted).isTrue()

        assertThat(dao.restore(ids)).isEqualTo(count)
        assertThat(dao.entityById(ids.first())?.isDeleted).isFalse()
        assertThat(dao.entityById(ids[SQL_ID_CHUNK])?.isDeleted).isFalse()
        assertThat(dao.entityById(ids.last())?.isDeleted).isFalse()
    }

    @Test
    fun `later hide chunk failure rolls back every earlier chunk`() = runTest {
        val count = SQL_ID_CHUNK + 17
        val ids = dao.insertDiscoveredAll(List(count) { entity(nextMediaStoreId++) })
        val failingId = ids[SQL_ID_CHUNK + 3]
        database.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER fail_atomic_hide
            BEFORE UPDATE OF is_deleted ON screenshots
            WHEN NEW.id = $failingId AND NEW.is_deleted = 1
            BEGIN
                SELECT RAISE(ABORT, 'forced hide failure');
            END
            """.trimIndent(),
        )

        var threw = false
        try {
            dao.softDelete(ids, deletedAt = 456)
        } catch (_: Throwable) {
            threw = true
        }

        assertThat(threw).isTrue()
        assertThat(dao.entityById(ids.first())?.isDeleted).isFalse()
        assertThat(dao.entityById(ids[SQL_ID_CHUNK - 1])?.isDeleted).isFalse()
        assertThat(dao.entityById(failingId)?.isDeleted).isFalse()
        assertThat(dao.entityById(ids.last())?.isDeleted).isFalse()
    }

    @Test
    fun `later restore chunk failure rolls back every earlier chunk`() = runTest {
        val count = SQL_ID_CHUNK + 17
        val ids = dao.insertDiscoveredAll(List(count) { entity(nextMediaStoreId++) })
        dao.softDelete(ids, deletedAt = 789)
        val failingId = ids[SQL_ID_CHUNK + 3]
        database.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER fail_atomic_restore
            BEFORE UPDATE OF is_deleted ON screenshots
            WHEN NEW.id = $failingId AND NEW.is_deleted = 0
            BEGIN
                SELECT RAISE(ABORT, 'forced restore failure');
            END
            """.trimIndent(),
        )

        var threw = false
        try {
            dao.restore(ids)
        } catch (_: Throwable) {
            threw = true
        }

        assertThat(threw).isTrue()
        assertThat(dao.entityById(ids.first())?.isDeleted).isTrue()
        assertThat(dao.entityById(ids[SQL_ID_CHUNK - 1])?.isDeleted).isTrue()
        assertThat(dao.entityById(failingId)?.isDeleted).isTrue()
        assertThat(dao.entityById(ids.last())?.isDeleted).isTrue()
    }

    @Test
    fun `lost confirmation staging beyond one chunk is recoverable and cannot expire`() = runTest {
        val count = SQL_ID_CHUNK + 41
        val ids = dao.insertDiscoveredAll(List(count) { entity(nextMediaStoreId++) })

        assertThat(dao.stagePermanentConfirmation(ids)).isEqualTo(count)
        assertThat(dao.entityById(ids.first())?.deletedAt).isEqualTo(CONFIRMATION_STAGED_AT)
        assertThat(dao.entityById(ids[SQL_ID_CHUNK])?.deletedAt)
            .isEqualTo(CONFIRMATION_STAGED_AT)
        assertThat(dao.entityById(ids.last())?.deletedAt).isEqualTo(CONFIRMATION_STAGED_AT)
        assertThat(dao.deletedBefore(Long.MAX_VALUE)).isEmpty()
        assertThat(dao.restore(ids)).isEqualTo(0)
        assertThat(dao.entityById(ids.first())?.deletedAt).isEqualTo(CONFIRMATION_STAGED_AT)

        assertThat(dao.restoreConfirmationStaged(ids)).isEqualTo(count)
        assertThat(dao.entityById(ids.first())?.isDeleted).isFalse()
        assertThat(dao.entityById(ids[SQL_ID_CHUNK])?.isDeleted).isFalse()
        assertThat(dao.entityById(ids.last())?.isDeleted).isFalse()
    }

    @Test
    fun `restoring hidden active claims always returns them to pending`() = runTest {
        suspend fun activeRow(): Long = dao.insertDiscovered(
            entity(nextMediaStoreId++).copy(indexState = IndexState.IN_PROGRESS),
        )

        val ordinary = activeRow()
        dao.softDelete(listOf(ordinary), deletedAt = 123)
        assertThat(dao.restore(listOf(ordinary))).isEqualTo(1)
        assertThat(dao.entityById(ordinary)?.indexState).isEqualTo(IndexState.PENDING)

        val staged = activeRow()
        dao.stagePermanentConfirmation(listOf(staged))
        assertThat(dao.restoreConfirmationStaged(listOf(staged))).isEqualTo(1)
        assertThat(dao.entityById(staged)?.indexState).isEqualTo(IndexState.PENDING)

        val pending = activeRow()
        dao.markPermanentDeletionPending(listOf(pending))
        assertThat(dao.restorePermanentDeletionPending(listOf(pending))).isEqualTo(1)
        assertThat(dao.entityById(pending)?.indexState).isEqualTo(IndexState.PENDING)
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
