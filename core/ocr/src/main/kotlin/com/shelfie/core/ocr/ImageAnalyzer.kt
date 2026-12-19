package com.shelfie.core.ocr

import android.graphics.Bitmap
import com.shelfie.core.classify.ImageQuality
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** Perceptual hash and sharpness measure for one image. */
data class ImageQualityResult(
    val perceptualHash: String?,
    val blurVariance: Double,
) {
    val isBlurry: Boolean get() = ImageQuality.isBlurry(blurVariance)
}

/**
 * Computes duplicate and blur signals from a caller-owned bitmap.
 *
 * At most one approximately 64px scaled bitmap is created. The original belongs
 * to the indexing pipeline and is never recycled here; only a scaled copy created
 * by this analyzer is recycled. All the maths lives in `:core:classify` as pure
 * functions.
 */
@Singleton
class ImageAnalyzer @Inject constructor() {

    suspend fun analyze(bitmap: Bitmap): ImageQualityResult? = withContext(Dispatchers.Default) {
        var analysisBitmap: Bitmap? = null
        try {
            val workingBitmap = bitmap.forAnalysis()
            analysisBitmap = workingBitmap

            val width = workingBitmap.width
            val height = workingBitmap.height
            if (width <= 0 || height <= 0) return@withContext null

            val grey = workingBitmap.toGreyscale(width, height)

            ImageQualityResult(
                perceptualHash = ImageQuality.differenceHash(grey, width, height),
                blurVariance = ImageQuality.laplacianVariance(grey, width, height),
            )
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Quality signals are a bonus; failing to compute them must never
            // prevent a screenshot from being indexed and searchable.
            null
        } catch (_: OutOfMemoryError) {
            null
        } finally {
            analysisBitmap
                ?.takeIf { it !== bitmap && !it.isRecycled }
                ?.recycle()
        }
    }

    /**
     * Mirrors the old decoder's power-of-two analysis dimensions (longest edge
     * 64..127px) so existing and newly computed perceptual hashes remain comparable.
     */
    private fun Bitmap.forAnalysis(): Bitmap {
        val sampleSize = BitmapDecoder.calculateInSampleSize(
            width = width,
            height = height,
            targetLongestEdge = BitmapDecoder.ANALYSIS_EDGE,
        )
        if (sampleSize <= 1) return this

        val targetWidth = (width / sampleSize).coerceAtLeast(1)
        val targetHeight = (height / sampleSize).coerceAtLeast(1)
        // BitmapFactory's inSampleSize path is a sampling operation rather than a
        // smoothing pass, so false best matches the historical hash behavior.
        return Bitmap.createScaledBitmap(this, targetWidth, targetHeight, false)
    }

    /** Luminance conversion using the standard perceptual weights. */
    private fun Bitmap.toGreyscale(width: Int, height: Int): IntArray {
        val pixels = IntArray(width * height)
        getPixels(pixels, 0, width, 0, 0, width, height)

        for (index in pixels.indices) {
            val pixel = pixels[index]
            val red = (pixel shr 16) and 0xFF
            val green = (pixel shr 8) and 0xFF
            val blue = pixel and 0xFF
            pixels[index] = ((red * 299 + green * 587 + blue * 114) / 1000).coerceIn(0, 255)
        }
        return pixels
    }
}
