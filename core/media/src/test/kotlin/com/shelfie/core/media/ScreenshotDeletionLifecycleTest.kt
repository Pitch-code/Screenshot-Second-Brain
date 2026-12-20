package com.shelfie.core.media

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.net.Uri
import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.database.ShelfieDatabase
import com.shelfie.core.database.dao.CONFIRMATION_STAGED_AT
import com.shelfie.core.database.dao.PERMANENT_DELETION_PENDING_AT
import com.shelfie.core.database.dao.SQL_ID_CHUNK
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.database.entity.ScreenshotTextEntity
import com.shelfie.core.model.ScreenshotSource
import com.shelfie.core.ocr.BitmapDecoder
import com.shelfie.core.ocr.ThumbnailStore
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Room and real temp-file coverage for cross-store deletion ownership. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ScreenshotDeletionLifecycleTest {

    private lateinit var context: Context
    private lateinit var database: ShelfieDatabase
    private lateinit var dao: ScreenshotDao
    private lateinit var requestFactory: RecordingRequestFactory
    private lateinit var thumbnailStore: ThumbnailStore
    private lateinit var originalStore: PickerOriginalStore
    private lateinit var pickerFiles: ConfigurablePickerFileDeletion
    private lateinit var deleter: ScreenshotDeleter
    private lateinit var reminderWork: RecordingReminderWorkOperations
    private lateinit var reminderScheduler: ReminderScheduler
    private lateinit var reminderStateCoordinator: ReminderStateCoordinator
    private lateinit var thumbnailDirectory: File
    private lateinit var originalDirectory: File
    private var nextMediaStoreId = 1L
    private var nextPickerId = -1L

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, ShelfieDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = database.screenshotDao()
        requestFactory = RecordingRequestFactory(context)
        thumbnailStore = ThumbnailStore(context, BitmapDecoder(context.contentResolver))
        originalStore = PickerOriginalStore(context, context.contentResolver)
        pickerFiles = ConfigurablePickerFileDeletion(
            ThumbnailPickerFileDeletionBoundary(thumbnailStore, originalStore),
        )
        reminderWork = RecordingReminderWorkOperations()
        reminderStateCoordinator = ReminderStateCoordinator()
        reminderScheduler = ReminderScheduler(dao, reminderWork, reminderStateCoordinator)
        deleter = ScreenshotDeleter(
            dao,
            requestFactory,
            pickerFiles,
            MediaMutationCoordinator(),
            reminderScheduler,
            reminderStateCoordinator,
        )
        thumbnailDirectory = File(context.filesDir, "picked_thumbnails")
        thumbnailDirectory.deleteRecursively()
        thumbnailDirectory.mkdirs()
        originalDirectory = File(context.filesDir, PickerOriginalStore.DIRECTORY)
        originalDirectory.deleteRecursively()
        originalDirectory.mkdirs()
    }

    @After
    fun tearDown() {
        database.close()
        thumbnailDirectory.deleteRecursively()
        originalDirectory.deleteRecursively()
    }

    @Test
    fun `delete cancels reminder and undo cannot restore unscheduled metadata`() = runTest {
        val row = insertMedia("reminder lifecycle")
        val target = 2_000L
        assertThat(
            reminderScheduler.setReminder(
                screenshotId = row.id,
                targetEpochSeconds = target,
                nowEpochSeconds = 1_000L,
            ),
        ).isTrue()
        assertThat(reminderWork.targetsFor(row.id)).containsExactly(target)
        reminderWork.cancelledNotificationIds.clear()

        deleter.moveToRecentlyDeleted(listOf(row.id))

        val hidden = dao.entityById(row.id)!!
        assertThat(hidden.isDeleted).isTrue()
        assertThat(hidden.reminderAt).isNull()
        assertThat(reminderWork.targetsFor(row.id)).isEmpty()
        assertThat(reminderWork.cancelledNotificationIds).contains(row.id)

        var notified = false
        com.shelfie.core.media.work.deliverCurrentReminder(
            verifyCurrent = { dao.reminderMatches(row.id, target) },
            notificationsAvailable = { true },
            notify = { notified = true },
            clearIfCurrent = { dao.clearReminderIfMatches(row.id, target) },
        )
        assertThat(notified).isFalse()

        assertThat(deleter.restore(listOf(row.id))).isEqualTo(1)
        val restored = dao.entityById(row.id)!!
        assertThat(restored.isDeleted).isFalse()
        assertThat(restored.reminderAt).isNull()
        assertThat(dao.persistedReminders()).isEmpty()
    }

    @Test
    fun `notification cancellation failure cannot commit screenshot deletion`() = runTest {
        val row = insertMedia("cancel before delete")
        val target = 2_000L
        reminderScheduler.setReminder(row.id, target, nowEpochSeconds = 1_000L)
        reminderWork.notificationCancellationFailure = IllegalStateException("cancel failed")

        var failure: Throwable? = null
        try {
            deleter.moveToRecentlyDeleted(listOf(row.id))
        } catch (error: Throwable) {
            failure = error
        }

        assertThat(failure).isInstanceOf(IllegalStateException::class.java)
        val retained = dao.entityById(row.id)!!
        assertThat(retained.isDeleted).isFalse()
        assertThat(retained.reminderAt).isEqualTo(target)
        assertThat(reminderWork.targetsFor(row.id)).containsExactly(target)
    }

    @Test
    fun `automatic removal retracts a reminder notification delivered first`() = runTest {
        val row = insertMedia("removed outside Shelfie")
        val target = 2_000L
        reminderScheduler.setReminder(row.id, target, nowEpochSeconds = 1_000L)
        reminderWork.cancelledNotificationIds.clear()

        var notificationPosted = false
        com.shelfie.core.media.work.deliverCurrentReminder(
            verifyCurrent = { dao.reminderMatches(row.id, target) },
            notificationsAvailable = { true },
            notify = { notificationPosted = true },
            clearIfCurrent = { dao.clearReminderIfMatches(row.id, target) },
        )
        assertThat(notificationPosted).isTrue()
        assertThat(dao.entityById(row.id)!!.reminderAt).isNull()

        assertThat(deleter.removeMissingMediaRows(listOf(row.mediaStoreId))).isEqualTo(1)

        assertThat(dao.entityById(row.id)).isNull()
        assertThat(reminderWork.targetsFor(row.id)).isEmpty()
        assertThat(reminderWork.cancelledNotificationIds).contains(row.id)
    }

    @Test
    fun `permanent deletion removes referenced original and orphan generations`() = runTest {
        val key = nextPickerId--
        val source = File(context.cacheDir, "exact-$key.png").apply { writeText("exact") }
        val referencedPath = checkNotNull(
            originalStore.save(key.toString(), Uri.fromFile(source), "Screenshot.png"),
        )
        val orphan = File(originalDirectory, "$key--orphan--old.png").apply {
            writeText("orphan")
        }
        val id = dao.insertDiscovered(
            ScreenshotEntity(
                mediaStoreId = key,
                uri = referencedPath,
                displayName = "Screenshot.png",
                relativePath = "",
                dateAdded = 1,
                sizeBytes = File(referencedPath).length(),
                width = 10,
                height = 10,
                source = ScreenshotSource.PICKER,
                localThumbnailPath = referencedPath,
            ),
        )
        dao.putText(ScreenshotTextEntity(id, "private OCR"))

        val outcome = deleter.finalizeDeletion(listOf(id))

        assertThat(outcome).isEqualTo(PermanentDeletionOutcome(removedCount = 1))
        assertThat(File(referencedPath).exists()).isFalse()
        assertThat(orphan.exists()).isFalse()
        assertThat(dao.entityById(id)).isNull()
    }

    @Test
    fun `permanent deletion removes picker file before row and FTS`() = runTest {
        val picker = insertPicker("private picker text")
        val unaffected = insertPicker("keep me")
        val pickerFile = fileFor(picker.mediaStoreId).apply { writeText("private bytes") }
        val unaffectedFile = fileFor(unaffected.mediaStoreId).apply { writeText("keep bytes") }

        val outcome = deleter.finalizeDeletion(listOf(picker.id))

        assertThat(outcome).isEqualTo(PermanentDeletionOutcome(removedCount = 1))
        assertThat(pickerFile.exists()).isFalse()
        assertThat(dao.entityById(picker.id)).isNull()
        assertThat(dao.textFor(picker.id)).isNull()
        assertThat(unaffectedFile.exists()).isTrue()
        assertThat(dao.entityById(unaffected.id)).isNotNull()
        assertThat(dao.textFor(unaffected.id)).isEqualTo("keep me")
    }

    @Test
    fun `expiry removes old picker file and FTS but preserves unaffected rows`() = runTest {
        val expiredPicker = insertPicker("expired picker", isDeleted = true, deletedAt = 99)
        val expiredMedia = insertMedia("expired media", isDeleted = true, deletedAt = 99)
        val boundaryPicker = insertPicker("boundary", isDeleted = true, deletedAt = 100)
        val activePicker = insertPicker("active", isDeleted = false, deletedAt = 1)
        val expiredFile = fileFor(expiredPicker.mediaStoreId).apply { writeText("expired") }
        val boundaryFile = fileFor(boundaryPicker.mediaStoreId).apply { writeText("boundary") }
        val activeFile = fileFor(activePicker.mediaStoreId).apply { writeText("active") }

        val outcome = deleter.purgeExpired(threshold = 100)

        assertThat(outcome).isEqualTo(PermanentDeletionOutcome(removedCount = 2))
        assertThat(expiredFile.exists()).isFalse()
        listOf(expiredPicker.id, expiredMedia.id).forEach { id ->
            assertThat(dao.entityById(id)).isNull()
            assertThat(dao.textFor(id)).isNull()
        }
        assertThat(boundaryFile.exists()).isTrue()
        assertThat(activeFile.exists()).isTrue()
        assertThat(dao.textFor(boundaryPicker.id)).isEqualTo("boundary")
        assertThat(dao.textFor(activePicker.id)).isEqualTo("active")
    }

    @Test
    fun `picker-only cleanup permanently deletes immediately without confirmation`() = runTest {
        val picker = insertPicker("picker OCR")
        val pickerFile = fileFor(picker.mediaStoreId).apply { writeText("picker bytes") }

        val result = deleter.beginCleanup(listOf(picker.id))

        assertThat(result).isEqualTo(
            CleanupDeletionStart.Completed(
                PermanentDeletionOutcome(removedCount = 1),
            ),
        )
        assertThat(requestFactory.permanentDeleteUris).isEmpty()
        assertThat(pickerFile.exists()).isFalse()
        assertThat(dao.entityById(picker.id)).isNull()
        assertThat(dao.textFor(picker.id)).isNull()
    }

    @Test
    @Config(sdk = [29])
    fun `legacy mixed cleanup deletes picker but only hides MediaStore row`() = runTest {
        val picker = insertPicker("picker OCR")
        val media = insertMedia("media OCR")
        val pickerFile = fileFor(picker.mediaStoreId).apply { writeText("picker bytes") }

        val result = deleter.beginCleanup(listOf(picker.id, media.id))

        assertThat(result).isEqualTo(
            CleanupDeletionStart.Completed(
                PermanentDeletionOutcome(
                    removedCount = 2,
                    indexOnlyRemovedCount = 1,
                ),
            ),
        )
        assertThat(requestFactory.permanentDeleteUris).isEmpty()
        assertThat(pickerFile.exists()).isFalse()
        assertThat(dao.entityById(picker.id)).isNull()
        assertThat(dao.textFor(picker.id)).isNull()
        val tombstone = checkNotNull(dao.entityById(media.id))
        assertThat(tombstone.isDeleted).isTrue()
        assertThat(tombstone.deletedAt)
            .isEqualTo(com.shelfie.core.database.dao.LEGACY_MEDIA_TOMBSTONE_DELETED_AT)
        assertThat(dao.textFor(media.id)).isNull()

        // A full discovery insert conflicts with the durable MediaStore identity,
        // and ordinary expiry cannot purge the exclusion row.
        assertThat(dao.insertDiscovered(media.copy(id = 0))).isEqualTo(-1L)
        val expiry = deleter.purgeExpired(threshold = Long.MAX_VALUE)
        assertThat(expiry.removedCount).isEqualTo(0)
        assertThat(dao.entityById(media.id)?.isDeleted).isTrue()
    }

    @Test
    fun `cancelled system confirmation restores every row without deleting text or files`() =
        runTest {
            val picker = insertPicker("picker OCR")
            val media = insertMedia("media OCR")
            val pickerFile = fileFor(picker.mediaStoreId).apply { writeText("picker bytes") }

            val start = deleter.beginCleanup(listOf(picker.id, media.id))
            assertThat(start).isInstanceOf(CleanupDeletionStart.ConfirmationRequired::class.java)
            start as CleanupDeletionStart.ConfirmationRequired

            assertThat(requestFactory.permanentDeleteUris)
                .containsExactly(Uri.parse(media.uri))
            assertThat(dao.entityById(picker.id)?.isDeleted).isTrue()
            assertThat(dao.entityById(media.id)?.isDeleted).isTrue()
            assertThat(pickerFile.exists()).isTrue()
            assertThat(dao.textFor(picker.id)).isEqualTo("picker OCR")
            assertThat(dao.textFor(media.id)).isEqualTo("media OCR")

            // This is the exact operation CleanupViewModel performs for a cancelled
            // StartIntentSenderForResult result.
            deleter.restoreCancelledConfirmation(start.rowIds)

            assertThat(dao.entityById(picker.id)?.isDeleted).isFalse()
            assertThat(dao.entityById(media.id)?.isDeleted).isFalse()
            assertThat(pickerFile.exists()).isTrue()
            assertThat(dao.textFor(picker.id)).isEqualTo("picker OCR")
            assertThat(dao.textFor(media.id)).isEqualTo("media OCR")
        }

    @Test
    fun `cancellation after staging restores more than one chunk atomically`() = runTest {
        val count = SQL_ID_CHUNK + 19
        val rows = List(count) {
            val mediaStoreId = nextMediaStoreId++
            ScreenshotEntity(
                mediaStoreId = mediaStoreId,
                uri = "content://media/external/images/media/$mediaStoreId",
                displayName = "Screenshot_$mediaStoreId.jpg",
                relativePath = "Pictures/Screenshots/",
                dateAdded = mediaStoreId,
                sizeBytes = 100,
                width = 10,
                height = 10,
            )
        }
        val ids = dao.insertDiscoveredAll(rows)
        requestFactory.cancelPermanentRequests = true

        var cancelled = false
        try {
            deleter.stagePermanentDeletion(ids)
        } catch (_: CancellationException) {
            cancelled = true
        }

        assertThat(cancelled).isTrue()
        assertThat(dao.entityById(ids.first())?.isDeleted).isFalse()
        assertThat(dao.entityById(ids[SQL_ID_CHUNK])?.isDeleted).isFalse()
        assertThat(dao.entityById(ids.last())?.isDeleted).isFalse()
        assertThat(dao.confirmationStagedRows()).isEmpty()
    }

    @Test
    fun `process-loss retry never directly restores unknown staged media`() = runTest {
        val media = insertMedia("unknown system outcome")
        dao.stagePermanentConfirmation(listOf(media.id))

        val preparation = deleter.stagePermanentDeletion(listOf(media.id))

        assertThat(preparation).isEqualTo(
            PermanentDeletionPreparation.Unavailable(
                rowIds = listOf(media.id),
                reconciliationPending = true,
            ),
        )
        assertThat(dao.entityById(media.id)?.isDeleted).isTrue()
        assertThat(dao.entityById(media.id)?.deletedAt).isEqualTo(CONFIRMATION_STAGED_AT)
        assertThat(requestFactory.permanentDeleteUris).isEmpty()
    }

    @Test
    fun `finalization row read failure returns a hidden structured outcome`() = runTest {
        val media = insertMedia("read failure")
        dao.stagePermanentConfirmation(listOf(media.id))
        database.openHelper.writableDatabase.execSQL("DROP TABLE screenshots")

        val outcome = deleter.finalizeDeletion(listOf(media.id))

        assertThat(outcome.failedCount).isEqualTo(1)
        assertThat(outcome.hiddenForRetryCount).isEqualTo(1)
        assertThat(outcome.infrastructureFailure).isNotNull()
    }

    @Test
    fun `picker file failure restores only the still-usable row`() = runTest {
        val failedPicker = insertPicker("keep OCR")
        val deletedPicker = insertPicker("delete OCR")
        val failedFile = fileFor(failedPicker.mediaStoreId).apply { writeText("keep bytes") }
        val deletedFile = fileFor(deletedPicker.mediaStoreId).apply { writeText("delete bytes") }
        pickerFiles.retainedIds += failedPicker.mediaStoreId

        val result = deleter.beginCleanup(
            listOf(failedPicker.id, deletedPicker.id),
        )

        assertThat(result).isEqualTo(
            CleanupDeletionStart.Completed(
                PermanentDeletionOutcome(
                    removedCount = 1,
                    failedCount = 1,
                    restoredRowIds = setOf(failedPicker.id),
                ),
            ),
        )
        assertThat(failedFile.exists()).isTrue()
        assertThat(dao.entityById(failedPicker.id)?.isDeleted).isFalse()
        assertThat(dao.textFor(failedPicker.id)).isEqualTo("keep OCR")
        assertThat(deletedFile.exists()).isFalse()
        assertThat(dao.entityById(deletedPicker.id)).isNull()
        assertThat(dao.textFor(deletedPicker.id)).isNull()
    }

    @Test
    fun `database failure after picker file deletion keeps row hidden until retry`() = runTest {
        val picker = insertPicker("retry OCR")
        val pickerFile = fileFor(picker.mediaStoreId).apply { writeText("private bytes") }
        database.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER fail_picker_row_delete
            BEFORE DELETE ON screenshots
            WHEN OLD.id = ${picker.id}
            BEGIN
                SELECT RAISE(ABORT, 'forced row cleanup failure');
            END
            """.trimIndent(),
        )

        val failed = deleter.finalizeDeletion(listOf(picker.id))

        assertThat(failed.removedCount).isEqualTo(0)
        assertThat(failed.failedCount).isEqualTo(1)
        assertThat(failed.hiddenForRetryCount).isEqualTo(1)
        assertThat(pickerFile.exists()).isFalse()
        assertThat(dao.entityById(picker.id)?.isDeleted).isTrue()
        assertThat(dao.entityById(picker.id)?.deletedAt)
            .isEqualTo(com.shelfie.core.database.dao.PERMANENT_DELETION_PENDING_AT)
        assertThat(dao.textFor(picker.id)).isEqualTo("retry OCR")

        // Generic undo cannot expose a row once its file deletion succeeded.
        deleter.restore(listOf(picker.id))
        assertThat(dao.entityById(picker.id)?.isDeleted).isTrue()

        database.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_picker_row_delete")
        val retried = deleter.finalizeDeletion(listOf(picker.id))
        assertThat(retried).isEqualTo(PermanentDeletionOutcome(removedCount = 1))
        assertThat(dao.entityById(picker.id)).isNull()
        assertThat(dao.textFor(picker.id)).isNull()
    }

    @Test
    fun `expiry isolates failed picker and still purges every safe row`() = runTest {
        val failedPicker = insertPicker("failed", isDeleted = true, deletedAt = 1)
        val safePicker = insertPicker("safe", isDeleted = true, deletedAt = 1)
        val safeMedia = insertMedia("media", isDeleted = true, deletedAt = 1)
        val failedFile = fileFor(failedPicker.mediaStoreId).apply { writeText("failed") }
        val safeFile = fileFor(safePicker.mediaStoreId).apply { writeText("safe") }
        pickerFiles.retainedIds += failedPicker.mediaStoreId

        val outcome = deleter.purgeExpired(threshold = 100)

        assertThat(outcome.removedCount).isEqualTo(2)
        assertThat(outcome.failedCount).isEqualTo(1)
        assertThat(outcome.hiddenForRetryCount).isEqualTo(1)
        assertThat(failedFile.exists()).isTrue()
        assertThat(dao.entityById(failedPicker.id)?.isDeleted).isTrue()
        assertThat(dao.entityById(failedPicker.id)?.deletedAt)
            .isEqualTo(com.shelfie.core.database.dao.PERMANENT_DELETION_PENDING_AT)
        assertThat(dao.textFor(failedPicker.id)).isEqualTo("failed")
        assertThat(safeFile.exists()).isFalse()
        assertThat(dao.entityById(safePicker.id)).isNull()
        assertThat(dao.textFor(safePicker.id)).isNull()
        assertThat(dao.entityById(safeMedia.id)).isNull()
        assertThat(dao.textFor(safeMedia.id)).isNull()
    }

    @Test
    fun `failed staged restoration is retried by maintenance and never expires`() = runTest {
        val picker = insertPicker("staged OCR")
        val pickerFile = fileFor(picker.mediaStoreId).apply { writeText("staged bytes") }
        dao.stagePermanentConfirmation(listOf(picker.id))
        database.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER fail_staged_restore
            BEFORE UPDATE OF is_deleted ON screenshots
            WHEN OLD.id = ${picker.id} AND NEW.is_deleted = 0
            BEGIN
                SELECT RAISE(ABORT, 'forced staged restore failure');
            END
            """.trimIndent(),
        )

        val failed = deleter.purgeExpired(threshold = Long.MAX_VALUE)

        assertThat(failed.failedCount).isEqualTo(1)
        assertThat(failed.hiddenForRetryCount).isEqualTo(1)
        assertThat(dao.entityById(picker.id)?.deletedAt).isEqualTo(CONFIRMATION_STAGED_AT)
        assertThat(pickerFile.exists()).isTrue()
        assertThat(dao.textFor(picker.id)).isEqualTo("staged OCR")

        database.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_staged_restore")
        val restored = deleter.purgeExpired(threshold = Long.MAX_VALUE)

        assertThat(restored.restoredRowIds).containsExactly(picker.id)
        assertThat(restored.removedCount).isEqualTo(0)
        assertThat(dao.entityById(picker.id)?.isDeleted).isFalse()
        assertThat(pickerFile.exists()).isTrue()
        assertThat(dao.textFor(picker.id)).isEqualTo("staged OCR")
    }

    @Test
    fun `one pending transition failure does not block safe expiry rows`() = runTest {
        val blocked = insertPicker("blocked", isDeleted = true, deletedAt = 1)
        val safePicker = insertPicker("safe picker", isDeleted = true, deletedAt = 1)
        val safeMedia = insertMedia("safe media", isDeleted = true, deletedAt = 1)
        val blockedFile = fileFor(blocked.mediaStoreId).apply { writeText("blocked") }
        val safeFile = fileFor(safePicker.mediaStoreId).apply { writeText("safe") }
        database.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER fail_one_pending_transition
            BEFORE UPDATE OF deleted_at ON screenshots
            WHEN OLD.id = ${blocked.id}
             AND NEW.deleted_at = $PERMANENT_DELETION_PENDING_AT
            BEGIN
                SELECT RAISE(ABORT, 'forced pending transition failure');
            END
            """.trimIndent(),
        )

        val outcome = deleter.purgeExpired(threshold = 100)

        assertThat(outcome.removedCount).isEqualTo(2)
        assertThat(outcome.failedCount).isEqualTo(1)
        assertThat(outcome.hiddenForRetryCount).isEqualTo(1)
        assertThat(blockedFile.exists()).isTrue()
        assertThat(dao.entityById(blocked.id)?.deletedAt).isEqualTo(1)
        assertThat(dao.textFor(blocked.id)).isEqualTo("blocked")
        assertThat(safeFile.exists()).isFalse()
        assertThat(dao.entityById(safePicker.id)).isNull()
        assertThat(dao.entityById(safeMedia.id)).isNull()
    }

    @Test
    @Config(sdk = [29])
    fun `legacy destructive finalization creates the same durable tombstone`() = runTest {
        val media = insertMedia("legacy folder OCR")

        val staged = deleter.stagePermanentDeletion(listOf(media.id))
        assertThat(staged).isInstanceOf(
            PermanentDeletionPreparation.NoConfirmationRequired::class.java,
        )
        val outcome = deleter.finalizeDeletion(listOf(media.id))

        assertThat(outcome).isEqualTo(
            PermanentDeletionOutcome(removedCount = 1, indexOnlyRemovedCount = 1),
        )
        assertThat(dao.entityById(media.id)?.deletedAt)
            .isEqualTo(com.shelfie.core.database.dao.LEGACY_MEDIA_TOMBSTONE_DELETED_AT)
        assertThat(dao.textFor(media.id)).isNull()
        assertThat(dao.insertDiscovered(media.copy(id = 0))).isEqualTo(-1L)
    }

    private suspend fun insertPicker(
        text: String,
        isDeleted: Boolean = false,
        deletedAt: Long? = null,
    ): ScreenshotEntity {
        val key = nextPickerId--
        return insert(
            source = ScreenshotSource.PICKER,
            mediaStoreId = key,
            uri = fileFor(key).absolutePath,
            text = text,
            isDeleted = isDeleted,
            deletedAt = deletedAt,
        )
    }

    private suspend fun insertMedia(
        text: String,
        isDeleted: Boolean = false,
        deletedAt: Long? = null,
    ): ScreenshotEntity {
        val mediaStoreId = nextMediaStoreId++
        return insert(
            source = ScreenshotSource.MEDIA_STORE,
            mediaStoreId = mediaStoreId,
            uri = "content://media/external/images/media/$mediaStoreId",
            text = text,
            isDeleted = isDeleted,
            deletedAt = deletedAt,
        )
    }

    private suspend fun insert(
        source: ScreenshotSource,
        mediaStoreId: Long,
        uri: String,
        text: String,
        isDeleted: Boolean,
        deletedAt: Long?,
    ): ScreenshotEntity {
        val row = ScreenshotEntity(
            mediaStoreId = mediaStoreId,
            uri = uri,
            displayName = "Screenshot_$mediaStoreId.jpg",
            relativePath = "",
            dateAdded = 1_700_000_000L + mediaStoreId,
            sizeBytes = 1_000,
            width = 1080,
            height = 2400,
            isDeleted = isDeleted,
            deletedAt = deletedAt,
            source = source,
            localThumbnailPath = uri.takeIf { source == ScreenshotSource.PICKER },
        )
        val id = dao.insertDiscovered(row)
        dao.putText(ScreenshotTextEntity(id, text))
        return row.copy(id = id)
    }

    private fun fileFor(mediaStoreId: Long): File =
        File(thumbnailDirectory, "$mediaStoreId.jpg")

    private class ConfigurablePickerFileDeletion(
        private val delegate: PickerFileDeletionBoundary,
    ) : PickerFileDeletionBoundary {
        val retainedIds = mutableSetOf<Long>()
        val throwingIds = mutableSetOf<Long>()

        override fun delete(
            mediaStoreId: Long,
            referencedPath: String?,
        ): PickerFileDeletionResult {
            if (mediaStoreId in throwingIds) error("forced picker deletion failure")
            if (mediaStoreId in retainedIds) return PickerFileDeletionResult.RETAINED
            return delegate.delete(mediaStoreId, referencedPath)
        }
    }

    private class RecordingReminderWorkOperations : ReminderWorkOperations {
        private val generations = linkedSetOf<Pair<Long, Long>>()
        val cancelledNotificationIds = mutableListOf<Long>()
        var notificationCancellationFailure: Throwable? = null

        fun targetsFor(screenshotId: Long): List<Long> = generations
            .filter { it.first == screenshotId }
            .map { it.second }

        override suspend fun enqueue(spec: ReminderScheduleSpec) {
            generations += spec.screenshotId to spec.targetEpochSeconds
        }

        override suspend fun cancelGeneration(screenshotId: Long, targetEpochSeconds: Long) {
            generations -= screenshotId to targetEpochSeconds
        }

        override suspend fun cancelNotification(screenshotId: Long) {
            notificationCancellationFailure?.let { throw it }
            cancelledNotificationIds += screenshotId
        }

        override suspend fun cancelAll(screenshotId: Long) {
            generations.removeAll { it.first == screenshotId }
            cancelNotification(screenshotId)
        }
    }

    private class RecordingRequestFactory(context: Context) : MediaStoreRequestFactory {
        private val sender = PendingIntent.getActivity(
            context,
            0,
            Intent("com.shelfie.test.CONFIRM"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        ).intentSender

        val permanentDeleteUris = mutableListOf<Uri>()
        val trashRequests = mutableListOf<Pair<List<Uri>, Boolean>>()
        var cancelPermanentRequests: Boolean = false

        override fun createPermanentDeleteRequest(uris: List<Uri>): IntentSender {
            if (cancelPermanentRequests) throw CancellationException("forced cancellation")
            permanentDeleteUris += uris
            return sender
        }

        override fun createTrashRequest(uris: List<Uri>, trash: Boolean): IntentSender {
            trashRequests += uris to trash
            return sender
        }
    }
}
