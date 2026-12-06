package com.shelfie.core.ocr

import android.net.Uri

/**
 * Labels the visual content of an image — "Dog", "Car", "Food", "Mountain".
 *
 * A fallback for screenshots with little or no text, so actual pictures (saved
 * photos, memes-without-caption, a snap of a car) can still be sorted when there
 * are no words to read. Kept separate from [TextRecognitionEngine] because it runs
 * a different model and only on the small slice of screenshots that OCR left empty.
 */
interface ImageLabelEngine {
    /** Detected labels, highest-confidence first. Empty on any failure. */
    suspend fun label(uri: Uri): List<String>
}
