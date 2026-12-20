package com.shelfie.core.classify

import com.shelfie.core.model.CategorySource
import com.shelfie.core.model.ScreenshotAction
import com.shelfie.core.model.ScreenshotCategory

/**
 * Turns recognised text into a category, a headline value, and an action.
 *
 * Order of authority:
 *   1. User rules. The user's instruction is authoritative.
 *   2. Weighted contextual evidence that clears both a category score floor and
 *      the configured winner-versus-runner-up margin.
 *   3. Entity-only fallback for contextual OTPs and explicitly labelled PNRs.
 *   4. NOT_SORTED, with extracted entities and a useful action retained.
 *
 * Pure and deterministic: the same text, rules, and policy always produce the
 * same result. Automatic confidence is a bounded transform of an evidence score;
 * it is not a calibrated probability.
 */
class ScreenshotClassifier(
    private val extractor: EntityExtractor = EntityExtractor,
    private val policy: ClassificationPolicy = ClassificationPolicy(),
) {

    fun classify(text: String, rules: List<UserRule> = emptyList()): Classification {
        if (text.isBlank()) return Classification.Unsorted

        val entities = extractor.extract(text)

        // User rules take precedence in declaration order. Fold OCR text once so
        // every rule sees the same canonical identity without repeating Unicode
        // normalisation for each rule in a large list.
        val textEquivalenceKey = UserRuleKeyword.equivalenceKey(text)
        rules.firstOrNull { it.matchesEquivalenceKey(textEquivalenceKey) }?.let { rule ->
            return Classification(
                category = rule.category,
                confidence = 1.0,
                source = CategorySource.USER_RULE,
                rawScore = 0.0,
                runnerUpScore = 0.0,
                scoreMargin = 0.0,
                primaryValue = primaryValueFor(rule.category, entities, text),
                primaryAction = primaryActionFor(rule.category, entities),
                entities = entities,
                matchedRuleId = rule.id,
                classifierVersion = VERSION,
            )
        }

        val context = SignalContext(text = text, entities = entities)
        val ranked = CategorySignals.table
            .map { (category, evidence) -> ScoredCategory(category, evidence.score(context)) }
            .sortedWith(
                compareByDescending<ScoredCategory> { it.score }
                    // Only stabilises diagnostic evidence. A tie never files a
                    // category because it cannot clear the margin below.
                    .thenBy { it.category.name },
            )
        val best = ranked.firstOrNull()
        val runnerUpScore = ranked.getOrNull(1)?.score ?: 0.0

        if (best != null && best.score >= policy.minimumScoreFor(best.category)) {
            val margin = (best.score - runnerUpScore).coerceAtLeast(0.0)
            if (margin >= policy.minimumWinnerMargin) {
                return automaticClassification(
                    category = best.category,
                    score = best.score,
                    runnerUpScore = runnerUpScore,
                    source = CategorySource.AUTOMATIC_TEXT,
                    entities = entities,
                    text = text,
                )
            }

            // Equal and near-equal contenders abstain. Do not let the fallback
            // silently turn an ambiguous weighted decision into an automatic one.
            return unsorted(
                entities = entities,
                rawScore = best.score,
                runnerUpScore = runnerUpScore,
            )
        }

        // Entity fallback is intentionally narrow. OTP extraction already requires
        // a nearby OTP label, and PNR extraction requires an explicit PNR label.
        // Prices, references, passwords, and phone-shaped numbers remain searchable
        // evidence but never decide a category by themselves.
        entityOnlyCategory(entities)?.let { category ->
            val categoryScore = ranked.firstOrNull { it.category == category }?.score ?: 0.0
            val strongestOther = ranked
                .asSequence()
                .filter { it.category != category }
                .maxOfOrNull { it.score }
                ?: 0.0

            // If another category has comparable positive evidence, preserve the
            // ambiguity rather than bypassing the configured margin.
            if (strongestOther <= 0.0 ||
                categoryScore - strongestOther >= policy.minimumWinnerMargin
            ) {
                val fallbackScore = categoryScore.takeIf { it > 0.0 } ?: ENTITY_FALLBACK_SCORE
                return automaticClassification(
                    category = category,
                    score = fallbackScore,
                    runnerUpScore = strongestOther,
                    source = CategorySource.AUTOMATIC_ENTITY,
                    entities = entities,
                    text = text,
                )
            }
        }

        return unsorted(
            entities = entities,
            rawScore = best?.score ?: 0.0,
            runnerUpScore = runnerUpScore,
        )
    }

    /**
     * Extracts values and actions for a category the user already chose.
     *
     * This path deliberately does not run rules or category scoring. It lets a
     * re-index refresh OCR-derived metadata without weakening MANUAL ownership.
     */
    fun classifyAsManual(text: String, category: ScreenshotCategory): Classification {
        val entities = extractor.extract(text)
        return Classification(
            category = category,
            confidence = 1.0,
            source = CategorySource.MANUAL,
            rawScore = 0.0,
            runnerUpScore = 0.0,
            scoreMargin = 0.0,
            primaryValue = primaryValueFor(category, entities, text),
            primaryAction = primaryActionFor(category, entities),
            entities = entities,
            matchedRuleId = null,
            classifierVersion = VERSION,
        )
    }

    private fun automaticClassification(
        category: ScreenshotCategory,
        score: Double,
        runnerUpScore: Double,
        source: CategorySource,
        entities: ExtractedEntities,
        text: String,
    ): Classification = Classification(
        category = category,
        confidence = confidenceOf(score),
        source = source,
        rawScore = score,
        runnerUpScore = runnerUpScore,
        scoreMargin = (score - runnerUpScore).coerceAtLeast(0.0),
        primaryValue = primaryValueFor(category, entities, text),
        primaryAction = primaryActionFor(category, entities),
        entities = entities,
        matchedRuleId = null,
        classifierVersion = VERSION,
    )

    private fun unsorted(
        entities: ExtractedEntities,
        rawScore: Double,
        runnerUpScore: Double,
    ): Classification = Classification(
        category = ScreenshotCategory.NOT_SORTED,
        confidence = 0.0,
        source = CategorySource.UNSORTED,
        rawScore = rawScore,
        runnerUpScore = runnerUpScore,
        scoreMargin = (rawScore - runnerUpScore).coerceAtLeast(0.0),
        primaryValue = null,
        primaryAction = if (entities.urls.isNotEmpty()) {
            ScreenshotAction.OPEN_LINK
        } else {
            ScreenshotAction.COPY_TEXT
        },
        entities = entities,
        matchedRuleId = null,
        classifierVersion = VERSION,
    )

    /** Saturating score transform. This number is not a probability estimate. */
    private fun confidenceOf(score: Double): Double =
        (score / (score + SATURATION)).coerceIn(0.0, 1.0)

    private fun entityOnlyCategory(entities: ExtractedEntities): ScreenshotCategory? = when {
        entities.otpCodes.isNotEmpty() -> ScreenshotCategory.OTP_CODES
        entities.pnrCodes.isNotEmpty() -> ScreenshotCategory.TICKETS
        else -> null
    }

    /** The single most useful value for this category, or null to fall back. */
    private fun primaryValueFor(
        category: ScreenshotCategory,
        entities: ExtractedEntities,
        text: String,
    ): String? = when (category) {
        ScreenshotCategory.PAYMENTS ->
            entities.amounts.maxByOrNull { numericValue(it) } ?: entities.referenceIds.firstOrNull()

        ScreenshotCategory.OTP_CODES -> entities.otpCodes.firstOrNull()

        ScreenshotCategory.TICKETS ->
            entities.pnrCodes.firstOrNull()
                ?: entities.dates.firstOrNull()
                ?: entities.referenceIds.firstOrNull()

        ScreenshotCategory.WIFI_PASSWORDS -> entities.passwords.firstOrNull()

        ScreenshotCategory.PRODUCTS -> entities.amounts.maxByOrNull { numericValue(it) }

        ScreenshotCategory.DOCUMENTS -> entities.dates.firstOrNull()

        ScreenshotCategory.CONTACTS -> entities.phoneNumbers.firstOrNull()

        ScreenshotCategory.PLACES, ScreenshotCategory.RECIPES,
        ScreenshotCategory.STUDY, ScreenshotCategory.CHATS,
        ScreenshotCategory.GOVERNMENT_IDS, ScreenshotCategory.TRAVEL,
        ScreenshotCategory.HEALTH, ScreenshotCategory.BOOKS,
        ScreenshotCategory.LINKS_ARTICLES,
        -> firstMeaningfulLine(text)

        ScreenshotCategory.PHOTOS, ScreenshotCategory.PETS_ANIMALS,
        ScreenshotCategory.VEHICLES, ScreenshotCategory.FOOD_PHOTOS,
        ScreenshotCategory.NATURE_SCENERY, ScreenshotCategory.FASHION_OUTFITS,
        ScreenshotCategory.NOTES_PHOTO,
        ScreenshotCategory.NOT_SORTED,
        -> null
    }

    private fun primaryActionFor(
        category: ScreenshotCategory,
        entities: ExtractedEntities,
    ): ScreenshotAction = when (category) {
        ScreenshotCategory.OTP_CODES -> ScreenshotAction.COPY_CODE
        ScreenshotCategory.WIFI_PASSWORDS -> ScreenshotAction.COPY_CODE

        ScreenshotCategory.TICKETS ->
            if (entities.dates.isNotEmpty()) {
                ScreenshotAction.ADD_TO_CALENDAR
            } else {
                ScreenshotAction.COPY_TEXT
            }

        ScreenshotCategory.CONTACTS -> ScreenshotAction.DIAL_NUMBER

        ScreenshotCategory.PRODUCTS, ScreenshotCategory.PLACES ->
            if (entities.urls.isNotEmpty()) {
                ScreenshotAction.OPEN_LINK
            } else {
                ScreenshotAction.SHARE
            }

        else ->
            if (entities.urls.isNotEmpty()) {
                ScreenshotAction.OPEN_LINK
            } else {
                ScreenshotAction.COPY_TEXT
            }
    }

    /** Strips commas so "1,240.50" sorts above "999". */
    private fun numericValue(amount: String): Double =
        amount.replace(",", "").toDoubleOrNull() ?: 0.0

    /**
     * The first line worth putting on a tile. It must be mostly letters so a clock,
     * network speed, phone number, or reference code cannot become the label.
     */
    private fun firstMeaningfulLine(text: String): String? =
        text.lineSequence()
            .map { it.trim() }
            .firstOrNull { line ->
                val letters = line.count(Char::isLetter)
                line.length in 3..60 &&
                    letters >= MIN_LABEL_LETTERS &&
                    letters.toDouble() / line.length >= MIN_LABEL_LETTER_RATIO
            }
            ?.take(60)

    private data class ScoredCategory(
        val category: ScreenshotCategory,
        val score: Double,
    )

    companion object {
        /** Incremented for contextual gates, negative evidence, and abstention. */
        const val VERSION = 2

        /** Conservative score assigned when contextual extraction is the only evidence. */
        private const val ENTITY_FALLBACK_SCORE = 2.0

        /** Controls how fast the score transform approaches 1.0. */
        private const val SATURATION = 6.0

        private const val MIN_LABEL_LETTERS = 4
        private const val MIN_LABEL_LETTER_RATIO = 0.5
    }
}
