package com.shelfie.core.classify

import com.shelfie.core.model.ImageLabelEvidence
import com.shelfie.core.model.ScreenshotCategory

/**
 * The mapped, non-user evidence retained for a visual decision.
 *
 * [label] is a normalized entry from ML Kit's fixed taxonomy. It is never OCR text
 * or other content extracted from the user's screenshot.
 */
data class MappedVisualEvidence(
    val label: String,
    val index: Int,
    val confidence: Double,
    val category: ScreenshotCategory,
    val weight: Double,
    val contribution: Double,
    val isGeneric: Boolean,
)

/** A conservative, pure decision over image-label evidence. */
data class VisualDecision(
    val category: ScreenshotCategory,
    /** Diminishing aggregate of every compatible label mapped to [category]. */
    val winnerScore: Double,
    /** Aggregate score of the next-best mapped category, or zero. */
    val runnerUpScore: Double,
    /** [winnerScore] minus [runnerUpScore]. */
    val margin: Double,
    /** All mapped model evidence, retained for diagnostics and pure tests. */
    val mappedEvidence: List<MappedVisualEvidence>,
)

/**
 * Aggregates ML Kit's bundled image-label evidence into the existing visual taxonomy.
 *
 * Generic labels provide weak corroboration but cannot qualify a category alone.
 * Specific labels can combine with each other, using a diminishing aggregate so a
 * long list cannot increase the score without bound. A decision must clear a score
 * floor and a winner-versus-runner-up margin; otherwise this policy abstains.
 *
 * This table and its thresholds are synthetic regression policy, not calibrated
 * probabilities or a claim about production accuracy.
 */
object VisualCategories {

    fun decide(labels: List<ImageLabelEvidence>): VisualDecision? {
        val mapped = labels.mapNotNull(::mapEvidence)
        if (mapped.isEmpty()) return null

        val ranked = mapped
            .groupBy { it.category }
            .map { (category, evidence) ->
                ScoredCategory(
                    category = category,
                    score = aggregate(evidence),
                    specificScore = aggregate(evidence.filterNot { it.isGeneric }),
                )
            }
            .sortedWith(
                compareByDescending<ScoredCategory> { it.score }
                    .thenBy { it.category.name },
            )

        val winner = ranked.first()
        val runnerUpScore = ranked.getOrNull(1)?.score ?: 0.0
        val margin = (winner.score - runnerUpScore).coerceAtLeast(0.0)

        if (winner.specificScore < MINIMUM_SPECIFIC_SCORE ||
            winner.score < MINIMUM_WINNER_SCORE ||
            margin < MINIMUM_WINNER_MARGIN
        ) {
            return null
        }

        return VisualDecision(
            category = winner.category,
            winnerScore = winner.score,
            runnerUpScore = runnerUpScore,
            margin = margin,
            mappedEvidence = mapped.sortedWith(
                compareByDescending<MappedVisualEvidence> { it.confidence }
                    .thenBy { it.label }
                    .thenBy { it.index },
            ),
        )
    }

    private fun mapEvidence(label: ImageLabelEvidence): MappedVisualEvidence? {
        val normalized = label.text.trim().lowercase()
        val rule = LABEL_RULES[normalized] ?: return null
        val confidence = label.confidence.toDouble()
        if (!confidence.isFinite() || confidence <= 0.0) return null

        val boundedConfidence = confidence.coerceIn(0.0, 1.0)
        return MappedVisualEvidence(
            label = normalized,
            index = label.index,
            confidence = boundedConfidence,
            category = rule.category,
            weight = rule.weight,
            contribution = boundedConfidence * rule.weight,
            isGeneric = rule.isGeneric,
        )
    }

    /** Equivalent to 1 - product(1 - contribution), with stable 0..1 bounds. */
    private fun aggregate(evidence: List<MappedVisualEvidence>): Double =
        (1.0 - evidence.fold(1.0) { remainder, item ->
            remainder * (1.0 - item.contribution)
        }).coerceIn(0.0, 1.0)

    private data class LabelRule(
        val category: ScreenshotCategory,
        val weight: Double,
        val isGeneric: Boolean,
    )

    private data class ScoredCategory(
        val category: ScreenshotCategory,
        val score: Double,
        val specificScore: Double,
    )

    private val LABEL_RULES: Map<String, LabelRule> = buildMap {
        fun bucket(
            category: ScreenshotCategory,
            weight: Double,
            isGeneric: Boolean,
            vararg labels: String,
        ) = labels.forEach { label -> put(label, LabelRule(category, weight, isGeneric)) }

        bucket(ScreenshotCategory.PETS_ANIMALS, GENERIC_WEIGHT, true, "animal")
        bucket(
            ScreenshotCategory.PETS_ANIMALS,
            SUPPORTING_WEIGHT,
            false,
            "pet", "bird", "fish", "wildlife", "snout", "mammal",
        )
        bucket(
            ScreenshotCategory.PETS_ANIMALS,
            SPECIFIC_WEIGHT,
            false,
            "dog", "cat", "rabbit", "horse", "paw",
        )

        bucket(ScreenshotCategory.VEHICLES, GENERIC_WEIGHT, true, "vehicle")
        bucket(
            ScreenshotCategory.VEHICLES,
            SUPPORTING_WEIGHT,
            false,
            "automotive", "wheel", "tire",
        )
        bucket(
            ScreenshotCategory.VEHICLES,
            SPECIFIC_WEIGHT,
            false,
            "car", "motorcycle", "bicycle", "truck", "bus", "van", "boat", "aircraft",
        )

        bucket(ScreenshotCategory.FOOD_PHOTOS, GENERIC_WEIGHT, true, "food")
        bucket(
            ScreenshotCategory.FOOD_PHOTOS,
            SUPPORTING_WEIGHT,
            false,
            "cuisine", "baking", "meal", "produce", "junk food",
        )
        bucket(
            ScreenshotCategory.FOOD_PHOTOS,
            SPECIFIC_WEIGHT,
            false,
            "dish", "dessert", "fruit", "vegetable", "breakfast", "fast food",
        )

        bucket(ScreenshotCategory.NATURE_SCENERY, GENERIC_WEIGHT, true, "nature")
        bucket(
            ScreenshotCategory.NATURE_SCENERY,
            SUPPORTING_WEIGHT,
            false,
            "plant", "tree", "sky", "cloud", "snow", "leaf", "landscape", "garden",
        )
        bucket(
            ScreenshotCategory.NATURE_SCENERY,
            SPECIFIC_WEIGHT,
            false,
            "flower", "mountain", "beach", "sunset", "sunrise", "forest", "lake", "sea",
            "river",
        )

        bucket(ScreenshotCategory.FASHION_OUTFITS, GENERIC_WEIGHT, true, "clothing")
        bucket(
            ScreenshotCategory.FASHION_OUTFITS,
            SUPPORTING_WEIGHT,
            false,
            "footwear", "fashion", "shirt", "suit", "sunglasses", "sneakers",
        )
        bucket(
            ScreenshotCategory.FASHION_OUTFITS,
            SPECIFIC_WEIGHT,
            false,
            "dress", "shoe", "jewellery", "jewelry", "handbag",
        )

        bucket(
            ScreenshotCategory.PHOTOS,
            GENERIC_WEIGHT,
            true,
            "person", "people", "face",
        )
        bucket(
            ScreenshotCategory.PHOTOS,
            SUPPORTING_WEIGHT,
            false,
            "smile", "child", "hairstyle", "eyewear",
        )
        bucket(
            ScreenshotCategory.PHOTOS,
            SPECIFIC_WEIGHT,
            false,
            "selfie", "baby", "portrait",
        )

        bucket(
            ScreenshotCategory.NOTES_PHOTO,
            GENERIC_WEIGHT,
            true,
            "paper", "font", "document",
        )
        bucket(ScreenshotCategory.NOTES_PHOTO, SPECIFIC_WEIGHT, false, "handwriting")
        bucket(
            ScreenshotCategory.NOTES_PHOTO,
            SUPPORTING_WEIGHT,
            false,
            "whiteboard", "calligraphy",
        )
    }

    private const val GENERIC_WEIGHT = 0.20
    private const val SUPPORTING_WEIGHT = 0.75
    private const val SPECIFIC_WEIGHT = 1.0

    private const val MINIMUM_SPECIFIC_SCORE = 0.55
    private const val MINIMUM_WINNER_SCORE = 0.65
    private const val MINIMUM_WINNER_MARGIN = 0.15
}
