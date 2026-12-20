package com.shelfie.core.ocr

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import javax.inject.Inject
import javax.inject.Singleton

data class ImageInfo(
    val width: Int,
    val height: Int,
    val mimeType: String?,
)

/**
 * Memory-safe image decoding.
 *
 * This class is the difference between an app that works on a 3GB phone and one
 * that crashes on it. A 1440p screenshot decoded at ARGB_8888 is roughly 11MB;
 * a handful in flight will OOM a budget device. So:
 *
 *  1. Use trusted source dimensions when available; otherwise read bounds only.
 *  2. Downsample during decode via inSampleSize.
 *  3. Use RGB_565, halving bytes per pixel. OCR does not need alpha.
 *  4. Transfer bitmap ownership to the caller, which recycles it after use.
 */
@Singleton
class BitmapDecoder @Inject constructor(
    private val contentResolver: ContentResolver,
) {

    /**
     * Decodes [uri] downsampled so its longest edge is near [TARGET_LONGEST_EDGE].
     *
     * [trustedDimensions] avoids a bounds-only stream open when the dimensions are
     * known to describe the exact bytes at [uri]. Invalid dimensions fall back to
     * reading the image bounds. Callers must not pass original dimensions for a URI
     * that points at a downscaled copy.
     *
     * Returns null when present bytes cannot be decoded. A missing file throws
     * [FileNotFoundException] so indexing can remove its row and reminder instead of
     * misclassifying permanent absence as an unsupported image. The caller owns the
     * returned bitmap and must [Bitmap.recycle] it after every consumer has finished.
     */
    fun decodeDownsampled(
        uri: Uri,
        trustedDimensions: Pair<Int, Int>? = null,
    ): Bitmap? {
        val (width, height) = trustedDimensions
            ?.takeIf { (trustedWidth, trustedHeight) ->
                trustedWidth > 0 && trustedHeight > 0
            }
            ?: readImageInfo(uri, throwIfMissing = true)
                ?.let { it.width to it.height }
            ?: return null

        val options = BitmapFactory.Options().apply {
            inSampleSize = Companion.calculateInSampleSize(width, height)
            // OCR is greyscale-insensitive and needs no alpha channel.
            inPreferredConfig = Bitmap.Config.RGB_565
        }

        return decodeWith(uri, options)
    }

    /**
     * Opens [uri] for reading, whether it is a content URI or a plain file.
     *
     * Both forms genuinely occur. MediaStore screenshots arrive as `content://`,
     * but picker-imported ones are stored as a bare private filesystem path — see
     * `PickerImporter`, which writes `PickerOriginalStore`'s exact-copy path into
     * the row so the tile survives the picker grant expiring. Parsed back, that path
     * yields a Uri with **no scheme at all**.
     *
     * `ContentResolver.openInputStream` rejects a schemeless Uri with
     * FileNotFoundException ("no content provider"), which this class caught and
     * reported as an undecodable image. Coil, meanwhile, treats a schemeless Uri
     * as a file path — so the picked screenshot rendered perfectly on the shelf
     * and was permanently unreadable to OCR. Every Limited Mode import failed
     * with "Could not decode /data/user/0/...".
     *
     * Fixed here rather than by rewriting the stored value, because a migration
     * would be needed for rows that already exist and this method would still be
     * wrong for the next caller that passes a file path.
     */
    private fun openStream(uri: Uri): InputStream? {
        val scheme = uri.scheme

        if (scheme != null && scheme != ContentResolver.SCHEME_FILE) {
            return contentResolver.openInputStream(uri)
        }

        // For a schemeless Uri the original string *is* the path, and toString()
        // returns it intact. uri.path would silently truncate at a '#' or '?',
        // which is a legal character in a filename.
        val path = if (scheme == null) uri.toString() else uri.path ?: return null

        // Missing files propagate to indexing, which removes their rows and reminders.
        return File(path).inputStream()
    }

    /**
     * Runs a real (pixel-producing) decode. Unlike [readBounds], a null result
     * here genuinely means failure, so the stream's result is the return value.
     */
    private fun decodeWith(uri: Uri, options: BitmapFactory.Options): Bitmap? =
        try {
            openStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, options)
            }
        } catch (e: FileNotFoundException) {
            throw e
        } catch (e: IOException) {
            null
        } catch (e: OutOfMemoryError) {
            // A single oversized image must not take down the whole indexing run.
            null
        }

    /**
     * Reads dimensions without allocating pixel memory.
     *
     * Note on the deliberate shape of this function: with
     * [BitmapFactory.Options.inJustDecodeBounds] set, [BitmapFactory.decodeStream]
     * returns null *on success* — the dimensions come back on [options], not as a
     * bitmap. So the null check must be on the stream, never on the decode result.
     * Collapsing this into `openStream(uri)?.use { decodeStream(...) } ?: return null`
     * looks tidier and fails 100% of the time.
     */
    fun readBounds(uri: Uri): Pair<Int, Int>? =
        readImageInfo(uri)?.let { it.width to it.height }

    /** Reads dimensions and the decoder-confirmed MIME type without allocating pixels. */
    fun readImageInfo(uri: Uri): ImageInfo? =
        readImageInfo(uri, throwIfMissing = false)

    private fun readImageInfo(uri: Uri, throwIfMissing: Boolean): ImageInfo? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }

        val stream = try {
            openStream(uri)
        } catch (error: FileNotFoundException) {
            if (throwIfMissing) throw error
            null
        } catch (_: IOException) {
            null
        } ?: return null

        stream.use { BitmapFactory.decodeStream(it, null, options) }

        return if (options.outWidth > 0 && options.outHeight > 0) {
            ImageInfo(
                width = options.outWidth,
                height = options.outHeight,
                mimeType = options.outMimeType?.takeIf { it.startsWith("image/") },
            )
        } else {
            null
        }
    }

    internal companion object {
        /**
         * Below roughly 1000px, recognition accuracy on small UI text drops off.
         * Above roughly 2000px, the extra memory buys nothing. 1440 sits in the
         * middle and matches the native height of most phone screenshots.
         */
        const val TARGET_LONGEST_EDGE = 1440

        /** Analysis grid size for hashing and blur measurement. */
        const val ANALYSIS_EDGE = 64

        /**
         * Largest power-of-two subsample that keeps the longest edge at or above
         * [TARGET_LONGEST_EDGE].
         *
         * Powers of two because BitmapFactory rounds down to one anyway, so
         * being explicit keeps the result predictable.
         *
         * Kept as a pure companion function with no Android dependencies so the
         * memory-safety maths is unit-testable on the JVM.
         */
        internal fun calculateInSampleSize(
            width: Int,
            height: Int,
            targetLongestEdge: Int = TARGET_LONGEST_EDGE,
        ): Int {
            var sampleSize = 1
            var longest = maxOf(width, height)

            // Halve while the next halving would still leave enough resolution
            // for the requested target.
            while (longest / 2 >= targetLongestEdge) {
                longest /= 2
                sampleSize *= 2
            }
            return sampleSize
        }
    }
}
