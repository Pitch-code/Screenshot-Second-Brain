package com.shelfie.core.database

import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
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

    private suspend fun insert(
        dateAdded: Long,
        lastOpenedAt: Long? = null,
        openCount: Long = 0,
        isKept: Boolean = false,
        isDeleted: Boolean = false,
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
            ),
        )
    }
}
