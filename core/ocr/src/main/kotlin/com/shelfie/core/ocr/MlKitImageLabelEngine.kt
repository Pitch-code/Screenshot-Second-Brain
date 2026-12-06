package com.shelfie.core.ocr

import android.graphics.Bitmap
import android.net.Uri
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * On-device image labelling via ML Kit's bundled default model (400+ labels).
 *
 * Bundled, so it ships in the APK and needs no network or Play Services download —
 * the same no-internet guarantee the text recogniser keeps.
 *
 * Runs only as a visual fallback for text-light screenshots, so it reuses the OCR
 * engine's discipline: one image in flight at a time, a hard timeout, and the
 * bitmap always recycled. Any failure returns an empty list — a label miss must
 * never fail the index, since the screenshot is already classified by then.
 */
@Singleton
class MlKitImageLabelEngine @Inject constructor(
    private val bitmapDecoder: BitmapDecoder,
) : ImageLabelEngine {

    private val labeler by lazy {
        ImageLabeling.getClient(
            ImageLabelerOptions.Builder()
                .setConfidenceThreshold(CONFIDENCE_THRESHOLD)
                .build(),
        )
    }

    /** Bounds concurrent labelling to a single image, like the OCR engine. */
    private val permit = Semaphore(permits = 1)

    override suspend fun label(uri: Uri): List<String> = permit.withPermit {
        var bitmap: Bitmap? = null
        try {
            bitmap = withContext(Dispatchers.IO) { bitmapDecoder.decodeDownsampled(uri) }
                ?: return@withPermit emptyList()
            if (bitmap.width <= 0 || bitmap.height <= 0) return@withPermit emptyList()
            withTimeout(LABEL_TIMEOUT_MILLIS) { labelBitmap(bitmap) }
        } catch (e: CancellationException) {
            // Navigating away is not a failure; let it propagate.
            throw e
        } catch (e: Throwable) {
            // Decode, model, timeout or OOM — none should fail the index.
            emptyList()
        } finally {
            bitmap?.recycle()
        }
    }

    private suspend fun labelBitmap(bitmap: Bitmap): List<String> =
        suspendCancellableCoroutine { continuation ->
            val image = InputImage.fromBitmap(bitmap, 0)
            labeler.process(image)
                .addOnSuccessListener { labels ->
                    if (continuation.isActive) continuation.resume(labels.map { it.text })
                }
                .addOnFailureListener { if (continuation.isActive) continuation.resume(emptyList()) }
                .addOnCanceledListener { if (continuation.isActive) continuation.resume(emptyList()) }
        }

    private companion object {
        /** Only reasonably sure labels, so a weak guess never overrides "Not sorted". */
        const val CONFIDENCE_THRESHOLD = 0.6f
        const val LABEL_TIMEOUT_MILLIS = 15_000L
    }
}
