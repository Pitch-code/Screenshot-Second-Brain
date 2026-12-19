package com.shelfie.core.media

import androidx.core.net.toUri
import com.shelfie.core.classify.ScreenshotClassifier
import com.shelfie.core.classify.UserRule
import com.shelfie.core.classify.VisualCategories
import com.shelfie.core.database.IndexRecoveryBarrier
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.model.IndexState
import com.shelfie.core.model.ScreenshotCategory
import com.shelfie.core.ocr.ImageAnalyzer
import com.shelfie.core.ocr.ImageLabelEngine
import com.shelfie.core.ocr.OcrFailure
import com.shelfie.core.ocr.OcrResult
import com.shelfie.core.ocr.TextRecognitionEngine
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Indexes one screenshot: claim it, read text, classify it, and persist the result.
 * Each item commits independently, so process death loses at most one item's work.
 */
@Singleton
class ScreenshotIndexer @Inject constructor(
    private val dao: ScreenshotDao,
    private val recognitionEngine: TextRecognitionEngine,
    private val classifier: ScreenshotClassifier,
    private val imageAnalyzer: ImageAnalyzer,
    private val imageLabelEngine: ImageLabelEngine,
    private val recoveryBarrier: IndexRecoveryBarrier,
) {

    /**
     * Processes [entity]. An entity that this caller cannot atomically claim returns
     * [IndexOutcome.AlreadyClaimed] without decoding or running OCR.
     */
    suspend fun index(
        entity: ScreenshotEntity,
        rules: List<UserRule> = emptyList(),
        nowSeconds: Long = System.currentTimeMillis() / 1000,
    ): IndexOutcome {
        // Recovery must run before any claim in this process. Once it completes,
        // no later worker is allowed to reset an active IN_PROGRESS row.
        recoveryBarrier.awaitRecovery()

        // Eligibility and the PENDING/FAILED -> IN_PROGRESS transition happen in
        // one SQL statement, so only one concurrent caller can proceed.
        if (dao.claimForIndexing(entity.id) == 0) return IndexOutcome.AlreadyClaimed

        return try {
            val uri = entity.uri.toUri()

            when (val result = recognitionEngine.recognize(uri)) {
                is OcrResult.Success -> {
                    var classification = classifier.classify(result.text, rules)

                    // Only text-light screenshots that text classification could
                    // not place pay for the visual fallback model.
                    if (classification.category == ScreenshotCategory.NOT_SORTED &&
                        result.text.trim().length < VISUAL_FALLBACK_MAX_CHARS
                    ) {
                        val visual = VisualCategories.categoryFor(imageLabelEngine.label(uri))
                        if (visual != null) {
                            classification = classification.copy(
                                category = visual,
                                confidence = 0.5,
                            )
                        }
                    }

                    // Duplicate and blur signals are best-effort cleanup metadata.
                    imageAnalyzer.analyze(uri)?.let { quality ->
                        dao.setQuality(
                            id = entity.id,
                            hash = quality.perceptualHash,
                            blurScore = quality.blurVariance.toFloat(),
                        )
                    }

                    dao.saveIndexResult(
                        screenshotId = entity.id,
                        text = result.text,
                        category = classification.category,
                        confidence = classification.confidence.toFloat(),
                        primaryValue = classification.primaryValue,
                        indexedAt = nowSeconds,
                    )

                    // Empty recognised text is still a successful read. The row's
                    // INDEXED state plus empty text records that without presenting
                    // a normal photo as an error in diagnostics.
                    IndexOutcome.Indexed
                }

                is OcrResult.Failure -> {
                    val detail = result.detail ?: result.cause?.message ?: result.reason.name

                    when (result.reason) {
                        OcrFailure.FILE_MISSING -> {
                            dao.softDelete(listOf(entity.id), nowSeconds)
                            IndexOutcome.Gone
                        }

                        OcrFailure.PERMISSION_DENIED -> {
                            // Access loss is not the item's fault and consumes no
                            // retry attempt. Put the active claim back in the queue.
                            dao.setLastError(entity.id, detail)
                            dao.requeue(entity.id)
                            IndexOutcome.AccessLost
                        }

                        OcrFailure.DECODE_FAILED, OcrFailure.UNSUPPORTED -> {
                            dao.markFailed(entity.id, IndexState.SKIPPED, detail)
                            IndexOutcome.Skipped
                        }

                        OcrFailure.RECOGNITION_FAILED -> {
                            dao.markFailed(entity.id, IndexState.FAILED, detail)
                            IndexOutcome.Retryable
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            // An unmodelled exception must not strand this process's claim forever.
            // requeue() is state-guarded, so this cannot overwrite a committed result.
            withContext(NonCancellable) {
                runCatching { dao.requeue(entity.id) }
            }
            throw error
        }
    }

    private companion object {
        const val VISUAL_FALLBACK_MAX_CHARS = 16
    }
}

/** What happened to one screenshot. */
enum class IndexOutcome {
    Indexed,

    /** Another caller owns the row, or the row is no longer eligible. */
    AlreadyClaimed,

    /** Unreadable image; will not be retried. */
    Skipped,

    /** Transient failure; eligible for another attempt later. */
    Retryable,

    /** Underlying file no longer exists. */
    Gone,

    /** Media access disappeared; callers should stop the batch immediately. */
    AccessLost,
}
