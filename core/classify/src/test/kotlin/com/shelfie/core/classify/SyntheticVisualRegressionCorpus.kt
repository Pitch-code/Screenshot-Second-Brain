package com.shelfie.core.classify

import com.shelfie.core.model.ImageLabelEvidence
import com.shelfie.core.model.ScreenshotCategory

/**
 * Locked, authored ML Kit-style label tuples for visual-policy change detection.
 *
 * These are synthetic labels, not captured images or measured model output. Keep
 * existing cases stable; add a case when a real failure shape is understood. Metrics
 * over this table are synthetic regression signals only, never production accuracy.
 */
internal object SyntheticVisualRegressionCorpus {

    private val PETS = ScreenshotCategory.PETS_ANIMALS
    private val VEHICLES = ScreenshotCategory.VEHICLES
    private val FOOD = ScreenshotCategory.FOOD_PHOTOS
    private val NATURE = ScreenshotCategory.NATURE_SCENERY
    private val FASHION = ScreenshotCategory.FASHION_OUTFITS
    private val PHOTOS = ScreenshotCategory.PHOTOS
    private val NOTES = ScreenshotCategory.NOTES_PHOTO

    val cases: List<SyntheticVisualRegressionCase> = listOf(
        // Positives span every existing visual category and include corroboration.
        positive("pet-dog-person", PETS, labels("Person" to 0.98f, "Dog" to 0.84f)),
        positive("pet-aggregate", PETS, labels("Paw" to 0.60f, "Dog" to 0.60f)),
        positive(
            "vehicle-car-wheel",
            VEHICLES,
            labels("Wheel" to 0.72f, "Vehicle" to 0.99f, "Car" to 0.86f),
        ),
        positive("vehicle-bicycle", VEHICLES, labels("Tire" to 0.78f, "Bicycle" to 0.84f)),
        positive("food-dish", FOOD, labels("Food" to 0.99f, "Dish" to 0.84f)),
        positive("food-dessert", FOOD, labels("Meal" to 0.75f, "Dessert" to 0.82f)),
        positive(
            "nature-mountain",
            NATURE,
            labels("Nature" to 0.99f, "Sky" to 0.75f, "Mountain" to 0.85f),
        ),
        positive("nature-forest", NATURE, labels("Tree" to 0.80f, "Forest" to 0.79f)),
        positive("fashion-dress", FASHION, labels("Clothing" to 0.98f, "Dress" to 0.86f)),
        positive("fashion-shoe", FASHION, labels("Footwear" to 0.80f, "Shoe" to 0.82f)),
        positive(
            "photos-selfie",
            PHOTOS,
            labels("Person" to 0.99f, "Smile" to 0.75f, "Selfie" to 0.84f),
        ),
        positive("photos-portrait", PHOTOS, labels("Face" to 0.98f, "Portrait" to 0.83f)),
        positive(
            "notes-handwriting",
            NOTES,
            labels("Paper" to 0.99f, "Font" to 0.97f, "Handwriting" to 0.82f),
        ),
        positive("notes-whiteboard", NOTES, labels("Font" to 0.98f, "Whiteboard" to 0.90f)),

        // Hard negatives are generic, unmapped, or below conservative evidence floors.
        hardNegative("generic-person", labels("Person" to 0.99f)),
        hardNegative("generic-animal", labels("Animal" to 0.99f)),
        hardNegative("generic-vehicle", labels("Vehicle" to 0.99f)),
        hardNegative("generic-food", labels("Food" to 0.99f)),
        hardNegative("generic-nature", labels("Nature" to 0.99f)),
        hardNegative("generic-clothing", labels("Clothing" to 0.99f)),
        hardNegative(
            "generic-notes",
            labels("Paper" to 0.99f, "Font" to 0.98f, "Document" to 0.97f),
        ),
        hardNegative(
            "unmapped-ui-shapes",
            labels("Rectangle" to 0.99f, "Screenshot" to 0.96f, "Azure" to 0.90f),
        ),
        hardNegative("weak-specific-dog", labels("Dog" to 0.54f)),
        hardNegative("below-winner-floor-car", labels("Car" to 0.64f)),
        hardNegative("weak-supporting-snout", labels("Snout" to 0.70f)),
        hardNegative(
            "mixed-generic",
            labels("Person" to 0.99f, "Animal" to 0.98f, "Vehicle" to 0.97f),
        ),

        // Ambiguous cases deliberately put plausible categories inside the margin.
        ambiguous("dog-versus-car", labels("Dog" to 0.88f, "Car" to 0.85f)),
        ambiguous("dish-versus-mountain", labels("Dish" to 0.86f, "Mountain" to 0.83f)),
        ambiguous("dress-versus-selfie", labels("Dress" to 0.84f, "Selfie" to 0.82f)),
        ambiguous("handwriting-versus-car", labels("Handwriting" to 0.80f, "Car" to 0.78f)),
        ambiguous("cat-versus-portrait", labels("Cat" to 0.78f, "Portrait" to 0.76f)),
        ambiguous("mountain-versus-dessert", labels("Mountain" to 0.76f, "Dessert" to 0.73f)),
        ambiguous("dog-below-floor-with-person", labels("Person" to 0.99f, "Dog" to 0.64f)),
        ambiguous("whiteboard-versus-car", labels("Whiteboard" to 0.88f, "Car" to 0.66f)),
    )

    private fun positive(
        id: String,
        category: ScreenshotCategory,
        labels: List<ImageLabelEvidence>,
    ) = SyntheticVisualRegressionCase(
        id = id,
        truthCategory = category,
        expectedDecision = category,
        kind = SyntheticVisualCaseKind.POSITIVE,
        labels = labels,
    )

    private fun hardNegative(
        id: String,
        labels: List<ImageLabelEvidence>,
    ) = SyntheticVisualRegressionCase(
        id = id,
        truthCategory = null,
        expectedDecision = null,
        kind = SyntheticVisualCaseKind.HARD_NEGATIVE,
        labels = labels,
    )

    private fun ambiguous(
        id: String,
        labels: List<ImageLabelEvidence>,
    ) = SyntheticVisualRegressionCase(
        id = id,
        truthCategory = null,
        expectedDecision = null,
        kind = SyntheticVisualCaseKind.AMBIGUOUS,
        labels = labels,
    )

    private fun labels(vararg labels: Pair<String, Float>): List<ImageLabelEvidence> =
        labels.mapIndexed { index, (text, confidence) ->
            ImageLabelEvidence(text = text, index = index + 1, confidence = confidence)
        }
}

internal data class SyntheticVisualRegressionCase(
    val id: String,
    val truthCategory: ScreenshotCategory?,
    val expectedDecision: ScreenshotCategory?,
    val kind: SyntheticVisualCaseKind,
    val labels: List<ImageLabelEvidence>,
)

internal enum class SyntheticVisualCaseKind {
    POSITIVE,
    HARD_NEGATIVE,
    AMBIGUOUS,
}
