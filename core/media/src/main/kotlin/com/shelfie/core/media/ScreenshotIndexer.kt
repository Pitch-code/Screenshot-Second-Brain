package com.shelfie.core.media

import android.graphics.Bitmap
import androidx.core.net.toUri
import com.shelfie.core.classify.Classification
import com.shelfie.core.classify.ScreenshotClassifier
import com.shelfie.core.classify.UserRule
import com.shelfie.core.classify.VisualCategories
import com.shelfie.core.database.IndexRecoveryBarrier
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.datastore.StoredRule
import com.shelfie.core.datastore.UserRuleStore
import com.shelfie.core.model.CategorySource
import com.shelfie.core.model.IndexState
import com.shelfie.core.model.ScreenshotSource
import com.shelfie.core.ocr.BitmapDecoder
import com.shelfie.core.ocr.ImageAnalyzer
import com.shelfie.core.ocr.ImageLabelEngine
import com.shelfie.core.ocr.ImageQualityResult
import com.shelfie.core.ocr.OcrFailure
import com.shelfie.core.ocr.OcrResult
import com.shelfie.core.ocr.TextRecognitionEngine
import java.io.FileNotFoundException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Indexes one screenshot: claim it, decode it once, analyze the shared bitmap,
 * and persist the complete result atomically.
 *
 * This class owns the decoded bitmap. OCR and visual labelling borrow it without
 * recycling it; quality analysis may create and recycle only its own tiny copy.
 * Each item commits independently, so process death loses at most one item's work.
 */
@Singleton
class ScreenshotIndexer @Inject constructor(
    private val dao: ScreenshotDao,
    private val bitmapDecoder: BitmapDecoder,
    private val recognitionEngine: TextRecognitionEngine,
    private val classifier: ScreenshotClassifier,
    private val imageAnalyzer: ImageAnalyzer,
    private val imageLabelEngine: ImageLabelEngine,
    private val recoveryBarrier: IndexRecoveryBarrier,
    private val ruleStore: UserRuleStore,
    private val ruleMutationCoordinator: RuleMutationCoordinator,
    private val reminderScheduler: ReminderScheduler,
    private val reminderStateCoordinator: ReminderStateCoordinator,
) {

    /**
     * Processes [entity]. An entity that this caller cannot atomically claim returns
     * [IndexOutcome.AlreadyClaimed] without decoding or running OCR.
     */
    suspend fun index(
        entity: ScreenshotEntity,
        rules: List<UserRule> = emptyList(),
        ruleGeneration: Long = ruleMutationCoordinator.generation(),
        nowSeconds: Long = System.currentTimeMillis() / 1000,
    ): IndexOutcome {
        // Recovery must run before any claim in this process. Once it completes,
        // no later worker is allowed to reset an active IN_PROGRESS row.
        recoveryBarrier.awaitRecovery()

        // Eligibility and the PENDING/FAILED -> IN_PROGRESS transition happen in
        // one SQL statement, so only one concurrent caller can proceed.
        if (dao.claimForIndexing(entity.id) == 0) return IndexOutcome.AlreadyClaimed

        var bitmap: Bitmap? = null
        return try {
            val uri = entity.uri.toUri()

            // MediaStore dimensions describe the bytes behind its URI and avoid a
            // bounds-only stream open. Picker rows point at a downscaled local copy
            // while retaining the original dimensions, so they must read bounds.
            val trustedDimensions = if (entity.source == ScreenshotSource.MEDIA_STORE) {
                entity.width to entity.height
            } else {
                null
            }

            bitmap = traceIndexStage(IndexTraceStage.DECODE) {
                withContext(Dispatchers.IO) {
                    bitmapDecoder.decodeDownsampled(uri, trustedDimensions)
                }
            }

            val decodedBitmap = bitmap
            if (decodedBitmap == null) {
                // Preserve the existing null-decode diagnostic and terminal SKIPPED
                // outcome for deterministically missing, invalid, or unsupported bytes.
                traceIndexStage(IndexTraceStage.DB_WRITE) {
                    dao.markFailed(
                        id = entity.id,
                        state = IndexState.SKIPPED,
                        error = "Could not decode $uri",
                    )
                }
                IndexOutcome.Skipped
            } else {
                when (
                    val result = traceIndexStage(IndexTraceStage.OCR) {
                        recognitionEngine.recognize(decodedBitmap)
                    }
                ) {
                    is OcrResult.Success -> {
                        val initialClassification = traceIndexStage(IndexTraceStage.CLASSIFY) {
                            if (entity.categorySource == CategorySource.MANUAL) {
                                classifier.classifyAsManual(result.text, entity.category)
                            } else {
                                classifier.classify(result.text, rules)
                            }
                        }.withVisualFallbackIfNeeded(result.text, decodedBitmap)

                        // Duplicate and blur signals are best-effort metadata. The
                        // analyzer owns only its small scaled copy, not decodedBitmap.
                        val quality = traceIndexStage(IndexTraceStage.QUALITY) {
                            imageAnalyzer.analyze(decodedBitmap)
                        }

                        val committed = if (
                            initialClassification.source == CategorySource.MANUAL
                        ) {
                            // MANUAL ownership never depends on a sorting-rule snapshot.
                            persistIndexResult(
                                entity = entity,
                                text = result.text,
                                classification = initialClassification,
                                quality = quality,
                                nowSeconds = nowSeconds,
                            )
                        } else {
                            // Every non-manual final commit participates in the rule
                            // lock. The unchanged fast path only takes the uncontended
                            // mutex and performs no DataStore read. If generation moved
                            // while OCR/quality work ran, re-read and reclassify under
                            // the lock before Room sees automatic, UNSORTED, visual, or
                            // USER_RULE ownership from an old snapshot.
                            ruleMutationCoordinator.withRuleLock {
                                val finalClassification =
                                    if (ruleMutationCoordinator.generation() == ruleGeneration) {
                                        initialClassification
                                    } else {
                                        val latestRules = ruleStore.current().map(::toUserRule)
                                        traceIndexStage(IndexTraceStage.CLASSIFY) {
                                            classifier.classify(result.text, latestRules)
                                        }.withVisualFallbackIfNeeded(result.text, decodedBitmap)
                                    }

                                persistIndexResult(
                                    entity = entity,
                                    text = result.text,
                                    classification = finalClassification,
                                    quality = quality,
                                    nowSeconds = nowSeconds,
                                )
                            }
                        }

                        if (committed) {
                            // Empty recognised text is still a successful read. The
                            // INDEXED state plus empty text records that without
                            // presenting a normal photo as an error in diagnostics.
                            IndexOutcome.Indexed
                        } else {
                            // Deletion or reactivation won after this work was claimed.
                            // The guarded Room transaction discarded the stale result.
                            IndexOutcome.Stale
                        }
                    }

                    is OcrResult.Failure -> persistFailure(
                        entity = entity,
                        failure = result,
                        nowSeconds = nowSeconds,
                    )
                }
            }
        } catch (error: FileNotFoundException) {
            traceIndexStage(IndexTraceStage.DB_WRITE) {
                markGone(entity.id, nowSeconds)
            }
            IndexOutcome.Gone
        } catch (error: SecurityException) {
            traceIndexStage(IndexTraceStage.DB_WRITE) {
                dao.setLastError(
                    entity.id,
                    error.message ?: OcrFailure.PERMISSION_DENIED.name,
                )
                dao.requeue(entity.id)
            }
            IndexOutcome.AccessLost
        } catch (error: CancellationException) {
            // Cancellation is not a failed attempt. Return this process's active
            // claim to the queue, then propagate the original cancellation.
            requeueAfterUnexpectedExit(entity.id)
            throw error
        } catch (error: Throwable) {
            // An unmodelled exception must not strand this process's claim forever.
            // requeue() is state-guarded, so it cannot overwrite a committed result.
            requeueAfterUnexpectedExit(entity.id)
            throw error
        } finally {
            bitmap?.takeIf { !it.isRecycled }?.recycle()
        }
    }

    /**
     * Applies visual fallback only to genuinely unowned, text-light results.
     * A manually chosen NOT_SORTED row remains MANUAL and is never replaced.
     */
    private suspend fun Classification.withVisualFallbackIfNeeded(
        text: String,
        bitmap: Bitmap,
    ): Classification {
        if (source != CategorySource.UNSORTED ||
            text.trim().length >= VISUAL_FALLBACK_MAX_CHARS
        ) {
            return this
        }

        val visual = traceIndexStage(IndexTraceStage.VISUAL_LABEL) {
            VisualCategories.decide(imageLabelEngine.label(bitmap))
        } ?: return this

        return copy(
            category = visual.category,
            // Product is no greater than either input and remains a conservative,
            // bounded decision-strength signal rather than a probability claim.
            confidence = (visual.winnerScore * visual.margin).coerceIn(0.0, 1.0),
            source = CategorySource.AUTOMATIC_VISUAL,
            rawScore = visual.winnerScore,
            runnerUpScore = visual.runnerUpScore,
            scoreMargin = visual.margin,
            matchedRuleId = null,
        )
    }

    private suspend fun persistIndexResult(
        entity: ScreenshotEntity,
        text: String,
        classification: Classification,
        quality: ImageQualityResult?,
        nowSeconds: Long,
    ) = traceIndexStage(IndexTraceStage.DB_WRITE) {
        dao.saveIndexResult(
            screenshotId = entity.id,
            text = text,
            category = classification.category,
            confidence = classification.confidence.toFloat(),
            categorySource = classification.source,
            categoryScore = classification.rawScore.toFloat(),
            categoryMargin = classification.scoreMargin.toFloat(),
            matchedRuleId = classification.matchedRuleId,
            classifierVersion = classification.classifierVersion,
            primaryValue = classification.primaryValue,
            primaryAction = classification.primaryAction,
            perceptualHash = quality?.perceptualHash,
            blurScore = quality?.blurVariance?.toFloat(),
            indexedAt = nowSeconds,
        )
    }

    private fun toUserRule(rule: StoredRule) = UserRule(
        id = rule.id,
        keyword = rule.keyword,
        category = rule.category,
        enabled = rule.enabled,
    )

    private suspend fun markGone(screenshotId: Long, nowSeconds: Long) {
        reminderStateCoordinator.withLock {
            reminderScheduler.cancelVisibleNotificationsBeforeStateChange(listOf(screenshotId))
            dao.softDelete(listOf(screenshotId), nowSeconds)
        }
        withContext(NonCancellable) {
            reminderScheduler.cancelWorkForDeletedScreenshots(listOf(screenshotId))
        }
    }

    private suspend fun persistFailure(
        entity: ScreenshotEntity,
        failure: OcrResult.Failure,
        nowSeconds: Long,
    ): IndexOutcome = traceIndexStage(IndexTraceStage.DB_WRITE) {
        val detail = failure.detail ?: failure.cause?.message ?: failure.reason.name

        when (failure.reason) {
            OcrFailure.FILE_MISSING -> {
                markGone(entity.id, nowSeconds)
                IndexOutcome.Gone
            }

            OcrFailure.PERMISSION_DENIED -> {
                // Access loss is not the item's fault and consumes no retry attempt.
                // Put the active claim back in the queue.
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

    private suspend fun requeueAfterUnexpectedExit(id: Long) {
        withContext(NonCancellable) {
            runCatching {
                traceIndexStage(IndexTraceStage.DB_WRITE) {
                    dao.requeue(id)
                }
            }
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

    /** The claimed row was deleted, hidden, or reactivated before its result committed. */
    Stale,

    /** Unreadable image; will not be retried. */
    Skipped,

    /** Transient failure; eligible for another attempt later. */
    Retryable,

    /** Underlying file no longer exists. */
    Gone,

    /** Media access disappeared; callers should stop the batch immediately. */
    AccessLost,
}
