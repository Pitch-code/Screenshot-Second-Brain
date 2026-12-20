package com.shelfie.core.classify

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.shelfie.core.model.ScreenshotCategory
import java.util.Locale
import org.junit.Test

/**
 * Change-detection metrics over authored label tuples only.
 *
 * Nothing in this suite measures ML Kit, image decoding, devices, or production data.
 * Every metric printed or asserted here is a synthetic regression metric only.
 */
class SyntheticVisualRegressionTest {

    @Test
    fun `locked synthetic visual decisions remain stable`() {
        val mismatches = evaluate().filter { it.predicted != it.case.expectedDecision }

        assertWithMessage(
            mismatches.joinToString(
                prefix = "Locked synthetic visual regression mismatches:\n",
                separator = "\n",
            ) { result ->
                "${result.case.id}: expected=${result.case.expectedDecision} " +
                    "actual=${result.predicted} labels=${result.case.labels}"
            },
        ).that(mismatches).isEmpty()
    }

    @Test
    fun `synthetic visual table locks positives hard negatives and ambiguity`() {
        val cases = SyntheticVisualRegressionCorpus.cases
        val positiveCategories = cases
            .filter { it.kind == SyntheticVisualCaseKind.POSITIVE }
            .mapNotNull { it.truthCategory }
            .toSet()

        assertThat(cases.size).isAtLeast(30)
        assertThat(cases.map { it.id }.toSet()).hasSize(cases.size)
        assertThat(cases.count { it.kind == SyntheticVisualCaseKind.POSITIVE }).isAtLeast(14)
        assertThat(cases.count { it.kind == SyntheticVisualCaseKind.HARD_NEGATIVE }).isAtLeast(10)
        assertThat(cases.count { it.kind == SyntheticVisualCaseKind.AMBIGUOUS }).isAtLeast(8)
        assertThat(positiveCategories).containsExactly(
            ScreenshotCategory.PETS_ANIMALS,
            ScreenshotCategory.VEHICLES,
            ScreenshotCategory.FOOD_PHOTOS,
            ScreenshotCategory.NATURE_SCENERY,
            ScreenshotCategory.FASHION_OUTFITS,
            ScreenshotCategory.PHOTOS,
            ScreenshotCategory.NOTES_PHOTO,
        )
    }

    @Test
    fun `synthetic visual precision and coverage stay above regression floors`() {
        val evaluated = evaluate()
        val autoFiled = evaluated.filter { it.predicted != null }
        val correctAutoFiled = autoFiled.count { it.predicted == it.case.truthCategory }
        val syntheticSelectivePrecision = ratio(correctAutoFiled, autoFiled.size)

        val positives = evaluated.filter { it.case.truthCategory != null }
        val coveredPositives = positives.count { it.predicted == it.case.truthCategory }
        val syntheticPositiveCoverage = ratio(coveredPositives, positives.size)
        val syntheticFalsePositives = evaluated.count {
            it.case.truthCategory == null && it.predicted != null
        }

        val report = buildString {
            appendLine("Synthetic visual label regression: ${evaluated.size} authored cases")
            appendLine(
                "Synthetic visual selective precision: " +
                    percent(syntheticSelectivePrecision),
            )
            appendLine(
                "Synthetic visual positive coverage: " +
                    percent(syntheticPositiveCoverage),
            )
            appendLine("Synthetic visual false positives: $syntheticFalsePositives")
            appendLine("These are synthetic regression metrics, not production accuracy.")
        }
        println(report)

        assertWithMessage(report).that(syntheticSelectivePrecision).isAtLeast(0.95)
        assertWithMessage(report).that(syntheticPositiveCoverage).isAtLeast(0.95)
        assertWithMessage(report).that(syntheticFalsePositives).isEqualTo(0)
    }

    private fun evaluate(): List<EvaluatedVisualCase> =
        SyntheticVisualRegressionCorpus.cases.map { case ->
            EvaluatedVisualCase(
                case = case,
                predicted = VisualCategories.decide(case.labels)?.category,
            )
        }

    private fun ratio(numerator: Int, denominator: Int): Double =
        if (denominator == 0) 0.0 else numerator.toDouble() / denominator

    private fun percent(value: Double): String =
        String.format(Locale.US, "%.1f%%", value * 100.0)

    private data class EvaluatedVisualCase(
        val case: SyntheticVisualRegressionCase,
        val predicted: ScreenshotCategory?,
    )
}
