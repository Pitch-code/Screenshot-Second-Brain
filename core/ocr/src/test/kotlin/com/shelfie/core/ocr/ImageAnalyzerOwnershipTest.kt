package com.shelfie.core.ocr

import android.graphics.Bitmap
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Locks down the caller-owned bitmap contract shared by the indexing stages. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageAnalyzerOwnershipTest {

    @Test
    fun `analysis never recycles the caller bitmap`() = runTest {
        val original = Bitmap.createBitmap(256, 128, Bitmap.Config.ARGB_8888)
        try {
            original.eraseColor(0xFF336699.toInt())

            val result = ImageAnalyzer().analyze(original)

            assertThat(result).isNotNull()
            assertThat(original.isRecycled).isFalse()
            assertThat(original.width).isEqualTo(256)
            assertThat(original.height).isEqualTo(128)
        } finally {
            if (!original.isRecycled) original.recycle()
        }
    }

    @Test
    fun `analysis keeps ownership with caller when no scaled copy is needed`() = runTest {
        val original = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888)
        try {
            val result = ImageAnalyzer().analyze(original)

            assertThat(result).isNotNull()
            assertThat(original.isRecycled).isFalse()
        } finally {
            if (!original.isRecycled) original.recycle()
        }
    }
}
