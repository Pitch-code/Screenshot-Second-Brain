package com.shelfie.core.ocr

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.shelfie.core.model.ImageLabelEvidence
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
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
 * one image at a time, and the permit/bitmap lease stays held until ML Kit's Task
 * completion callback fires. The input bitmap remains owned by the caller; this
 * engine neither decodes nor recycles it.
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

    override suspend fun label(bitmap: Bitmap): List<ImageLabelEvidence> = permit.withPermit {
        withContext(NonCancellable) {
            try {
                if (bitmap.width <= 0 || bitmap.height <= 0) return@withContext emptyList()
                labelBitmap(bitmap)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Model failures and OOM must not fail an otherwise valid result.
                emptyList()
            }
        }
    }

    private suspend fun labelBitmap(bitmap: Bitmap): List<ImageLabelEvidence> =
        suspendCancellableCoroutine { continuation ->
            val image = InputImage.fromBitmap(bitmap, 0)
            labeler.process(image)
                .addOnSuccessListener(callbackExecutor) { labels ->
                    val result = try {
                        labels
                            .map { label ->
                                ImageLabelEvidence(
                                    text = label.text,
                                    index = label.index,
                                    confidence = label.confidence,
                                )
                            }
                            // Do not depend on the callback's undocumented order.
                            .sortedWith(
                                compareByDescending<ImageLabelEvidence> { it.confidence }
                                    .thenBy { it.index },
                            )
                    } catch (_: Throwable) {
                        // Visual labels are optional, but the coroutine bridge must
                        // always complete so the shared bitmap lease is released.
                        emptyList()
                    }
                    if (continuation.isActive) continuation.resume(result)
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
    }
}
