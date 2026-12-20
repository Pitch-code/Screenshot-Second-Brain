package com.shelfie.core.media

import android.content.Context
import android.content.IntentSender
import android.graphics.Bitmap
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.classify.ScreenshotClassifier
import com.shelfie.core.database.IndexRecoveryBarrier
import com.shelfie.core.database.ShelfieDatabase
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.database.entity.ScreenshotTextEntity
import com.shelfie.core.datastore.ShelfiePreferences
import com.shelfie.core.datastore.UserRuleStore
import com.shelfie.core.model.ImageLabelEvidence
import com.shelfie.core.media.backup.OrganizationRestoreRecovery
import com.shelfie.core.model.IndexState
import com.shelfie.core.model.ScreenshotSource
import com.shelfie.core.ocr.BitmapDecoder
import com.shelfie.core.ocr.ImageAnalyzer
import com.shelfie.core.ocr.ImageLabelEngine
import com.shelfie.core.ocr.OcrResult
import com.shelfie.core.ocr.TextRecognitionEngine
import com.shelfie.core.ocr.ThumbnailStore
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.absoluteValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Cross-store race coverage for picker re-import and retained-row expiry. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PickerImportExpirySerializationTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var database: ShelfieDatabase
    private lateinit var dao: ScreenshotDao
    private lateinit var dataStoreScope: CoroutineScope
    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var bitmapDecoder: BitmapDecoder
    private lateinit var thumbnailStore: ThumbnailStore
    private lateinit var originalStore: PickerOriginalStore
    private lateinit var mediaMutationCoordinator: MediaMutationCoordinator
    private lateinit var thumbnailDirectory: File
    private lateinit var originalDirectory: File
    private var restoreRecoveryCalls = 0

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, ShelfieDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = database.screenshotDao()
        dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        dataStore = PreferenceDataStoreFactory.create(
            scope = dataStoreScope,
            produceFile = { File(temporaryFolder.root, "import-expiry.preferences_pb") },
        )
        bitmapDecoder = BitmapDecoder(context.contentResolver)
        thumbnailStore = ThumbnailStore(context, bitmapDecoder)
        originalStore = PickerOriginalStore(context, context.contentResolver)
        mediaMutationCoordinator = MediaMutationCoordinator()
        thumbnailDirectory = File(context.filesDir, "picked_thumbnails")
        thumbnailDirectory.deleteRecursively()
        thumbnailDirectory.mkdirs()
        originalDirectory = File(context.filesDir, PickerOriginalStore.DIRECTORY)
        originalDirectory.deleteRecursively()
        originalDirectory.mkdirs()
        restoreRecoveryCalls = 0
    }

    @After
    fun tearDown() {
        dataStoreScope.cancel()
        database.close()
        thumbnailDirectory.deleteRecursively()
        originalDirectory.deleteRecursively()
    }

    @Test
    fun `picker preparation waits for organization restore recovery`() = runTest {
        val source = sourceImage("recovery-order.png")
        val sourceUri = Uri.fromFile(source)
        val recoveryStarted = CompletableDeferred<Unit>()
        val releaseRecovery = CompletableDeferred<Unit>()
        val recognizer = CountingRecognizer()
        val (importer, _) = graph(
            pickerFiles = ThumbnailPickerFileDeletionBoundary(thumbnailStore, originalStore),
            recognizer = recognizer,
            restoreRecovery = {
                recoveryStarted.complete(Unit)
                releaseRecovery.await()
            },
        )

        val importing = async(Dispatchers.IO) { importer.import(listOf(sourceUri)) }
        recoveryStarted.await()

        assertThat(dao.idForMediaStoreId(stableKey(sourceUri))).isNull()
        assertThat(originalDirectory.listFiles().orEmpty()).isEmpty()
        assertThat(recognizer.calls).isEqualTo(0)

        releaseRecovery.complete(Unit)
        assertThat(importing.await()).isEqualTo(1)
        assertThat(recognizer.calls).isEqualTo(1)
    }

    @Test
    fun `failed organization recovery blocks picker file Room and OCR side effects`() = runTest {
        val source = sourceImage("recovery-failure.png")
        val sourceUri = Uri.fromFile(source)
        val recognizer = CountingRecognizer()
        val (importer, _) = graph(
            pickerFiles = ThumbnailPickerFileDeletionBoundary(thumbnailStore, originalStore),
            recognizer = recognizer,
            restoreRecovery = { error("forced restore recovery failure") },
        )

        val failure = runCatching { importer.import(listOf(sourceUri)) }.exceptionOrNull()

        assertThat(failure).isNotNull()
        assertThat(dao.idForMediaStoreId(stableKey(sourceUri))).isNull()
        assertThat(originalDirectory.listFiles().orEmpty()).isEmpty()
        assertThat(recognizer.calls).isEqualTo(0)
    }

    @Test
    fun `extensionless import uses decoder MIME for shareable filename`() = runTest {
        val source = sourceImage("extensionless")
        val sourceUri = Uri.fromFile(source)
        val (importer, _) = graph(
            pickerFiles = ThumbnailPickerFileDeletionBoundary(thumbnailStore, originalStore),
            recognizer = ImmediateRecognizer("extensionless OCR"),
        )

        assertThat(importer.import(listOf(sourceUri))).isEqualTo(1)
        assertThat(restoreRecoveryCalls).isEqualTo(1)

        val rowId = checkNotNull(dao.idForMediaStoreId(stableKey(sourceUri)))
        val row = checkNotNull(dao.entityById(rowId))
        assertThat(File(row.uri).extension).isEqualTo("png")
        assertThat(File(row.uri).readBytes()).isEqualTo(source.readBytes())
    }

    @Test
    fun `re-import holds expiry out through candidate indexing`() = runTest {
        val source = sourceImage("import-wins.png")
        val sourceUri = Uri.fromFile(source)
        val oldRow = seedExpiredPicker(sourceUri, "old private OCR")
        val recognizer = PausingRecognizer("new private OCR")
        val (importer, deleter) = graph(
            pickerFiles = ThumbnailPickerFileDeletionBoundary(thumbnailStore, originalStore),
            recognizer = recognizer,
        )

        val importing = async(Dispatchers.IO) { importer.import(listOf(sourceUri)) }
        withContext(Dispatchers.IO) {
            withTimeout(5_000) { recognizer.awaitStarted() }
        }

        // The copy has been replaced and the row is live and claimed, but indexing
        // is deliberately suspended. Expiry must still wait for the outer media lock.
        val claimed = checkNotNull(dao.entityById(oldRow.id))
        assertThat(claimed.isDeleted).isFalse()
        assertThat(claimed.indexState).isEqualTo(IndexState.IN_PROGRESS)
        val expiry = async(Dispatchers.IO) { deleter.purgeExpired(Long.MAX_VALUE) }
        val prematureExpiry = withContext(Dispatchers.IO) {
            withTimeoutOrNull(CONTENTION_WINDOW_MILLIS) { expiry.await() }
        }
        assertThat(prematureExpiry).isNull()

        recognizer.resume()
        assertThat(importing.await()).isEqualTo(1)
        assertThat(expiry.await().removedCount).isEqualTo(0)

        val saved = checkNotNull(dao.entityById(oldRow.id))
        assertThat(saved.isDeleted).isFalse()
        assertThat(saved.indexState).isEqualTo(IndexState.INDEXED)
        assertThat(File(saved.uri).readBytes()).isEqualTo(source.readBytes())
        assertThat(saved.localThumbnailPath).isEqualTo(saved.uri)
        assertThat(File(checkNotNull(saved.localThumbnailPath)).exists()).isTrue()
        assertThat(dao.textFor(saved.id)).isEqualTo("new private OCR")
    }

    @Test
    fun `expiry snapshot finishes before re-import creates and indexes replacement`() = runTest {
        val source = sourceImage("expiry-wins.png")
        val sourceUri = Uri.fromFile(source)
        val oldRow = seedExpiredPicker(sourceUri, "expired private OCR")
        val deletion = PausingPickerDeletion(thumbnailStore)
        val (importer, deleter) = graph(
            pickerFiles = deletion,
            recognizer = ImmediateRecognizer("replacement OCR"),
        )

        val expiry = async(Dispatchers.IO) { deleter.purgeExpired(Long.MAX_VALUE) }
        assertThat(deletion.awaitStarted()).isTrue()

        // Expiry already snapshotted the old row and is suspended at file deletion.
        // Import cannot replace the bytes or reactivate that stale identity yet.
        val importing = async(Dispatchers.IO) { importer.import(listOf(sourceUri)) }
        try {
            val prematureImport = withContext(Dispatchers.IO) {
                withTimeoutOrNull(CONTENTION_WINDOW_MILLIS) { importing.await() }
            }
            assertThat(prematureImport).isNull()
            assertThat(dao.entityById(oldRow.id)?.isDeleted).isTrue()
        } finally {
            deletion.resume()
        }

        assertThat(expiry.await().removedCount).isEqualTo(1)
        assertThat(importing.await()).isEqualTo(1)

        val replacementId = checkNotNull(dao.idForMediaStoreId(oldRow.mediaStoreId))
        val replacement = checkNotNull(dao.entityById(replacementId))
        assertThat(replacement.isDeleted).isFalse()
        assertThat(replacement.indexState).isEqualTo(IndexState.INDEXED)
        assertThat(File(replacement.uri).readBytes()).isEqualTo(source.readBytes())
        assertThat(replacement.localThumbnailPath).isEqualTo(replacement.uri)
        assertThat(File(checkNotNull(replacement.localThumbnailPath)).exists()).isTrue()
        assertThat(dao.textFor(replacement.id)).isEqualTo("replacement OCR")
    }

    private fun graph(
        pickerFiles: PickerFileDeletionBoundary,
        recognizer: TextRecognitionEngine,
        restoreRecovery: suspend () -> Unit = { restoreRecoveryCalls++ },
    ): Pair<PickerImporter, ScreenshotDeleter> {
        val reminderStateCoordinator = ReminderStateCoordinator()
        val reminderScheduler = ReminderScheduler(
            dao,
            NoOpReminderWorkOperations,
            reminderStateCoordinator,
        )
        val deleter = ScreenshotDeleter(
            dao = dao,
            requestFactory = UnusedRequestFactory,
            pickerFiles = pickerFiles,
            mediaMutationCoordinator = mediaMutationCoordinator,
            reminderScheduler = reminderScheduler,
            reminderStateCoordinator = reminderStateCoordinator,
        )
        val preferences = ShelfiePreferences(dataStore)
        val ruleStore = UserRuleStore(dataStore)
        val ruleMutationCoordinator = RuleMutationCoordinator()
        val recoveryBarrier = IndexRecoveryBarrier(dao)
        val accessChecker = MediaAccessChecker(context)
        val repository = ScreenshotRepository(
            dao = dao,
            mediaStore = MediaStoreScreenshotSource(
                context = context,
                contentResolver = context.contentResolver,
                accessChecker = accessChecker,
            ),
            preferences = preferences,
            ruleStore = ruleStore,
            accessChecker = accessChecker,
            recoveryBarrier = recoveryBarrier,
            ruleMutationCoordinator = ruleMutationCoordinator,
            deleter = deleter,
        )
        val indexer = ScreenshotIndexer(
            dao = dao,
            bitmapDecoder = bitmapDecoder,
            recognitionEngine = recognizer,
            classifier = ScreenshotClassifier(),
            imageAnalyzer = ImageAnalyzer(),
            imageLabelEngine = EmptyLabelEngine,
            recoveryBarrier = recoveryBarrier,
            ruleStore = ruleStore,
            ruleMutationCoordinator = ruleMutationCoordinator,
            reminderScheduler = reminderScheduler,
            reminderStateCoordinator = reminderStateCoordinator,
        )
        val indexCoordinator = IndexCoordinator(
            repository = repository,
            indexer = indexer,
            quota = IndexingQuota(dao, preferences),
            organizationRestoreRecovery = OrganizationRestoreRecovery {
                restoreRecovery()
            },
        )
        return PickerImporter(
            dao = dao,
            contentResolver = context.contentResolver,
            originalStore = originalStore,
            bitmapDecoder = bitmapDecoder,
            indexCoordinator = indexCoordinator,
            mediaMutationCoordinator = mediaMutationCoordinator,
        ) to deleter
    }

    private suspend fun seedExpiredPicker(
        sourceUri: Uri,
        text: String,
    ): ScreenshotEntity {
        val mediaStoreId = stableKey(sourceUri)
        val localFile = File(thumbnailDirectory, "$mediaStoreId.jpg")
        sourceUri.path?.let(::File)?.copyTo(localFile, overwrite = true)
        val entity = ScreenshotEntity(
            mediaStoreId = mediaStoreId,
            uri = localFile.absolutePath,
            displayName = "old-picker.png",
            relativePath = "",
            dateAdded = 1,
            sizeBytes = localFile.length(),
            width = 120,
            height = 240,
            indexState = IndexState.INDEXED,
            isDeleted = true,
            deletedAt = 1,
            source = ScreenshotSource.PICKER,
            localThumbnailPath = localFile.absolutePath,
        )
        val id = dao.insertDiscovered(entity)
        dao.putText(ScreenshotTextEntity(id, text))
        return entity.copy(id = id)
    }

    private fun sourceImage(name: String): File {
        val file = File(temporaryFolder.root, name)
        val bitmap = Bitmap.createBitmap(120, 240, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(0xFF345678.toInt())
            file.outputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            }
        } finally {
            bitmap.recycle()
        }
        return file
    }

    private fun stableKey(uri: Uri): Long =
        -uri.toString().hashCode().toLong().absoluteValue

    private class PausingRecognizer(
        private val text: String,
    ) : TextRecognitionEngine {
        private val started = CompletableDeferred<Unit>()
        private val resume = CompletableDeferred<Unit>()

        suspend fun awaitStarted() = started.await()

        fun resume() {
            resume.complete(Unit)
        }

        override suspend fun recognize(bitmap: Bitmap): OcrResult {
            started.complete(Unit)
            resume.await()
            return OcrResult.Success(text, blockCount = 1)
        }
    }

    private class CountingRecognizer : TextRecognitionEngine {
        var calls = 0
        override suspend fun recognize(bitmap: Bitmap): OcrResult {
            calls++
            return OcrResult.Success("counted OCR", blockCount = 1)
        }
    }

    private class ImmediateRecognizer(
        private val text: String,
    ) : TextRecognitionEngine {
        override suspend fun recognize(bitmap: Bitmap): OcrResult =
            OcrResult.Success(text, blockCount = 1)
    }

    private class PausingPickerDeletion(
        thumbnailStore: ThumbnailStore,
    ) : PickerFileDeletionBoundary {
        private val delegate = ThumbnailPickerFileDeletionBoundary(thumbnailStore)
        private val started = CountDownLatch(1)
        private val resume = CountDownLatch(1)

        fun awaitStarted(): Boolean = started.await(5, TimeUnit.SECONDS)

        fun resume() {
            resume.countDown()
        }

        override fun delete(
            mediaStoreId: Long,
            referencedPath: String?,
        ): PickerFileDeletionResult {
            started.countDown()
            check(resume.await(5, TimeUnit.SECONDS)) { "Timed out waiting to resume deletion" }
            return delegate.delete(mediaStoreId, referencedPath)
        }
    }

    private object EmptyLabelEngine : ImageLabelEngine {
        override suspend fun label(bitmap: Bitmap): List<ImageLabelEvidence> = emptyList()
    }

    private object NoOpReminderWorkOperations : ReminderWorkOperations {
        override suspend fun enqueue(spec: ReminderScheduleSpec) = Unit
        override suspend fun cancelGeneration(screenshotId: Long, targetEpochSeconds: Long) = Unit
        override suspend fun cancelNotification(screenshotId: Long) = Unit
        override suspend fun cancelAll(screenshotId: Long) = Unit
    }

    private object UnusedRequestFactory : MediaStoreRequestFactory {
        override fun createPermanentDeleteRequest(uris: List<Uri>): IntentSender =
            error("Picker expiry must not request MediaStore deletion")

        override fun createTrashRequest(uris: List<Uri>, trash: Boolean): IntentSender =
            error("Picker expiry must not request MediaStore trash")
    }

    private companion object {
        const val CONTENTION_WINDOW_MILLIS = 300L
    }
}
