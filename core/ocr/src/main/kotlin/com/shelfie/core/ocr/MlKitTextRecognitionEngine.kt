package com.shelfie.core.ocr

import android.graphics.Bitmap
import android.net.Uri
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.FileNotFoundException
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * On-device text recognition via ML Kit's bundled recognisers.
 *
 * Two bundled models are available: Latin, and Devanagari for Hindi and Marathi
 * screenshots the Latin model returns nothing for. Both ship inside the APK, so
 * recognition still needs no network and no Play Services download.
 *
 * **Latin runs on every image; Devanagari runs only when Latin comes back sparse.**
 * Running both models on every screenshot doubled the cost of the entire backlog,
 * and Google's own guidance is that two recognisers are a performance cost rather
 * than something to parallelise. The overwhelming majority of screenshots are Latin
 * text, where the second model only reconfirms what the first already read. A sparse
 * Latin result is the signature of a Devanagari-dominant image, so that — and only
 * that — is where the second pass earns its cost. See [recognizeMerged].
 *
 * Three deliberate constraints:
 *
 *  - **One image in flight at a time.** Parallel recognition looks faster in a
 *    benchmark and then OOMs a 3GB device, because each in-flight bitmap holds
 *    several megabytes.
 *  - **A hard timeout per image.** Combined with the single permit above, a task
 *    whose callback never fires would otherwise hold the permit forever and
 *    silently freeze the entire indexing pipeline. The timeout guarantees the
 *    permit is always released.
 *  - **Bitmaps are always recycled**, including on the failure path.
 *
 * Uses the bundled model, so nothing is downloaded and no network permission is
 * required.
 */
@Singleton
class MlKitTextRecognitionEngine @Inject constructor(
    private val bitmapDecoder: BitmapDecoder,
) : TextRecognitionEngine {

    private val latinRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private val devanagariRecognizer by lazy {
        TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
    }

    /** Bounds concurrent recognition to a single image. */
    private val permit = Semaphore(permits = 1)

    override suspend fun recognize(uri: Uri): OcrResult = permit.withPermit {
        var bitmap: Bitmap? = null
        try {
            bitmap = withContext(Dispatchers.IO) {
                bitmapDecoder.decodeDownsampled(uri)
            } ?: return@withPermit OcrResult.Failure(
                reason = OcrFailure.DECODE_FAILED,
                detail = "Could not decode $uri",
            )

            if (bitmap.width <= 0 || bitmap.height <= 0) {
                return@withPermit OcrResult.Failure(
                    reason = OcrFailure.UNSUPPORTED,
                    detail = "Zero-sized bitmap",
                )
            }

            // The first call also loads the model, so allow extra headroom.
            withTimeout(RECOGNITION_TIMEOUT_MILLIS) {
                recognizeBitmap(bitmap)
            }
        } catch (e: TimeoutCancellationException) {
            OcrResult.Failure(
                reason = OcrFailure.RECOGNITION_FAILED,
                cause = e,
                detail = "Timed out after ${RECOGNITION_TIMEOUT_MILLIS}ms",
            )
        } catch (e: CancellationException) {
            // Cancellation is not a failure, and must not be reported as one.
            //
            // CancellationException is an Exception, so the generic catch below
            // used to swallow it: navigating away mid-recognition marked the
            // screenshot FAILED *and consumed a retry attempt*. Three interruptions
            // and a perfectly readable screenshot became permanently ineligible for
            // indexing, with "JobCancellationException: Job was cancelled" as the
            // only trace. Rethrowing also restores structured concurrency, which
            // requires cancellation to propagate. ScreenshotIndexer returns its
            // active claim to PENDING without consuming an attempt; coordinator
            // batches normally avoid lifecycle cancellation mid-item altogether.
            //
            // Ordered after TimeoutCancellationException on purpose: a timeout *is*
            // a genuine failure, and it is a subclass of this.
            throw e
        } catch (e: FileNotFoundException) {
            // The user deleted the file elsewhere; the MediaStore row is stale.
            OcrResult.Failure(OcrFailure.FILE_MISSING, e, e.message)
        } catch (e: SecurityException) {
            // Permission revoked mid-session. Never cache the granted state.
            OcrResult.Failure(OcrFailure.PERMISSION_DENIED, e, e.message)
        } catch (e: OutOfMemoryError) {
            OcrResult.Failure(OcrFailure.DECODE_FAILED, e, "Out of memory")
        } catch (e: Exception) {
            OcrResult.Failure(
                reason = OcrFailure.RECOGNITION_FAILED,
                cause = e,
                // Class name included because ML Kit's own messages are often
                // empty, and without this the failure is undiagnosable.
                detail = "${e.javaClass.simpleName}: ${e.message} @ " + e.stackTrace.take(4).joinToString(" | ") { "${it.className}.${it.methodName}:${it.lineNumber}" },
            )
        } finally {
            bitmap?.recycle()
        }
    }

    /**
     * Reads the text in the bitmap, retrying at other orientations when the upright
     * pass finds almost nothing.
     *
     * ML Kit assumes roughly upright text and returns little or nothing from a
     * screenshot whose text runs sideways — landscape captures, and photographed
     * notes held at 90°, were indexing as blank. When the upright pass yields barely
     * any text the image is re-read at 90/180/270 and the orientation that reads the
     * most text wins. Rotation is expressed through [InputImage]'s rotationDegrees, so
     * no extra bitmap is allocated.
     *
     * Gated on the upright pass finding almost nothing, so an ordinary screenshot pays
     * for exactly one pass; only images that would otherwise index empty pay for the
     * extra rotations.
     */
    private suspend fun recognizeBitmap(bitmap: Bitmap): OcrResult {
        val upright = recognizeMerged(bitmap, rotationDegrees = 0, imageHeight = bitmap.height)
        if (upright !is OcrResult.Success) return upright
        if (upright.text.trim().length >= MIN_UPRIGHT_CHARS) return upright

        // Barely any text upright — probe the other three orientations and keep the
        // one that reads the most. The Latin recogniser alone is used here: this is
        // the rare "found nothing" path, and running both models at every rotation
        // would multiply its cost for a vanishing gain on rotated Devanagari.
        var best: OcrResult.Success = upright
        for (degrees in intArrayOf(90, 180, 270)) {
            // A quarter turn swaps width and height, which the reading-order pass
            // needs to band lines correctly.
            val rotatedHeight = if (degrees == 90 || degrees == 270) bitmap.width else bitmap.height
            val candidate = await(latinRecognizer, InputImage.fromBitmap(bitmap, degrees), rotatedHeight)
            if (candidate is OcrResult.Success &&
                candidate.text.trim().length > best.text.trim().length
            ) {
                best = candidate
            }
        }
        return best
    }

    /**
     * One orientation, read by Latin and — only when needed — Devanagari, then merged.
     *
     * Latin always runs. Devanagari is a second full OCR pass that doubles the cost
     * of the image, so it is skipped whenever the Latin pass already returned a
     * substantial amount of text: such a screenshot is Latin-dominant and the second
     * model would only reconfirm it. It runs only when Latin came back under
     * [DEVANAGARI_SKIP_ABOVE_CHARS] characters — the signature of a Hindi/Marathi
     * screenshot the Latin model cannot read — so Devanagari-dominant images are
     * still captured in full.
     *
     * The one thing this trades away: a little Devanagari text embedded in an
     * otherwise text-heavy Latin screenshot is no longer picked up. That is a rare
     * case, the English content is still fully indexed, and it buys roughly half the
     * recognition time back across the whole library. The threshold is the single
     * knob if that balance ever needs shifting.
     *
     * A hard failure of the Latin pass is surfaced as-is so the row is retried, but a
     * failure of the Devanagari pass is tolerated — the Latin text alone is still
     * useful, and failing the whole image because the secondary pass hiccuped would
     * needlessly lose it.
     */
    private suspend fun recognizeMerged(
        bitmap: Bitmap,
        rotationDegrees: Int,
        imageHeight: Int,
    ): OcrResult {
        val image = InputImage.fromBitmap(bitmap, rotationDegrees)

        val latin = await(latinRecognizer, image, imageHeight)
        if (latin !is OcrResult.Success) return latin

        // Latin-dominant: the second model is pure cost here. Skip it.
        if (latin.text.trim().length >= DEVANAGARI_SKIP_ABOVE_CHARS) return latin

        return when (val deva = await(devanagariRecognizer, image, imageHeight)) {
            is OcrResult.Success -> OcrResult.Success(
                text = ScriptMerge.merge(latin.text, deva.text),
                blockCount = latin.blockCount + deva.blockCount,
            )
            is OcrResult.Failure -> latin
        }
    }

    private suspend fun await(
        recognizer: TextRecognizer,
        image: InputImage,
        imageHeight: Int,
    ): OcrResult =
        suspendCancellableCoroutine { continuation ->
            recognizer.process(image)
                .addOnSuccessListener { visionText ->
                    continuation.resumeIfActive(
                        OcrResult.Success(
                            text = visionText.inReadingOrder(imageHeight),
                            blockCount = visionText.textBlocks.size,
                        ),
                    )
                }
                .addOnFailureListener { error ->
                    continuation.resumeIfActive(
                        OcrResult.Failure(
                            reason = OcrFailure.RECOGNITION_FAILED,
                            cause = error,
                            detail = "ML Kit: ${error.javaClass.simpleName}: ${error.message}",
                        ),
                    )
                }
                .addOnCanceledListener {
                    continuation.resumeIfActive(
                        OcrResult.Failure(
                            reason = OcrFailure.RECOGNITION_FAILED,
                            detail = "ML Kit cancelled the task",
                        ),
                    )
                }
        }

    private fun CancellableContinuation<OcrResult>.resumeIfActive(result: OcrResult) {
        if (isActive) resume(result)
    }

    /**
     * Recognised text, re-sorted into reading order by position on screen.
     *
     * Falls back to ML Kit's own concatenation if *any* line came back without a
     * bounding box. Boxes are nullable in the API, and a partially positioned result
     * cannot be sorted without silently dropping the unpositioned lines — losing
     * real text is a worse outcome than presenting it in a poor order, since text
     * that is absent from the index can never be searched for.
     */
    private fun Text.inReadingOrder(imageHeight: Int): String {
        val lines = textBlocks.flatMap { it.lines }
        if (lines.isEmpty()) return text

        val fragments = lines.map { line ->
            val box = line.boundingBox ?: return text
            TextFragment(
                text = line.text,
                left = box.left,
                top = box.top,
                right = box.right,
                bottom = box.bottom,
            )
        }

        return ReadingOrder.arrange(fragments, imageHeight)
    }

    private companion object {
        /**
         * Generous, because the first use of each recogniser also initialises its
         * model, which can take several seconds on a slow device, and the orientation
         * probe can run up to five passes for one image. The point is only to
         * guarantee the permit is eventually released; everything runs in this budget.
         */
        const val RECOGNITION_TIMEOUT_MILLIS = 60_000L

        /**
         * Below this many characters the upright pass counts as "found nothing", and
         * the other orientations are tried. Small, so an ordinary screenshot with only
         * a little text is never re-read, but above the handful of stray glyphs a
         * truly sideways image tends to emit upright.
         */
        const val MIN_UPRIGHT_CHARS = 16

        /**
         * At or above this many characters from the Latin pass, the screenshot is
         * treated as Latin-dominant and the Devanagari pass is skipped.
         *
         * Chosen low enough that the text-bearing screenshots that make up most of a
         * library — chats, articles, product pages, search results, maps with place
         * names and prices — clear it easily and pay for only one model, yet high
         * enough that a Hindi/Marathi screenshot, where the Latin model returns only a
         * few stray glyphs, still falls through to Devanagari. The single knob for the
         * speed-versus-Devanagari-coverage balance.
         */
        const val DEVANAGARI_SKIP_ABOVE_CHARS = 40
    }
}
