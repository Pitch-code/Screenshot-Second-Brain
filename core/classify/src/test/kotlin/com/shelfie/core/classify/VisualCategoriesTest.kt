package com.shelfie.core.classify

import com.google.common.truth.Truth.assertThat
import com.shelfie.core.model.ImageLabelEvidence
import com.shelfie.core.model.ScreenshotCategory
import org.junit.Test

/** Pure policy tests for the confidence-aware visual fallback. */
class VisualCategoriesTest {

    @Test
    fun `decision ignores input order and retains deterministic mapped evidence`() {
        val evidence = listOf(
            label("Paw", confidence = 0.70f, index = 31),
            label("Person", confidence = 0.98f, index = 12),
            label("Dog", confidence = 0.82f, index = 7),
        )

        val forward = VisualCategories.decide(evidence)
        val reversed = VisualCategories.decide(evidence.reversed())

        assertThat(forward).isEqualTo(reversed)
        assertThat(forward!!.category).isEqualTo(ScreenshotCategory.PETS_ANIMALS)
        assertThat(forward.mappedEvidence.map { it.label })
            .containsExactly("person", "dog", "paw")
            .inOrder()
    }

    @Test
    fun `multiple compatible labels aggregate past the decision floor`() {
        val decision = VisualCategories.decide(
            listOf(
                label("Dog", confidence = 0.60f, index = 1),
                label("Paw", confidence = 0.60f, index = 2),
            ),
        )

        assertThat(decision!!.category).isEqualTo(ScreenshotCategory.PETS_ANIMALS)
        assertThat(decision.winnerScore).isWithin(0.0001).of(0.84)
        assertThat(decision.runnerUpScore).isEqualTo(0.0)
        assertThat(decision.margin).isWithin(0.0001).of(0.84)
    }

    @Test
    fun `generic-only evidence abstains even at high confidence`() {
        val decision = VisualCategories.decide(
            listOf(
                label("Person", confidence = 0.99f, index = 1),
                label("Animal", confidence = 0.99f, index = 2),
                label("Vehicle", confidence = 0.99f, index = 3),
                label("Food", confidence = 0.99f, index = 4),
                label("Nature", confidence = 0.99f, index = 5),
                label("Clothing", confidence = 0.99f, index = 6),
            ),
        )

        assertThat(decision).isNull()
    }

    @Test
    fun `close category conflict abstains on winner margin`() {
        val decision = VisualCategories.decide(
            listOf(
                label("Dog", confidence = 0.90f, index = 1),
                label("Car", confidence = 0.86f, index = 2),
            ),
        )

        assertThat(decision).isNull()
    }

    @Test
    fun `strong dog beats a more confident generic person label`() {
        val decision = VisualCategories.decide(
            listOf(
                label("Person", confidence = 0.99f, index = 1),
                label("Dog", confidence = 0.82f, index = 2),
            ),
        )

        assertThat(decision!!.category).isEqualTo(ScreenshotCategory.PETS_ANIMALS)
        assertThat(decision.winnerScore).isWithin(0.0001).of(0.82)
        assertThat(decision.runnerUpScore).isWithin(0.0001).of(0.198)
    }

    @Test
    fun `paper font and document alone do not become notes`() {
        val decision = VisualCategories.decide(
            listOf(
                label("Paper", confidence = 0.99f, index = 1),
                label("Font", confidence = 0.98f, index = 2),
                label("Document", confidence = 0.97f, index = 3),
            ),
        )

        assertThat(decision).isNull()
    }

    @Test
    fun `strong handwriting with paper becomes notes`() {
        val decision = VisualCategories.decide(
            listOf(
                label("Paper", confidence = 0.99f, index = 1),
                label("Handwriting", confidence = 0.78f, index = 2),
            ),
        )

        assertThat(decision!!.category).isEqualTo(ScreenshotCategory.NOTES_PHOTO)
        assertThat(decision.mappedEvidence.map { it.label })
            .containsExactly("paper", "handwriting")
    }

    @Test
    fun `label matching normalizes case and surrounding whitespace`() {
        val decision = VisualCategories.decide(
            listOf(label("  SeLfIe  ", confidence = 0.83f, index = 44)),
        )

        assertThat(decision!!.category).isEqualTo(ScreenshotCategory.PHOTOS)
        assertThat(decision.mappedEvidence.single().label).isEqualTo("selfie")
    }

    @Test
    fun `empty and unmapped labels abstain`() {
        assertThat(VisualCategories.decide(emptyList())).isNull()
        assertThat(
            VisualCategories.decide(
                listOf(
                    label("Rectangle", confidence = 0.99f, index = 1),
                    label("Screenshot", confidence = 0.95f, index = 2),
                    label("Azure", confidence = 0.90f, index = 3),
                ),
            ),
        ).isNull()
    }

    @Test
    fun `decision exposes mapped winner and runner-up evidence without image data`() {
        val decision = VisualCategories.decide(
            listOf(
                label("Dog", confidence = 0.90f, index = 73),
                label("Car", confidence = 0.60f, index = 14),
                label("unmapped model label", confidence = 0.99f, index = 99),
            ),
        )!!

        assertThat(decision.category).isEqualTo(ScreenshotCategory.PETS_ANIMALS)
        assertThat(decision.winnerScore).isWithin(0.0001).of(0.90)
        assertThat(decision.runnerUpScore).isWithin(0.0001).of(0.60)
        assertThat(decision.margin).isWithin(0.0001).of(0.30)
        assertThat(decision.mappedEvidence.map { it.label })
            .containsExactly("dog", "car")
        assertThat(decision.mappedEvidence.map { it.index })
            .containsExactly(73, 14)
    }

    private fun label(text: String, confidence: Float, index: Int) =
        ImageLabelEvidence(text = text, index = index, confidence = confidence)
}
