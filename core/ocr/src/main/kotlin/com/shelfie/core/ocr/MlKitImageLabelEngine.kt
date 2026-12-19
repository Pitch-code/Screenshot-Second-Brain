package com.shelfie.core.ocr

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * On-device image labelling via ML Kit's bundled default model (400+ labels).
 *
 * Bundled, so it ships in the APK and needs no network or Play Services download,
 * preserving the app's no-internet guarantee.
 *
 * Runs only as a visual fallback for text-light screenshots. Calls are bounded to
 * one image at a time and have a hard timeout. The input bitmap remains owned by
 * the caller; this engine neither decodes nor recycles it.
 */
@Singleton
class MlKitImageLabelEngine @Inject constructor() : ImageLabelEngine {

    private val labeler by lazy {
        ImageLabeling.getClient(
            ImageLabelerOptions.Builder()
                .setConfidenceThreshold(CONFIDENCE_THRESHOLD)
                .build(),
        )
    }

    /** Bounds concurrent labelling to a single image, like the OCR engine. */
    private val permit = Semaphore(permits = 1)

    /** ML Kit listeners otherwise default to the main thread. */
    private val callbackExecutor = Dispatchers.Default.asExecutor()

    override suspend fun label(bitmap: Bitmap): List<String> = permit.withPermit {
        try {
            if (bitmap.width <= 0 || bitmap.height <= 0) return@withPermit emptyList()
            withTimeout(LABEL_TIMEOUT_MILLIS) { labelBitmap(bitmap) }
        } catch (_: TimeoutCancellationException) {
            // Visual labels are optional; a slow labeler must not cancel OCR success.
            emptyList()
        } catch (e: CancellationException) {
            // Caller cancellation still propagates through structured concurrency.
            throw e
        } catch (_: Throwable) {
            // Model failures and OOM must not fail an otherwise valid index result.
            emptyList()
        }
    }

    private suspend fun labelBitmap(bitmap: Bitmap): List<String> =
        suspendCancellableCoroutine { continuation ->
            val image = InputImage.fromBitmap(bitmap, 0)
            labeler.process(image)
                .addOnSuccessListener(callbackExecutor) { labels ->
                    if (continuation.isActive) continuation.resume(labels.map { it.text })
                }
                .addOnFailureListener(callbackExecutor) {
                    if (continuation.isActive) continuation.resume(emptyList())
                }
                .addOnCanceledListener(callbackExecutor) {
                    if (continuation.isActive) continuation.resume(emptyList())
                }
        }

    private companion object {
        /** Only reasonably sure labels, so a weak guess never overrides "Not sorted". */
        const val CONFIDENCE_THRESHOLD = 0.6f
        const val LABEL_TIMEOUT_MILLIS = 15_000L
    }
}
