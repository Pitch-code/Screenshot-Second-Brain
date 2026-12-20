package com.shelfie.core.media

import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.database.ShelfieDatabase
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReminderSchedulerConcurrencyTest {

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
    fun `new user reminder wins when reconcile is paused with a stale snapshot`() = runTest {
        val screenshotId = insertScreenshot()
        val oldTarget = 2_000L
        val newTarget = 3_000L
        dao.setReminderAt(screenshotId, oldTarget)

        val releaseReconcile = CompletableDeferred<Unit>()
        val work = ControlledReminderWorkOperations().apply {
            blockNextReplace = releaseReconcile
        }
        val scheduler = ReminderScheduler(dao, work)

        val reconcile = async { scheduler.reconcilePersistedReminders(nowEpochSeconds = 1_000) }
        assertThat(work.firstReplaceStarted.await().targetEpochSeconds).isEqualTo(oldTarget)

        val userSet = async {
            scheduler.setReminder(
                screenshotId = screenshotId,
                targetEpochSeconds = newTarget,
                nowEpochSeconds = 1_000,
            )
        }
        runCurrent()
        assertThat(userSet.isCompleted).isFalse()

        releaseReconcile.complete(Unit)

        assertThat(reconcile.await()).isEqualTo(1)
        assertThat(userSet.await()).isTrue()
        assertThat(dao.entityById(screenshotId)!!.reminderAt).isEqualTo(newTarget)
        assertThat(work.targets.getValue(screenshotId).targetEpochSeconds).isEqualTo(newTarget)
    }

    @Test
    fun `new user removal wins when reconcile is paused with a stale snapshot`() = runTest {
        val screenshotId = insertScreenshot()
        dao.setReminderAt(screenshotId, 2_000L)

        val releaseReconcile = CompletableDeferred<Unit>()
        val work = ControlledReminderWorkOperations().apply {
            blockNextReplace = releaseReconcile
        }
        val scheduler = ReminderScheduler(dao, work)

        val reconcile = async { scheduler.reconcilePersistedReminders(nowEpochSeconds = 1_000) }
        work.firstReplaceStarted.await()
        val remove = async { scheduler.removeReminder(screenshotId) }
        runCurrent()
        assertThat(remove.isCompleted).isFalse()

        releaseReconcile.complete(Unit)

        assertThat(reconcile.await()).isEqualTo(1)
        assertThat(remove.await()).isTrue()
        assertThat(dao.entityById(screenshotId)!!.reminderAt).isNull()
        assertThat(work.targets).doesNotContainKey(screenshotId)
    }

    private suspend fun insertScreenshot(): Long = dao.insertDiscovered(
        ScreenshotEntity(
            mediaStoreId = 1,
            uri = "content://scheduler/1",
            displayName = "1.png",
            relativePath = "Pictures/Screenshots/",
            dateAdded = 100,
            sizeBytes = 1_000,
            width = 1080,
            height = 2400,
        ),
    )

    private class ControlledReminderWorkOperations : ReminderWorkOperations {
        val firstReplaceStarted = CompletableDeferred<ReminderScheduleSpec>()
        val targets = mutableMapOf<Long, ReminderScheduleSpec>()
        var blockNextReplace: CompletableDeferred<Unit>? = null

        override suspend fun replace(spec: ReminderScheduleSpec) {
            firstReplaceStarted.complete(spec)
            blockNextReplace?.also {
                blockNextReplace = null
                it.await()
            }
            targets[spec.screenshotId] = spec
        }

        override suspend fun cancel(screenshotId: Long) {
            targets.remove(screenshotId)
        }
    }
}
