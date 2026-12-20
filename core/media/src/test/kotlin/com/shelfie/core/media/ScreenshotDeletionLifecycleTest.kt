package com.shelfie.core.media

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.net.Uri
import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.database.ShelfieDatabase
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.database.entity.ScreenshotTextEntity
import com.shelfie.core.model.ScreenshotSource
import com.shelfie.core.ocr.BitmapDecoder
import com.shelfie.core.ocr.ThumbnailStore
import java.io.File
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
    private lateinit var deleter: ScreenshotDeleter
    private lateinit var thumbnailDirectory: File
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
        deleter = ScreenshotDeleter(dao, requestFactory, thumbnailStore)
        thumbnailDirectory = File(context.filesDir, "picked_thumbnails")
        thumbnailDirectory.deleteRecursively()
        thumbnailDirectory.mkdirs()
    }

    @After
    fun tearDown() {
        database.close()
        thumbnailDirectory.deleteRecursively()
    }

    @Test
    fun `permanent deletion removes picker file before row and FTS`() = runTest {
        val picker = insertPicker("private picker text")
        val unaffected = insertPicker("keep me")
        val pickerFile = fileFor(picker.mediaStoreId).apply { writeText("private bytes") }
        val unaffectedFile = fileFor(unaffected.mediaStoreId).apply { writeText("keep bytes") }

        val removed = deleter.finalizeDeletion(listOf(picker.id))

        assertThat(removed).isEqualTo(1)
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

        val removed = deleter.purgeExpired(threshold = 100)

        assertThat(removed).isEqualTo(2)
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

        val result = deleter.beginCleanup(listOf(picker.id), nowSeconds = 500)

        assertThat(result).isEqualTo(
            CleanupDeletionStart.Completed(pickerDeleted = 1, indexOnlyRemoved = 0),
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

        val result = deleter.beginCleanup(listOf(picker.id, media.id), nowSeconds = 500)

        assertThat(result).isEqualTo(
            CleanupDeletionStart.Completed(pickerDeleted = 1, indexOnlyRemoved = 1),
        )
        assertThat(requestFactory.permanentDeleteUris).isEmpty()
        assertThat(pickerFile.exists()).isFalse()
        assertThat(dao.entityById(picker.id)).isNull()
        assertThat(dao.textFor(picker.id)).isNull()
        assertThat(dao.entityById(media.id)?.isDeleted).isTrue()
        assertThat(dao.entityById(media.id)?.deletedAt).isEqualTo(500)
        assertThat(dao.textFor(media.id)).isEqualTo("media OCR")
    }

    @Test
    fun `cancelled system confirmation restores every row without deleting text or files`() =
        runTest {
            val picker = insertPicker("picker OCR")
            val media = insertMedia("media OCR")
            val pickerFile = fileFor(picker.mediaStoreId).apply { writeText("picker bytes") }

            val start = deleter.beginCleanup(listOf(picker.id, media.id), nowSeconds = 500)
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
            deleter.restore(start.rowIds)

            assertThat(dao.entityById(picker.id)?.isDeleted).isFalse()
            assertThat(dao.entityById(media.id)?.isDeleted).isFalse()
            assertThat(pickerFile.exists()).isTrue()
            assertThat(dao.textFor(picker.id)).isEqualTo("picker OCR")
            assertThat(dao.textFor(media.id)).isEqualTo("media OCR")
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

    private class RecordingRequestFactory(context: Context) : MediaStoreRequestFactory {
        private val sender = PendingIntent.getActivity(
            context,
            0,
            Intent("com.shelfie.test.CONFIRM"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        ).intentSender

        val permanentDeleteUris = mutableListOf<Uri>()
        val trashRequests = mutableListOf<Pair<List<Uri>, Boolean>>()

        override fun createPermanentDeleteRequest(uris: List<Uri>): IntentSender {
            permanentDeleteUris += uris
            return sender
        }

        override fun createTrashRequest(uris: List<Uri>, trash: Boolean): IntentSender {
            trashRequests += uris to trash
            return sender
        }
    }
}
