package com.shelfie.core.classify

import com.google.common.truth.Truth.assertThat
import com.shelfie.core.model.ScreenshotCategory
import org.junit.Test

/**
 * Covers [VisualCategories.categoryFor], the image-label fallback for text-light
 * screenshots. The rule under test: the first (highest-confidence) label that maps
 * decides the folder, and anything unmapped stays unsorted.
 */
class VisualCategoriesTest {

    @Test
    fun `maps an animal photo to pets and animals`() {
        assertThat(VisualCategories.categoryFor(listOf("Dog", "Grass", "Snout")))
            .isEqualTo(ScreenshotCategory.PETS_ANIMALS)
    }

    @Test
    fun `maps a car photo to vehicles`() {
        assertThat(VisualCategories.categoryFor(listOf("Car", "Wheel", "Road")))
            .isEqualTo(ScreenshotCategory.VEHICLES)
    }

    @Test
    fun `maps a food photo to food`() {
        assertThat(VisualCategories.categoryFor(listOf("Food", "Dish", "Tableware")))
            .isEqualTo(ScreenshotCategory.FOOD_PHOTOS)
    }

    @Test
    fun `maps scenery to nature`() {
        assertThat(VisualCategories.categoryFor(listOf("Mountain", "Sky", "Cloud")))
            .isEqualTo(ScreenshotCategory.NATURE_SCENERY)
    }

    @Test
    fun `maps a handwritten note photo to notes`() {
        assertThat(VisualCategories.categoryFor(listOf("Handwriting", "Paper", "Font")))
            .isEqualTo(ScreenshotCategory.NOTES_PHOTO)
    }

    @Test
    fun `the highest-confidence mapped label wins`() {
        // Person first (higher confidence) beats the later Dog label.
        assertThat(VisualCategories.categoryFor(listOf("Person", "Dog")))
            .isEqualTo(ScreenshotCategory.PHOTOS)
    }

    @Test
    fun `is case and whitespace insensitive`() {
        assertThat(VisualCategories.categoryFor(listOf("  VEHICLE  ")))
            .isEqualTo(ScreenshotCategory.VEHICLES)
    }

    @Test
    fun `returns null when nothing maps`() {
        assertThat(VisualCategories.categoryFor(listOf("Rectangle", "Screenshot", "Azure")))
            .isNull()
    }

    @Test
    fun `returns null for no labels`() {
        assertThat(VisualCategories.categoryFor(emptyList())).isNull()
    }
}
