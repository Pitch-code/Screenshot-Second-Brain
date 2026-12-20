package com.shelfie.core.model

/**
 * One image label emitted by ML Kit's bundled model.
 *
 * This is model evidence only: [text] is a fixed label from the model taxonomy,
 * not text read from the user's image. Keeping the ML Kit index and confidence
 * lets pure classification code make an order-independent decision.
 */
data class ImageLabelEvidence(
    val text: String,
    val index: Int,
    val confidence: Float,
)
