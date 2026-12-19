package com.shelfie.core.ocr

import android.graphics.Bitmap

/**
 * Reads text from a caller-owned [Bitmap].
 *
 * Implementations must neither decode nor recycle the bitmap. Keeping ownership
 * with the indexing pipeline lets OCR, visual labelling, and quality analysis all
 * reuse the same pixels.
 *
 * An interface so the pipeline can be tested without ML Kit, and so a different
 * recogniser can be dropped in later without touching callers.
 */
interface TextRecognitionEngine {
    suspend fun recognize(bitmap: Bitmap): OcrResult
}
