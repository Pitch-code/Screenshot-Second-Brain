package com.shelfie.core.classify

import com.shelfie.core.model.ScreenshotCategory

/**
 * Decision thresholds for automatic text classification.
 *
 * Scores are deterministic evidence weights, not probabilities. A category must
 * clear both its own score floor and the winner-versus-runner-up margin before it
 * is filed automatically. Keeping the margin in policy makes conservative tuning
 * testable without changing the signal vocabulary.
 */
data class ClassificationPolicy(
    val defaultMinimumScore: Double = 3.0,
    val categoryMinimumScores: Map<ScreenshotCategory, Double> = DefaultMinimumScores,
    val minimumWinnerMargin: Double = 1.5,
) {
    init {
        require(defaultMinimumScore >= 0.0) { "defaultMinimumScore must be non-negative" }
        require(minimumWinnerMargin >= 0.0) { "minimumWinnerMargin must be non-negative" }
        require(categoryMinimumScores.values.all { it >= 0.0 }) {
            "category minimum scores must be non-negative"
        }
    }

    fun minimumScoreFor(category: ScreenshotCategory): Double =
        categoryMinimumScores[category] ?: defaultMinimumScore

    companion object {
        /** Higher floors for categories where a false positive is especially costly. */
        val DefaultMinimumScores: Map<ScreenshotCategory, Double> = mapOf(
            ScreenshotCategory.PAYMENTS to 3.5,
            ScreenshotCategory.OTP_CODES to 3.5,
            ScreenshotCategory.TICKETS to 3.5,
            ScreenshotCategory.WIFI_PASSWORDS to 4.0,
            ScreenshotCategory.PRODUCTS to 3.0,
            ScreenshotCategory.DOCUMENTS to 4.0,
            ScreenshotCategory.CONTACTS to 4.0,
            ScreenshotCategory.GOVERNMENT_IDS to 4.0,
        )
    }
}
