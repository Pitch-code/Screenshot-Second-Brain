package com.shelfie.core.ocr

import android.graphics.Bitmap
import com.shelfie.core.model.ImageLabelEvidence

/**
 * Labels the visual content of a caller-owned [Bitmap].
 *
 * Implementations must neither decode nor recycle the bitmap. This fallback runs
 * only for the small slice of screenshots that OCR leaves text-light, and it reuses
 * the indexing pipeline's decode.
 */
interface ImageLabelEngine {
    /** Detected model evidence, highest-confidence first. Empty on any failure. */
    suspend fun label(bitmap: Bitmap): List<ImageLabelEvidence>
}
