package com.shelfie.core.media

import android.graphics.Bitmap
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.classify.ScreenshotClassifier
import com.shelfie.core.classify.UserRule
import com.shelfie.core.database.IndexRecoveryBarrier
import com.shelfie.core.database.ShelfieDatabase
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.datastore.RuleUpdateResult
import com.shelfie.core.datastore.UserRuleStore
import com.shelfie.core.model.CategorySource
import com.shelfie.core.model.ImageLabelEvidence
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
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
    private lateinit var ruleStore: UserRuleStore
    private lateinit var ruleStoreScope: CoroutineScope
    private lateinit var ruleMutationCoordinator: RuleMutationCoordinator
    private lateinit var reminderStateCoordinator: ReminderStateCoordinator
    private lateinit var reminderScheduler: ReminderScheduler
    private lateinit var reminderWork: RecordingReminderWorkOperations

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            ShelfieDatabase::class.java,
        ).allowMainThreadQueries().build()
        dao = database.screenshotDao()
        decoder = BitmapDecoder(RuntimeEnvironment.getApplication().contentResolver)
        ruleStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        ruleStore = UserRuleStore(
            PreferenceDataStoreFactory.create(
                scope = ruleStoreScope,
                produceFile = { File(temporaryFolder.root, "indexer-rules.preferences_pb") },
            ),
        )
        ruleMutationCoordinator = RuleMutationCoordinator()
        reminderStateCoordinator = ReminderStateCoordinator()
        reminderWork = RecordingReminderWorkOperations()
        reminderScheduler = ReminderScheduler(
            dao,
            reminderWork,
            reminderStateCoordinator,
        )
    }

    @After
    fun tearDown() {
        ruleStoreScope.cancel()
        database.close()
    }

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
        assertThat(saved.categoryConfidence).isWithin(0.0001f).of(0.81f)
        assertThat(saved.categoryScore).isWithin(0.0001f).of(0.90f)
        assertThat(saved.categoryMargin).isWithin(0.0001f).of(0.90f)
    }

    @Test
    fun `manual not sorted row remains protected from visual fallback`() = runTest {
        val indexer = indexer(
            recognizer = RecordingRecognizer(text = ""),
            imageLabelEngine = CatLabelEngine,
        )
        val entity = insertFixture(
            category = ScreenshotCategory.NOT_SORTED,
            categorySource = CategorySource.MANUAL,
        )

        assertThat(indexer.index(entity)).isEqualTo(IndexOutcome.Indexed)

        val saved = dao.byIds(listOf(entity.id)).single()
        assertThat(saved.category).isEqualTo(ScreenshotCategory.NOT_SORTED)
        assertThat(saved.categorySource).isEqualTo(CategorySource.MANUAL)
        assertThat(saved.categoryConfidence).isEqualTo(1f)
    }

    @Test
    fun `text at visual fallback limit remains on the text path`() = runTest {
        val indexer = indexer(
            recognizer = RecordingRecognizer(text = "abcdefghijklmnop"),
            imageLabelEngine = CatLabelEngine,
        )
        val entity = insertFixture()

        assertThat(indexer.index(entity)).isEqualTo(IndexOutcome.Indexed)

        val saved = dao.byIds(listOf(entity.id)).single()
        assertThat(saved.category).isEqualTo(ScreenshotCategory.NOT_SORTED)
        assertThat(saved.categorySource).isEqualTo(CategorySource.UNSORTED)
    }

    @Test
    fun `stale batch rule is revalidated before ownership commits`() = runTest {
        val stored = checkNotNull(
            ruleStore.add("Zerodha", ScreenshotCategory.DOCUMENTS),
        )
        val staleSnapshot = listOf(
            UserRule(
                id = stored.id,
                keyword = stored.keyword,
                category = stored.category,
                enabled = stored.enabled,
            ),
        )
        val snapshotGeneration = ruleMutationCoordinator.generation()
        val entity = insertFixture()
        val recognizer = PausingRecognizer(text = "Zerodha")
        val indexing = async {
            indexer(recognizer).index(
                entity = entity,
                rules = staleSnapshot,
                ruleGeneration = snapshotGeneration,
            )
        }

        // Let OCR start with the old batch snapshot, then remove the rule while
        // that item is in flight. The final classify-and-commit must observe the
        // mutation made under the same process-wide lock.
        recognizer.awaitStarted()
        ruleMutationCoordinator.withRuleLock {
            dao.clearRuleAndRequeue(stored.id)
            ruleStore.remove(stored.id)
            ruleMutationCoordinator.markRulesChanged()
        }
        recognizer.resume()

        assertThat(indexing.await()).isEqualTo(IndexOutcome.Indexed)
        val saved = dao.byIds(listOf(entity.id)).single()
        assertThat(saved.category).isEqualTo(ScreenshotCategory.NOT_SORTED)
        assertThat(saved.categorySource).isEqualTo(CategorySource.UNSORTED)
        assertThat(saved.matchedRuleId).isNull()
    }

    @Test
    fun `stale nonmatch is revalidated when edit makes it match`() = runTest {
        val stored = checkNotNull(
            ruleStore.add("alpha rule", ScreenshotCategory.DOCUMENTS),
        )
        val staleSnapshot = listOf(
            UserRule(
                id = stored.id,
                keyword = stored.keyword,
                category = stored.category,
                enabled = stored.enabled,
            ),
        )
        val snapshotGeneration = ruleMutationCoordinator.generation()
        val entity = insertFixture()
        val recognizer = PausingRecognizer(text = "beta rule")
        val indexing = async {
            indexer(recognizer).index(
                entity = entity,
                rules = staleSnapshot,
                ruleGeneration = snapshotGeneration,
            )
        }

        // The old snapshot produces UNSORTED. Change the rule while OCR is paused;
        // the final non-manual commit must notice generation and classify again.
        recognizer.awaitStarted()
        ruleMutationCoordinator.withRuleLock {
            val updated = ruleStore.update(
                ruleId = stored.id,
                keyword = "beta rule",
                category = ScreenshotCategory.PAYMENTS,
            ) as RuleUpdateResult.Updated
            ruleMutationCoordinator.markRulesChanged()
            ruleStore.clearPendingMutation(checkNotNull(updated.pendingMutation))
        }
        recognizer.resume()

        assertThat(indexing.await()).isEqualTo(IndexOutcome.Indexed)
        val saved = dao.byIds(listOf(entity.id)).single()
        assertThat(saved.category).isEqualTo(ScreenshotCategory.PAYMENTS)
        assertThat(saved.categorySource).isEqualTo(CategorySource.USER_RULE)
        assertThat(saved.matchedRuleId).isEqualTo(stored.id)
    }

    @Test
    fun `hard delete while OCR is delayed rejects stale commit without restoring FTS`() = runTest {
        val recognizer = PausingRecognizer(text = "delayed private OCR")
        val entity = insertFixture()
        val indexing = async { indexer(recognizer).index(entity) }

        recognizer.awaitStarted()
        assertThat(dao.hardDelete(listOf(entity.id))).isEqualTo(1)
        recognizer.resume()

        assertThat(indexing.await()).isEqualTo(IndexOutcome.Stale)
        assertThat(dao.entityById(entity.id)).isNull()
        assertThat(dao.textFor(entity.id)).isNull()
    }

    @Test
    fun `missing decode removes reminder work and any posted notification`() = runTest {
        val entity = insertMissingFixture()
        val target = 2_000L
        assertThat(
            reminderScheduler.setReminder(
                screenshotId = entity.id,
                targetEpochSeconds = target,
                nowEpochSeconds = 1_000L,
            ),
        ).isTrue()
        reminderWork.cancelledNotificationIds.clear()

        val outcome = indexer(RecordingRecognizer()).index(entity, nowSeconds = 1_500L)

        assertThat(outcome).isEqualTo(IndexOutcome.Gone)
        val hidden = dao.entityById(entity.id)!!
        assertThat(hidden.isDeleted).isTrue()
        assertThat(hidden.reminderAt).isNull()
        assertThat(reminderWork.targetsFor(entity.id)).isEmpty()
        assertThat(reminderWork.cancelledNotificationIds).contains(entity.id)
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
        ruleStore = ruleStore,
        ruleMutationCoordinator = ruleMutationCoordinator,
        reminderScheduler = reminderScheduler,
        reminderStateCoordinator = reminderStateCoordinator,
    )

    private suspend fun insertMissingFixture(): ScreenshotEntity {
        val missingPath = File(temporaryFolder.root, "missing.png").absolutePath
        val entity = ScreenshotEntity(
            mediaStoreId = -456L,
            uri = missingPath,
            displayName = "missing.png",
            relativePath = "",
            dateAdded = 1_800_000_001L,
            sizeBytes = 100,
            width = 120,
            height = 240,
            source = ScreenshotSource.PICKER,
            localThumbnailPath = missingPath,
        )
        val id = dao.insertDiscovered(entity)
        return entity.copy(id = id)
    }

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
            return OcrResult.Success(text = text, blockCount = 1)
        }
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

    private class RecordingReminderWorkOperations : ReminderWorkOperations {
        private val generations = linkedSetOf<Pair<Long, Long>>()
        val cancelledNotificationIds = mutableListOf<Long>()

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
            cancelledNotificationIds += screenshotId
        }

        override suspend fun cancelAll(screenshotId: Long) {
            generations.removeAll { it.first == screenshotId }
            cancelNotification(screenshotId)
        }
    }

    private object CatLabelEngine : ImageLabelEngine {
        override suspend fun label(bitmap: Bitmap): List<ImageLabelEvidence> = listOf(
            ImageLabelEvidence(text = "cat", index = 8, confidence = 0.90f),
        )
    }

    private object EmptyLabelEngine : ImageLabelEngine {
        override suspend fun label(bitmap: Bitmap): List<ImageLabelEvidence> = emptyList()
    }
}
