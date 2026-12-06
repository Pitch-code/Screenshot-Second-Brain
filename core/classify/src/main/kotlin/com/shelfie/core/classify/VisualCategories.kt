package com.shelfie.core.classify

import com.shelfie.core.model.ScreenshotCategory

/**
 * Maps on-device image-label names to a visual category.
 *
 * A pure fallback for screenshots the text classifier could not place and that have
 * little or no text — i.e. actual pictures. Labels arrive highest-confidence first,
 * and the first one that maps wins, so the most confident visual cue decides the
 * folder. Returns null when nothing maps, leaving the screenshot in "Not sorted".
 *
 * Kept deliberately small and pure (no Android, no ML Kit types) so the mapping is
 * unit-testable and easy to tune as real labels come back from devices.
 */
object VisualCategories {

    fun categoryFor(labels: List<String>): ScreenshotCategory? {
        for (raw in labels) {
            LABEL_TO_CATEGORY[raw.trim().lowercase()]?.let { return it }
        }
        return null
    }

    private val LABEL_TO_CATEGORY: Map<String, ScreenshotCategory> = buildMap {
        fun bucket(category: ScreenshotCategory, vararg labels: String) =
            labels.forEach { put(it, category) }

        bucket(
            ScreenshotCategory.PETS_ANIMALS,
            "dog", "cat", "animal", "pet", "bird", "rabbit", "horse", "fish",
            "wildlife", "snout", "paw", "mammal",
        )
        bucket(
            ScreenshotCategory.VEHICLES,
            "car", "vehicle", "motorcycle", "bicycle", "truck", "bus", "van",
            "automotive", "wheel", "tire", "boat", "aircraft",
        )
        bucket(
            ScreenshotCategory.FOOD_PHOTOS,
            "food", "dish", "cuisine", "dessert", "fruit", "vegetable", "baking",
            "meal", "breakfast", "fast food", "junk food", "produce",
        )
        bucket(
            ScreenshotCategory.NATURE_SCENERY,
            "plant", "flower", "tree", "mountain", "sky", "beach", "sunset",
            "sunrise", "landscape", "nature", "cloud", "snow", "leaf", "garden",
            "forest", "lake", "sea", "river",
        )
        bucket(
            ScreenshotCategory.FASHION_OUTFITS,
            "clothing", "dress", "footwear", "shoe", "fashion", "jewellery",
            "jewelry", "shirt", "suit", "sunglasses", "handbag", "sneakers",
        )
        bucket(
            ScreenshotCategory.PHOTOS,
            "person", "people", "face", "selfie", "smile", "baby", "child",
            "portrait", "hairstyle", "eyewear",
        )
        bucket(
            ScreenshotCategory.NOTES_PHOTO,
            "font", "paper", "handwriting", "document", "whiteboard", "calligraphy",
        )
    }
}
