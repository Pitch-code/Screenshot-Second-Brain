package com.shelfie.core.classify

import com.shelfie.core.model.CategorySource
import com.shelfie.core.model.ScreenshotAction
import com.shelfie.core.model.ScreenshotCategory

/** The complete result of classifying one screenshot's text. */
data class Classification(
    val category: ScreenshotCategory,
    /**
     * 0.0..1.0 score transform for automatic decisions, not a calibrated
     * probability. USER_RULE and MANUAL use 1.0 as an ownership marker.
     */
    val confidence: Double,
    /** The decision path that owns [category]. */
    val source: CategorySource,
    /** Raw winning score before the saturating confidence curve is applied. */
    val rawScore: Double,
    /** Raw score of the next-best category. */
    val runnerUpScore: Double,
    /** [rawScore] minus [runnerUpScore]. */
    val scoreMargin: Double,
    /**
     * The one value worth showing on the shelf tile. Null means the tile falls
     * back to the first line of recognised text.
     */
    val primaryValue: String?,
    /** The action offered directly on the tile. */
    val primaryAction: ScreenshotAction?,
    val entities: ExtractedEntities,
    /** Set when a [UserRule] decided this, so its rows can be requeued on removal. */
    val matchedRuleId: Long?,
    /** Revision of [ScreenshotClassifier] that produced this result. */
    val classifierVersion: Int,
) {
    companion object {
        val Unsorted = Classification(
            category = ScreenshotCategory.NOT_SORTED,
            confidence = 0.0,
            source = CategorySource.UNSORTED,
            rawScore = 0.0,
            runnerUpScore = 0.0,
            scoreMargin = 0.0,
            primaryValue = null,
            primaryAction = null,
            entities = ExtractedEntities.Empty,
            matchedRuleId = null,
            classifierVersion = ScreenshotClassifier.VERSION,
        )
    }
}
