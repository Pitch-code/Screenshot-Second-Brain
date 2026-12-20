package com.shelfie.core.media.work

import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.database.ShelfieDatabase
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReminderWorkerDeliveryTest {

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
    fun `disabled notifications retry without clearing persisted reminder`() = runTest {
        val screenshotId = insertScreenshot()
        val target = 2_000L
        dao.setReminderAt(screenshotId, target)
        var notified = false

        val outcome = deliverCurrentReminder(
            verifyCurrent = { dao.reminderMatches(screenshotId, target) },
            notificationsAvailable = { false },
            notify = { notified = true },
            clearIfCurrent = { dao.clearReminderIfMatches(screenshotId, target) },
        )

        assertThat(outcome).isEqualTo(ReminderDeliveryOutcome.RETRY)
        assertThat(notified).isFalse()
        assertThat(dao.entityById(screenshotId)!!.reminderAt).isEqualTo(target)
    }

    @Test
    fun `notify failure retries and leaves persisted reminder`() = runTest {
        val screenshotId = insertScreenshot()
        val target = 2_000L
        dao.setReminderAt(screenshotId, target)

        val outcome = deliverCurrentReminder(
            verifyCurrent = { dao.reminderMatches(screenshotId, target) },
            notificationsAvailable = { true },
            notify = { throw SecurityException("permission changed before notify") },
            clearIfCurrent = { dao.clearReminderIfMatches(screenshotId, target) },
        )

        assertThat(outcome).isEqualTo(ReminderDeliveryOutcome.RETRY)
        assertThat(dao.entityById(screenshotId)!!.reminderAt).isEqualTo(target)
    }

    @Test
    fun `stale replaced worker stays silent and preserves newer timestamp`() = runTest {
        val screenshotId = insertScreenshot()
        val staleTarget = 2_000L
        val newerTarget = 3_000L
        dao.setReminderAt(screenshotId, newerTarget)
        var availabilityChecked = false
        var notified = false

        val outcome = deliverCurrentReminder(
            verifyCurrent = { dao.reminderMatches(screenshotId, staleTarget) },
            notificationsAvailable = {
                availabilityChecked = true
                true
            },
            notify = { notified = true },
            clearIfCurrent = { dao.clearReminderIfMatches(screenshotId, staleTarget) },
        )

        assertThat(outcome).isEqualTo(ReminderDeliveryOutcome.SUCCESS)
        assertThat(availabilityChecked).isFalse()
        assertThat(notified).isFalse()
        assertThat(dao.entityById(screenshotId)!!.reminderAt).isEqualTo(newerTarget)
    }

    @Test
    fun `success notifies while timestamp is durable then compare and clears`() = runTest {
        val screenshotId = insertScreenshot()
        val target = 2_000L
        dao.setReminderAt(screenshotId, target)
        val events = mutableListOf<String>()

        val outcome = deliverCurrentReminder(
            verifyCurrent = {
                events += "verify"
                dao.reminderMatches(screenshotId, target)
            },
            notificationsAvailable = {
                events += "availability"
                true
            },
            notify = {
                events += "notify"
                assertThat(dao.entityById(screenshotId)!!.reminderAt).isEqualTo(target)
            },
            clearIfCurrent = {
                events += "clear"
                dao.clearReminderIfMatches(screenshotId, target)
            },
        )

        assertThat(outcome).isEqualTo(ReminderDeliveryOutcome.SUCCESS)
        assertThat(events).containsExactly("verify", "availability", "notify", "clear").inOrder()
        assertThat(dao.entityById(screenshotId)!!.reminderAt).isNull()
    }

    @Test
    fun `process loss after notify retries with same visible id then clears`() = runTest {
        val screenshotId = insertScreenshot()
        val target = 2_000L
        dao.setReminderAt(screenshotId, target)
        val postedIds = mutableListOf<Int>()

        val interrupted = deliverCurrentReminder(
            verifyCurrent = { dao.reminderMatches(screenshotId, target) },
            notificationsAvailable = { true },
            notify = { postedIds += reminderNotificationId(screenshotId) },
            clearIfCurrent = { error("process stopped after NotificationManager notify") },
        )
        assertThat(interrupted).isEqualTo(ReminderDeliveryOutcome.RETRY)
        assertThat(dao.entityById(screenshotId)!!.reminderAt).isEqualTo(target)

        val retried = deliverCurrentReminder(
            verifyCurrent = { dao.reminderMatches(screenshotId, target) },
            notificationsAvailable = { true },
            notify = { postedIds += reminderNotificationId(screenshotId) },
            clearIfCurrent = { dao.clearReminderIfMatches(screenshotId, target) },
        )

        assertThat(retried).isEqualTo(ReminderDeliveryOutcome.SUCCESS)
        assertThat(postedIds).containsExactly(
            reminderNotificationId(screenshotId),
            reminderNotificationId(screenshotId),
        ).inOrder()
        assertThat(dao.entityById(screenshotId)!!.reminderAt).isNull()
    }

    private suspend fun insertScreenshot(): Long {
        val mediaStoreId = nextMediaStoreId++
        return dao.insertDiscovered(
            ScreenshotEntity(
                mediaStoreId = mediaStoreId,
                uri = "content://worker/$mediaStoreId",
                displayName = "$mediaStoreId.png",
                relativePath = "Pictures/Screenshots/",
                dateAdded = 100,
                sizeBytes = 1_000,
                width = 1080,
                height = 2400,
            ),
        )
    }
}
