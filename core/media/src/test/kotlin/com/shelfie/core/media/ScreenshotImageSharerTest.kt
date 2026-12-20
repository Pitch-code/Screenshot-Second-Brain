package com.shelfie.core.media

import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.database.ShelfieDatabase
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.model.ScreenshotSource
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ScreenshotImageSharerTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var database: ShelfieDatabase
    private lateinit var dao: ScreenshotDao
    private lateinit var originalStore: PickerOriginalStore
    private lateinit var sharer: ScreenshotImageSharer
    private lateinit var originalDirectory: File

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, ShelfieDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = database.screenshotDao()
        originalDirectory = File(context.filesDir, PickerOriginalStore.DIRECTORY)
        originalDirectory.deleteRecursively()
        originalStore = PickerOriginalStore(context, context.contentResolver)
        sharer = ScreenshotImageSharer(
            context = context,
            dao = dao,
            originalStore = originalStore,
            privateUriFactory = PrivateShareUriFactory { file ->
                Uri.parse("content://private.share/${file.name.substringBefore("--")}")
            },
        )
    }

    @After
    fun tearDown() {
        database.close()
        originalDirectory.deleteRecursively()
    }

    @Suppress("DEPRECATION")
    @Test
    fun `one original uses ACTION_SEND with one read-only stream`() = runTest {
        val id = insertPicker(-1L, "shot.jpg", "jpeg bytes")

        val ready = sharer.prepare(listOf(id)) as ImageSharePreparation.Ready
        val send = checkNotNull(ready.chooserIntent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))
        val stream = checkNotNull(send.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))

        assertThat(ready.sharedCount).isEqualTo(1)
        assertThat(ready.failures).isEmpty()
        assertThat(send.action).isEqualTo(Intent.ACTION_SEND)
        assertThat(send.type).isEqualTo("image/jpeg")
        assertThat(stream).isEqualTo(Uri.parse("content://private.share/-1"))
        assertThat(send.clipData?.itemCount).isEqualTo(1)
        assertThat(send.clipData?.getItemAt(0)?.uri).isEqualTo(stream)
        assertThat(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION).isNotEqualTo(0)
        assertThat(send.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION).isEqualTo(0)
        assertThat(send.hasExtra(Intent.EXTRA_TEXT)).isFalse()
    }

    @Suppress("DEPRECATION")
    @Test
    fun `picker MIME follows decoder-aligned managed extension not provider filename`() = runTest {
        val source = File(temporaryFolder.root, "actual.png").apply { writeText("png bytes") }
        val path = checkNotNull(
            originalStore.save("-6", Uri.fromFile(source), "corrected.png"),
        )
        val id = dao.insertDiscovered(
            ScreenshotEntity(
                mediaStoreId = -6L,
                uri = path,
                displayName = "provider-lied.jpg",
                relativePath = "",
                dateAdded = 6,
                sizeBytes = File(path).length(),
                width = 10,
                height = 10,
                source = ScreenshotSource.PICKER,
                localThumbnailPath = path,
            ),
        )

        val ready = sharer.prepare(listOf(id)) as ImageSharePreparation.Ready
        val send = checkNotNull(ready.chooserIntent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))

        assertThat(send.type).isEqualTo("image/png")
    }

    @Suppress("DEPRECATION")
    @Test
    fun `MediaStore content URI stays original and uses provider image MIME`() = runTest {
        val source = File(temporaryFolder.root, "media.png").apply { writeText("media bytes") }
        val provider = ReadOnlyImageProvider(source, "image/png").apply {
            attachInfo(
                RuntimeEnvironment.getApplication(),
                ProviderInfo().apply { authority = "media.test" },
            )
        }
        ShadowContentResolver.registerProviderInternal("media.test", provider)
        val mediaUri = Uri.parse("content://media.test/original/9")
        val id = dao.insertDiscovered(
            ScreenshotEntity(
                mediaStoreId = 9L,
                uri = mediaUri.toString(),
                displayName = "Screenshot.png",
                relativePath = "Pictures/Screenshots/",
                dateAdded = 9,
                sizeBytes = source.length(),
                width = 10,
                height = 10,
                source = ScreenshotSource.MEDIA_STORE,
            ),
        )

        val ready = sharer.prepare(listOf(id)) as ImageSharePreparation.Ready
        val send = checkNotNull(ready.chooserIntent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))

        assertThat(send.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)).isEqualTo(mediaUri)
        assertThat(send.type).isEqualTo("image/png")
    }

    @Suppress("DEPRECATION")
    @Test
    fun `multiple mixed originals use ordered ACTION_SEND_MULTIPLE and image wildcard`() =
        runTest {
            val jpeg = insertPicker(-2L, "first.jpg", "first bytes")
            val png = insertPicker(-3L, "second.png", "second bytes")

            val ready = sharer.prepare(linkedSetOf(jpeg, png)) as ImageSharePreparation.Ready
            val send = checkNotNull(
                ready.chooserIntent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT),
            )
            val streams = checkNotNull(
                send.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM),
            )

            assertThat(send.action).isEqualTo(Intent.ACTION_SEND_MULTIPLE)
            assertThat(send.type).isEqualTo("image/*")
            assertThat(streams).containsExactly(
                Uri.parse("content://private.share/-2"),
                Uri.parse("content://private.share/-3"),
            ).inOrder()
            assertThat(send.clipData?.itemCount).isEqualTo(2)
            assertThat(send.clipData?.getItemAt(0)?.uri).isEqualTo(streams[0])
            assertThat(send.clipData?.getItemAt(1)?.uri).isEqualTo(streams[1])
            assertThat(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION).isNotEqualTo(0)
            assertThat(send.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION).isEqualTo(0)

            val excluded = ready.chooserIntent.getParcelableArrayExtra(
                Intent.EXTRA_EXCLUDE_COMPONENTS,
            )?.map { it as ComponentName }
            assertThat(excluded).containsExactly(
                ComponentName(
                    RuntimeEnvironment.getApplication().packageName,
                    ScreenshotImageSharer.SHARE_RECEIVER_ACTIVITY_CLASS,
                ),
            )
        }

    @Test
    fun `partial selection shares readable original and reports legacy copy`() = runTest {
        val shareable = insertPicker(-4L, "new.png", "new exact bytes")
        val legacyId = dao.insertDiscovered(
            ScreenshotEntity(
                mediaStoreId = -5L,
                uri = File(temporaryFolder.root, "legacy.jpg").absolutePath,
                displayName = "legacy.jpg",
                relativePath = "",
                dateAdded = 1,
                sizeBytes = 5,
                width = 10,
                height = 10,
                source = ScreenshotSource.PICKER,
                localThumbnailPath = File(temporaryFolder.root, "legacy.jpg").absolutePath,
            ),
        )

        val ready = sharer.prepare(listOf(shareable, legacyId)) as ImageSharePreparation.Ready

        assertThat(ready.sharedCount).isEqualTo(1)
        assertThat(ready.failures).containsExactly(
            ImageShareFailure(legacyId, ImageShareFailureReason.ORIGINAL_UNAVAILABLE),
        )
        assertThat(ready.sharedIds).containsExactly(shareable)
        assertThat(
            selectionAfterShare(
                current = linkedSetOf(shareable, legacyId, 777L),
                sharedIds = ready.sharedIds,
            ),
        ).containsExactly(legacyId, 777L).inOrder()
    }

    @Test
    fun `selection over limit shares first hundred and retains the rest`() = runTest {
        val ids = (1..101).map { index ->
            insertManagedPicker(
                mediaStoreId = -(1_000L + index),
                displayName = "$index.png",
            )
        }

        val ready = sharer.prepare(ids) as ImageSharePreparation.Ready

        assertThat(ready.sharedCount).isEqualTo(ScreenshotImageSharer.MAX_SHARE_IMAGES)
        assertThat(ready.failures).containsExactly(
            ImageShareFailure(ids.last(), ImageShareFailureReason.SELECTION_LIMIT),
        )
        val concurrentlySelected = -9_999L
        assertThat(
            selectionAfterShare(
                current = (ids + concurrentlySelected).toSet(),
                sharedIds = ready.sharedIds,
            ),
        ).containsExactly(ids.last(), concurrentlySelected)
    }

    @Test
    fun `all missing or legacy rows return NothingShareable`() = runTest {
        val result = sharer.prepare(listOf(999L))

        assertThat(result).isInstanceOf(ImageSharePreparation.NothingShareable::class.java)
        result as ImageSharePreparation.NothingShareable
        assertThat(result.failures).containsExactly(
            ImageShareFailure(999L, ImageShareFailureReason.MISSING_ROW),
        )
    }

    private class ReadOnlyImageProvider(
        private val file: File,
        private val mimeType: String,
    ) : ContentProvider() {
        override fun onCreate(): Boolean = true
        override fun getType(uri: Uri): String = mimeType
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor = MatrixCursor(projection ?: emptyArray())

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = 0
    }

    private suspend fun insertManagedPicker(
        mediaStoreId: Long,
        displayName: String,
    ): Long {
        originalDirectory.mkdirs()
        val file = File(
            originalDirectory,
            "$mediaStoreId--test--$displayName",
        ).apply { writeText("x") }
        return dao.insertDiscovered(
            ScreenshotEntity(
                mediaStoreId = mediaStoreId,
                uri = file.absolutePath,
                displayName = displayName,
                relativePath = "",
                dateAdded = -mediaStoreId,
                sizeBytes = file.length(),
                width = 10,
                height = 10,
                source = ScreenshotSource.PICKER,
                localThumbnailPath = file.absolutePath,
            ),
        )
    }

    private suspend fun insertPicker(
        mediaStoreId: Long,
        displayName: String,
        content: String,
    ): Long {
        val source = File(temporaryFolder.root, displayName).apply { writeText(content) }
        val path = checkNotNull(
            originalStore.save(mediaStoreId.toString(), Uri.fromFile(source), displayName),
        )
        return dao.insertDiscovered(
            ScreenshotEntity(
                mediaStoreId = mediaStoreId,
                uri = path,
                displayName = displayName,
                relativePath = "",
                dateAdded = -mediaStoreId,
                sizeBytes = File(path).length(),
                width = 10,
                height = 10,
                source = ScreenshotSource.PICKER,
                localThumbnailPath = path,
            ),
        )
    }
}
