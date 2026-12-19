package com.shelfie.core.ocr

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.core.net.toUri
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.classify.ImageQuality
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Existing cleanup hashes were produced from a direct BitmapFactory subsample.
 * The single-decode pipeline derives the same-size analysis bitmap from the OCR
 * bitmap instead. These fixtures lock the two paths within the product's existing
 * near-duplicate tolerance, so old and new rows remain comparable.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageHashCompatibilityTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `single-decode hash stays compatible for PNG JPEG and WebP`() = runTest {
        val formats = listOf(
            Format("fixture.png", Bitmap.CompressFormat.PNG, 100),
            Format("fixture.jpg", Bitmap.CompressFormat.JPEG, 84),
            Format("fixture.webp", Bitmap.CompressFormat.WEBP_LOSSY, 84),
        )

        val decoder = BitmapDecoder(RuntimeEnvironment.getApplication().contentResolver)
        val analyzer = ImageAnalyzer()

        formats.forEach { format ->
            val file = temporaryFolder.newFile(format.name)
            writeFixture(file, format)

            val oldBitmap = decodeLegacyAnalysis(file)
            val ocrBitmap = decoder.decodeDownsampled(file.toUri())
            assertThat(oldBitmap).isNotNull()
            assertThat(ocrBitmap).isNotNull()

            try {
                val oldHash = analyzer.analyze(oldBitmap!!)?.perceptualHash
                val newHash = analyzer.analyze(ocrBitmap!!)?.perceptualHash
                val distance = if (oldHash != null && newHash != null) {
                    ImageQuality.hammingDistance(oldHash, newHash)
                } else {
                    null
                }

                assertThat(oldHash).isNotNull()
                assertThat(newHash).isNotNull()
                assertThat(distance).isAtMost(ImageQuality.NEAR_DUPLICATE_DISTANCE)
            } finally {
                oldBitmap?.takeIf { !it.isRecycled }?.recycle()
                ocrBitmap?.takeIf { !it.isRecycled }?.recycle()
            }
        }
    }

    private fun writeFixture(file: File, format: Format) {
        val bitmap = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.rgb(246, 248, 252))

            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            paint.color = Color.rgb(18, 40, 72)
            paint.textSize = 58f
            canvas.drawText("Shelfie performance fixture", 56f, 130f, paint)

            paint.color = Color.rgb(38, 114, 220)
            repeat(12) { row ->
                val top = 210f + row * 154f
                canvas.drawRoundRect(48f, top, 1032f, top + 104f, 22f, 22f, paint)
                paint.color = if (row % 2 == 0) {
                    Color.rgb(36, 92, 170)
                } else {
                    Color.rgb(52, 146, 104)
                }
            }

            paint.color = Color.BLACK
            paint.strokeWidth = 7f
            repeat(9) { index ->
                canvas.drawLine(
                    60f,
                    2140f + index * 22f,
                    1020f - index * 54f,
                    2190f + index * 18f,
                    paint,
                )
            }

            file.outputStream().use { output ->
                check(bitmap.compress(format.format, format.quality, output))
            }
        } finally {
            bitmap.recycle()
        }
    }

    /** Recreates the pre-Phase-1B direct analysis decode. */
    private fun decodeLegacyAnalysis(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val options = BitmapFactory.Options().apply {
            inSampleSize = BitmapDecoder.calculateInSampleSize(
                bounds.outWidth,
                bounds.outHeight,
                BitmapDecoder.ANALYSIS_EDGE,
            )
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeFile(file.absolutePath, options)
    }

    private data class Format(
        val name: String,
        val format: Bitmap.CompressFormat,
        val quality: Int,
    )
}
