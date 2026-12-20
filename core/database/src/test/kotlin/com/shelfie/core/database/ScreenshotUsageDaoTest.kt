package com.shelfie.core.database

import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.model.ScreenshotSource
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Schema-v6 local metadata and cleanup semantics against Room-generated SQL. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ScreenshotUsageDaoTest {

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
    fun `recordOpened increments atomically and keeps the latest timestamp`() = runTest {
        val id = insert(dateAdded = 100)

        assertThat(dao.recordOpened(id, openedAt = 1_000)).isEqualTo(1)
        assertThat(dao.recordOpened(id, openedAt = 2_000)).isEqualTo(1)

        val row = dao.entityById(id)!!
        assertThat(row.openCount).isEqualTo(2)
        assertThat(row.lastOpenedAt).isEqualTo(2_000)
    }

    @Test
    fun `note Keep and reminder persist and can be cleared independently`() = runTest {
        val id = insert(dateAdded = 100)

        assertThat(dao.setUserNote(id, "Buy this locally")).isEqualTo(1)
        assertThat(dao.setKept(id, true)).isEqualTo(1)
        assertThat(dao.setReminderAt(id, 9_000)).isEqualTo(1)

        val saved = dao.entityById(id)!!
        assertThat(saved.userNote).isEqualTo("Buy this locally")
        assertThat(saved.isKept).isTrue()
        assertThat(saved.reminderAt).isEqualTo(9_000)
        assertThat(dao.persistedReminders().map { it.id }).containsExactly(id)

        // A replaced worker cannot claim or clear the current timestamp.
        assertThat(dao.reminderMatches(id, 8_000)).isFalse()
        assertThat(dao.reminderMatches(id, 9_000)).isTrue()
        assertThat(dao.clearReminderIfMatches(id, 8_000)).isEqualTo(0)
        assertThat(dao.entityById(id)!!.reminderAt).isEqualTo(9_000)
        assertThat(dao.clearReminderIfMatches(id, 9_000)).isEqualTo(1)
        assertThat(dao.reminderMatches(id, 9_000)).isFalse()

        assertThat(dao.setUserNote(id, null)).isEqualTo(1)
        assertThat(dao.setKept(id, false)).isEqualTo(1)
        val cleared = dao.entityById(id)!!
        assertThat(cleared.userNote).isNull()
        assertThat(cleared.isKept).isFalse()
        assertThat(cleared.reminderAt).isNull()
    }

    @Test
    fun `every delete and restore transition cancels reminder metadata`() = runTest {
        val ordinary = insert(dateAdded = 100)
        dao.setReminderAt(ordinary, 9_000)
        assertThat(dao.softDelete(listOf(ordinary), deletedAt = 200)).isEqualTo(1)
        assertThat(dao.entityById(ordinary)!!.reminderAt).isNull()
        // Simulate a row hidden by an older build that did not clear this field.
        setReminderWithRawSql(ordinary, 9_000)
        assertThat(dao.restore(listOf(ordinary))).isEqualTo(1)
        assertThat(dao.entityById(ordinary)!!.reminderAt).isNull()

        val staged = insert(dateAdded = 101)
        dao.setReminderAt(staged, 9_001)
        assertThat(dao.stagePermanentConfirmation(listOf(staged))).isEqualTo(1)
        assertThat(dao.entityById(staged)!!.reminderAt).isNull()
        setReminderWithRawSql(staged, 9_001)
        assertThat(dao.restoreConfirmationStaged(listOf(staged))).isEqualTo(1)
        assertThat(dao.entityById(staged)!!.reminderAt).isNull()

        val pending = insert(dateAdded = 102)
        dao.setReminderAt(pending, 9_002)
        assertThat(dao.markPermanentDeletionPending(listOf(pending))).isEqualTo(1)
        assertThat(dao.entityById(pending)!!.reminderAt).isNull()
        setReminderWithRawSql(pending, 9_002)
        assertThat(dao.restorePermanentDeletionPending(listOf(pending))).isEqualTo(1)
        assertThat(dao.entityById(pending)!!.reminderAt).isNull()

        assertThat(dao.persistedReminders()).isEmpty()
    }

    @Test
    fun `picker refresh preserves live reminder but never resurrects a deleted one`() = runTest {
        val id = insert(dateAdded = 100, source = ScreenshotSource.PICKER)
        val mediaStoreId = dao.entityById(id)!!.mediaStoreId
        dao.setReminderAt(id, 9_000)

        refreshPicker(mediaStoreId)
        assertThat(dao.entityById(id)!!.reminderAt).isEqualTo(9_000)

        dao.softDelete(listOf(id), deletedAt = 200)
        setReminderWithRawSql(id, 9_000)
        refreshPicker(mediaStoreId)
        val reactivated = dao.entityById(id)!!
        assertThat(reactivated.isDeleted).isFalse()
        assertThat(reactivated.reminderAt).isNull()
    }

    @Test
    fun `age review uses capture age Keep and only opens tracked by this update`() = runTest {
        val cutoff = 10_000L
        val neverOpenedSinceTracking = insert(dateAdded = cutoff - 1)
        val openedLongAgo = insert(
            dateAdded = cutoff - 2,
            lastOpenedAt = cutoff - 1,
            openCount = 1,
        )
        insert(
            dateAdded = cutoff - 3,
            lastOpenedAt = cutoff,
            openCount = 1,
        )
        insert(
            dateAdded = cutoff - 4,
            lastOpenedAt = cutoff + 1,
            openCount = 1,
        )
        val kept = insert(dateAdded = cutoff - 5, isKept = true)
        insert(dateAdded = cutoff)
        insert(dateAdded = cutoff + 1)
        insert(dateAdded = cutoff - 6, isDeleted = true)

        val candidates = dao.olderNotRecentlyOpened(
            olderThan = cutoff,
            notOpenedSince = cutoff,
        )

        assertThat(candidates.map { it.id })
            .containsExactly(openedLongAgo, neverOpenedSinceTracking)
            .inOrder()
        assertThat(candidates.map { it.id }).doesNotContain(kept)
    }

    @Test
    fun `setting Keep removes an existing age candidate immediately`() = runTest {
        val id = insert(dateAdded = 100)

        assertThat(
            dao.olderNotRecentlyOpened(olderThan = 1_000, notOpenedSince = 1_000)
                .map { it.id },
        ).contains(id)

        dao.setKept(id, true)

        assertThat(
            dao.olderNotRecentlyOpened(olderThan = 1_000, notOpenedSince = 1_000)
                .map { it.id },
        ).doesNotContain(id)
    }

    private suspend fun refreshPicker(mediaStoreId: Long) {
        assertThat(
            dao.refreshPickerMetadata(
                mediaStoreId = mediaStoreId,
                uri = "file:///refreshed.png",
                displayName = "refreshed.png",
                dateAdded = 300,
                sizeBytes = 2_000,
                width = 720,
                height = 1_600,
                localThumbnailPath = "/private/refreshed.png",
            ),
        ).isEqualTo(1)
    }

    private fun setReminderWithRawSql(id: Long, reminderAt: Long) {
        database.openHelper.writableDatabase.execSQL(
            "UPDATE screenshots SET reminder_at = $reminderAt WHERE id = $id",
        )
    }

    private suspend fun insert(
        dateAdded: Long,
        lastOpenedAt: Long? = null,
        openCount: Long = 0,
        isKept: Boolean = false,
        isDeleted: Boolean = false,
        source: ScreenshotSource = ScreenshotSource.MEDIA_STORE,
    ): Long {
        val mediaStoreId = nextMediaStoreId++
        return dao.insertDiscovered(
            ScreenshotEntity(
                mediaStoreId = mediaStoreId,
                uri = "content://usage/$mediaStoreId",
                displayName = "$mediaStoreId.png",
                relativePath = "Pictures/Screenshots/",
                dateAdded = dateAdded,
                sizeBytes = 1_000,
                width = 1080,
                height = 2400,
                lastOpenedAt = lastOpenedAt,
                openCount = openCount,
                isKept = isKept,
                isDeleted = isDeleted,
                source = source,
            ),
        )
    }
}
