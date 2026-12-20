package com.shelfie.core.media

import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.database.ShelfieDatabase
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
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

@OptIn(ExperimentalCoroutinesApi::class)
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
            blockNextEnqueue = releaseReconcile
        }
        val scheduler = scheduler(work)

        val reconcile = async { scheduler.reconcilePersistedReminders(nowEpochSeconds = 1_000) }
        assertThat(work.firstEnqueueStarted.await().targetEpochSeconds).isEqualTo(oldTarget)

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
        assertThat(work.targetsFor(screenshotId).map { it.targetEpochSeconds })
            .containsExactly(newTarget)
    }

    @Test
    fun `new user removal wins when reconcile is paused with a stale snapshot`() = runTest {
        val screenshotId = insertScreenshot()
        val oldTarget = 2_000L
        dao.setReminderAt(screenshotId, oldTarget)

        val releaseReconcile = CompletableDeferred<Unit>()
        val work = ControlledReminderWorkOperations().apply {
            blockNextEnqueue = releaseReconcile
        }
        val scheduler = scheduler(work)

        val reconcile = async { scheduler.reconcilePersistedReminders(nowEpochSeconds = 1_000) }
        work.firstEnqueueStarted.await()
        val remove = async { scheduler.removeReminder(screenshotId) }
        runCurrent()
        assertThat(remove.isCompleted).isFalse()

        releaseReconcile.complete(Unit)

        assertThat(reconcile.await()).isEqualTo(1)
        assertThat(remove.await()).isTrue()
        assertThat(dao.entityById(screenshotId)!!.reminderAt).isNull()
        assertThat(work.targetsFor(screenshotId)).isEmpty()
    }

    @Test
    fun `failed enqueue after partial acceptance preserves prior reminder and work`() = runTest {
        val screenshotId = insertScreenshot()
        val oldTarget = 2_000L
        val newTarget = 3_000L
        dao.setReminderAt(screenshotId, oldTarget)
        val work = ControlledReminderWorkOperations().apply {
            seed(screenshotId, oldTarget)
            throwAfterNextEnqueue = IllegalStateException("WorkManager failed after insert")
        }

        var failure: Throwable? = null
        try {
            scheduler(work).setReminder(screenshotId, newTarget, nowEpochSeconds = 1_000)
        } catch (error: Throwable) {
            failure = error
        }

        assertThat(failure).isInstanceOf(IllegalStateException::class.java)
        assertThat(dao.entityById(screenshotId)!!.reminderAt).isEqualTo(oldTarget)
        assertThat(work.targetsFor(screenshotId).map { it.targetEpochSeconds })
            .containsExactly(oldTarget)
    }

    @Test
    fun `actual coroutine cancellation cannot remove prior reminder generation`() = runTest {
        val screenshotId = insertScreenshot()
        val oldTarget = 2_000L
        val newTarget = 3_000L
        dao.setReminderAt(screenshotId, oldTarget)
        val neverRelease = CompletableDeferred<Unit>()
        val work = ControlledReminderWorkOperations().apply {
            seed(screenshotId, oldTarget)
            blockNextEnqueue = neverRelease
        }
        val setting = async {
            scheduler(work).setReminder(screenshotId, newTarget, nowEpochSeconds = 1_000)
        }
        assertThat(work.firstEnqueueStarted.await().targetEpochSeconds).isEqualTo(newTarget)

        setting.cancel()
        var cancelled = false
        try {
            setting.await()
        } catch (_: CancellationException) {
            cancelled = true
        }

        assertThat(cancelled).isTrue()
        assertThat(dao.entityById(screenshotId)!!.reminderAt).isEqualTo(oldTarget)
        assertThat(work.targetsFor(screenshotId).map { it.targetEpochSeconds })
            .containsExactly(oldTarget)
    }

    private fun scheduler(work: ReminderWorkOperations): ReminderScheduler =
        ReminderScheduler(dao, work, ReminderStateCoordinator())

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
        val firstEnqueueStarted = CompletableDeferred<ReminderScheduleSpec>()
        private val generations = linkedMapOf<Pair<Long, Long>, ReminderScheduleSpec>()
        var blockNextEnqueue: CompletableDeferred<Unit>? = null
        var throwAfterNextEnqueue: Throwable? = null

        fun seed(screenshotId: Long, targetEpochSeconds: Long) {
            val spec = ReminderScheduleSpec(
                screenshotId = screenshotId,
                targetEpochSeconds = targetEpochSeconds,
                nowEpochSeconds = targetEpochSeconds - 1,
            )
            generations[screenshotId to targetEpochSeconds] = spec
        }

        fun targetsFor(screenshotId: Long): List<ReminderScheduleSpec> =
            generations.values.filter { it.screenshotId == screenshotId }

        override suspend fun enqueue(spec: ReminderScheduleSpec) {
            generations[spec.screenshotId to spec.targetEpochSeconds] = spec
            firstEnqueueStarted.complete(spec)
            blockNextEnqueue?.also {
                blockNextEnqueue = null
                it.await()
            }
            throwAfterNextEnqueue?.also {
                throwAfterNextEnqueue = null
                throw it
            }
        }

        override suspend fun cancelGeneration(screenshotId: Long, targetEpochSeconds: Long) {
            generations.remove(screenshotId to targetEpochSeconds)
        }

        override suspend fun cancelNotification(screenshotId: Long) = Unit

        override suspend fun cancelAll(screenshotId: Long) {
            generations.keys.removeAll { it.first == screenshotId }
        }
    }
}
