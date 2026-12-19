package com.shelfie.core.media

import android.graphics.Bitmap
import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.classify.ScreenshotClassifier
import com.shelfie.core.database.IndexRecoveryBarrier
import com.shelfie.core.database.ShelfieDatabase
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.model.CategorySource
import com.shelfie.core.model.IndexState
import com.shelfie.core.model.ScreenshotAction
import com.shelfie.core.model.ScreenshotCategory
import com.shelfie.core.model.ScreenshotSource
import com.shelfie.core.ocr.BitmapDecoder
import com.shelfie.core.ocr.ImageAnalyzer
import com.shelfie.core.ocr.ImageLabelEngine
import com.shelfie.core.ocr.OcrResult
import com.shelfie.core.ocr.TextRecognitionEngine
import java.io.File
import kotlinx.coroutines.CancellationException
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
import org.robolectric.annotation.GraphicsMode

/** Exercises the bitmap ownership boundary around a complete index attempt. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreenshotIndexerOwnershipTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var database: ShelfieDatabase
    private lateinit var dao: ScreenshotDao
    private lateinit var decoder: BitmapDecoder

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            ShelfieDatabase::class.java,
        ).allowMainThreadQueries().build()
        dao = database.screenshotDao()
        decoder = BitmapDecoder(RuntimeEnvironment.getApplication().contentResolver)
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun `successful indexing recycles shared bitmap after every borrower finishes`() = runTest {
        val recognizer = RecordingRecognizer()
        val indexer = indexer(recognizer)
        val entity = insertFixture()

        val outcome = indexer.index(entity)

        assertThat(outcome).isEqualTo(IndexOutcome.Indexed)
        assertThat(recognizer.bitmap).isNotNull()
        assertThat(recognizer.bitmap!!.isRecycled).isTrue()
        assertThat(dao.byIds(listOf(entity.id)).single().indexState)
            .isEqualTo(IndexState.INDEXED)
    }

    @Test
    fun `manual row is reindexed with its forced category and refreshed values`() = runTest {
        val recognizer = RecordingRecognizer(
            text = "Payment successful ₹5,000 debited via UPI",
        )
        val indexer = indexer(recognizer)
        val entity = insertFixture(
            category = ScreenshotCategory.PRODUCTS,
            categorySource = CategorySource.MANUAL,
        )

        val outcome = indexer.index(entity)

        assertThat(outcome).isEqualTo(IndexOutcome.Indexed)
        val saved = dao.byIds(listOf(entity.id)).single()
        assertThat(saved.category).isEqualTo(ScreenshotCategory.PRODUCTS)
        assertThat(saved.categorySource).isEqualTo(CategorySource.MANUAL)
        assertThat(saved.categoryConfidence).isEqualTo(1f)
        assertThat(saved.primaryValue).isEqualTo("5,000")
        assertThat(saved.primaryAction).isEqualTo(ScreenshotAction.SHARE)
        assertThat(saved.classifierVersion).isEqualTo(ScreenshotClassifier.VERSION)
    }

    @Test
    fun `visual fallback records automatic visual provenance`() = runTest {
        val indexer = indexer(
            recognizer = RecordingRecognizer(text = ""),
            imageLabelEngine = CatLabelEngine,
        )
        val entity = insertFixture()

        val outcome = indexer.index(entity)

        assertThat(outcome).isEqualTo(IndexOutcome.Indexed)
        val saved = dao.byIds(listOf(entity.id)).single()
        assertThat(saved.category).isEqualTo(ScreenshotCategory.PETS_ANIMALS)
        assertThat(saved.categorySource).isEqualTo(CategorySource.AUTOMATIC_VISUAL)
        assertThat(saved.categoryConfidence).isEqualTo(0.5f)
        assertThat(saved.categoryScore).isEqualTo(0f)
        assertThat(saved.categoryMargin).isEqualTo(0f)
    }

    @Test
    fun `cancellation requeues claim and still recycles bitmap`() = runTest {
        val recognizer = RecordingRecognizer(cancel = true)
        val indexer = indexer(recognizer)
        val entity = insertFixture()

        var cancellationObserved = false
        try {
            indexer.index(entity)
        } catch (_: CancellationException) {
            cancellationObserved = true
        }

        assertThat(cancellationObserved).isTrue()
        assertThat(recognizer.bitmap).isNotNull()
        assertThat(recognizer.bitmap!!.isRecycled).isTrue()
        assertThat(dao.byIds(listOf(entity.id)).single().indexState)
            .isEqualTo(IndexState.PENDING)
    }

    private fun indexer(
        recognizer: TextRecognitionEngine,
        imageLabelEngine: ImageLabelEngine = EmptyLabelEngine,
    ) = ScreenshotIndexer(
        dao = dao,
        bitmapDecoder = decoder,
        recognitionEngine = recognizer,
        classifier = ScreenshotClassifier(),
        imageAnalyzer = ImageAnalyzer(),
        imageLabelEngine = imageLabelEngine,
        recoveryBarrier = IndexRecoveryBarrier(dao),
    )

    private suspend fun insertFixture(
        category: ScreenshotCategory = ScreenshotCategory.NOT_SORTED,
        categorySource: CategorySource = CategorySource.UNSORTED,
    ): ScreenshotEntity {
        val file = File(temporaryFolder.root, "fixture.png")
        val bitmap = Bitmap.createBitmap(120, 240, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(0xFF234567.toInt())
            file.outputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            }
        } finally {
            bitmap.recycle()
        }

        val entity = ScreenshotEntity(
            mediaStoreId = -123L,
            uri = file.absolutePath,
            displayName = "fixture.png",
            relativePath = "",
            dateAdded = 1_800_000_000L,
            sizeBytes = file.length(),
            width = 120,
            height = 240,
            category = category,
            categoryConfidence = if (categorySource == CategorySource.MANUAL) 1f else 0f,
            categorySource = categorySource,
            source = ScreenshotSource.PICKER,
            localThumbnailPath = file.absolutePath,
        )
        val id = dao.insertDiscovered(entity)
        return entity.copy(id = id)
    }

    private class RecordingRecognizer(
        private val cancel: Boolean = false,
        private val text: String = "This fixture has enough Latin text for classification",
    ) : TextRecognitionEngine {
        var bitmap: Bitmap? = null

        override suspend fun recognize(bitmap: Bitmap): OcrResult {
            this.bitmap = bitmap
            if (cancel) throw CancellationException("test cancellation")
            return OcrResult.Success(
                text = text,
                blockCount = 1,
            )
        }
    }

    private object CatLabelEngine : ImageLabelEngine {
        override suspend fun label(bitmap: Bitmap): List<String> = listOf("cat")
    }

    private object EmptyLabelEngine : ImageLabelEngine {
        override suspend fun label(bitmap: Bitmap): List<String> = emptyList()
    }
}
