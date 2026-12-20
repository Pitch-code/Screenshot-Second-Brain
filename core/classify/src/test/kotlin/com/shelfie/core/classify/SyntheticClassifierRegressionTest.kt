package com.shelfie.core.classify

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.shelfie.core.model.ScreenshotCategory
import java.util.Locale
import org.junit.Test

/**
 * Change-detection gates over authored OCR-text strings only.
 *
 * These metrics are synthetic regression signals, not production accuracy claims.
 * Image/OCR validation remains a separate consented device exercise.
 */
class SyntheticClassifierRegressionTest {

    private val classifier = ScreenshotClassifier()
    private val visualCategories = setOf(
        ScreenshotCategory.PHOTOS,
        ScreenshotCategory.PETS_ANIMALS,
        ScreenshotCategory.VEHICLES,
        ScreenshotCategory.FOOD_PHOTOS,
        ScreenshotCategory.NATURE_SCENERY,
        ScreenshotCategory.FASHION_OUTFITS,
        ScreenshotCategory.NOTES_PHOTO,
    )
    private val textCategories = ScreenshotCategory.entries
        .filterNot { it == ScreenshotCategory.NOT_SORTED || it in visualCategories }
        .toSet()

    @Test
    fun `locked synthetic decisions remain stable`() {
        val mismatches = evaluate().filter { it.predicted != it.case.expectedDecision }

        assertWithMessage(
            mismatches.joinToString(
                prefix = "Locked synthetic regression mismatches:\n",
                separator = "\n",
            ) { result ->
                "${result.case.id}: expected=${result.case.expectedDecision} " +
                    "actual=${result.predicted} text=${result.case.text.replace('\n', ' ')}"
            },
        ).that(mismatches).isEmpty()
    }

    @Test
    fun `synthetic corpus enforces breadth and abstention structure`() {
        val cases = SyntheticClassifierRegressionCorpus.cases
        val expectedAbstentions = cases.filter {
            it.expectedDecision == ScreenshotCategory.NOT_SORTED
        }

        assertThat(cases.size).isAtLeast(200)
        assertThat(cases.map { it.id }.toSet()).hasSize(cases.size)
        assertThat(cases.count { it.kind == CorpusKind.HARD_NEGATIVE }).isAtLeast(60)
        assertThat(cases.count { it.kind == CorpusKind.ABSTENTION }).isAtLeast(20)
        assertThat(expectedAbstentions.size).isAtLeast(90)
        assertThat(cases.count { it.kind == CorpusKind.OCR_CORRUPTION }).isAtLeast(18)
        assertThat(cases.count { it.kind == CorpusKind.AMBIGUITY }).isAtLeast(15)

        assertThat(cases.map { it.language }.toSet()).containsExactlyElementsIn(
            CorpusLanguage.entries,
        )
        assertThat(cases.map { it.kind }.toSet()).containsExactlyElementsIn(
            CorpusKind.entries,
        )
        CorpusLanguage.entries.forEach { language ->
            val languageCases = cases.filter { it.language == language }
            assertWithMessage("Too few synthetic cases for $language")
                .that(languageCases.size).isAtLeast(20)
            assertWithMessage("Too few failure kinds for $language")
                .that(languageCases.map { it.kind }.toSet().size).isAtLeast(4)
            assertWithMessage("Too few abstaining decisions for $language")
                .that(
                    languageCases.count {
                        it.expectedDecision == ScreenshotCategory.NOT_SORTED
                    },
                ).isAtLeast(12)
        }

        CorpusLanguage.entries
            .filterNot { it == CorpusLanguage.ENGLISH }
            .forEach { language ->
                val languageCases = cases.filter { it.language == language }
                assertWithMessage("Too few multilingual hard negatives for $language")
                    .that(languageCases.count { it.kind == CorpusKind.HARD_NEGATIVE })
                    .isAtLeast(8)
                assertWithMessage("Too few multilingual OCR corruptions for $language")
                    .that(languageCases.count { it.kind == CorpusKind.OCR_CORRUPTION })
                    .isAtLeast(4)
            }

        assertThat(cases.map { it.truthCategory }.toSet()).containsAtLeastElementsIn(
            textCategories,
        )
        assertThat(cases.map { it.truthCategory }).containsNoneIn(visualCategories)
    }

    @Test
    fun `synthetic selective precision and coverage remain above regression floors`() {
        val evaluated = evaluate()
        val autoFiled = evaluated.filter { it.predicted != ScreenshotCategory.NOT_SORTED }
        val correctAutoFiled = autoFiled.count { it.predicted == it.case.truthCategory }
        val selectivePrecision = ratio(correctAutoFiled, autoFiled.size)

        val labelledPositives = evaluated.count {
            it.case.truthCategory != ScreenshotCategory.NOT_SORTED
        }
        val coveredPositives = evaluated.count {
            it.predicted == it.case.truthCategory &&
                it.predicted != ScreenshotCategory.NOT_SORTED
        }
        val coverage = ratio(coveredPositives, labelledPositives)

        val sensitiveCategories = listOf(
            ScreenshotCategory.OTP_CODES,
            ScreenshotCategory.WIFI_PASSWORDS,
            ScreenshotCategory.PAYMENTS,
            ScreenshotCategory.GOVERNMENT_IDS,
        )
        val sensitivePrecision = sensitiveCategories.associateWith { category ->
            val predicted = autoFiled.filter { it.predicted == category }
            assertWithMessage("No auto-filed synthetic regression cases for $category")
                .that(predicted).isNotEmpty()
            ratio(
                predicted.count { it.case.truthCategory == category },
                predicted.size,
            )
        }

        val confusion = evaluated.groupingBy {
            ConfusionCell(expected = it.case.truthCategory, actual = it.predicted)
        }.eachCount()
        assertThat(confusion.values.sum()).isEqualTo(evaluated.size)
        textCategories.forEach { category ->
            assertWithMessage("No labelled synthetic cases for $category")
                .that(evaluated.any { it.case.truthCategory == category })
                .isTrue()
            assertWithMessage("No covered true positive for $category")
                .that(
                    evaluated.any {
                        it.case.truthCategory == category && it.predicted == category
                    },
                ).isTrue()
        }
        assertThat(evaluated.map { it.predicted }).containsNoneIn(visualCategories)

        val report = buildString {
            appendLine("Synthetic locked regression corpus: ${evaluated.size} cases")
            appendLine("Synthetic selective precision: ${percent(selectivePrecision)}")
            appendLine("Synthetic positive coverage: ${percent(coverage)}")
            sensitivePrecision.forEach { (category, precision) ->
                appendLine("Synthetic $category precision: ${percent(precision)}")
            }
            appendLine("Synthetic confusion matrix inputs:")
            confusion.entries
                .sortedWith(
                    compareBy<Map.Entry<ConfusionCell, Int>>(
                        { it.key.expected.name },
                        { it.key.actual.name },
                    ),
                )
                .forEach { (cell, count) ->
                    appendLine("${cell.expected} -> ${cell.actual}: $count")
                }
        }
        println(report)

        assertWithMessage(report).that(selectivePrecision).isAtLeast(0.95)
        sensitivePrecision.forEach { (category, precision) ->
            assertWithMessage("$category\n$report").that(precision).isAtLeast(0.98)
        }
        // These floors only guard this authored corpus against regression. They are
        // not calibrated production metrics. Damaged positives may abstain.
        assertWithMessage(report).that(coverage).isAtLeast(0.75)
    }

    private fun evaluate(): List<EvaluatedCase> =
        SyntheticClassifierRegressionCorpus.cases.map { case ->
            EvaluatedCase(case, classifier.classify(case.text).category)
        }

    private fun ratio(numerator: Int, denominator: Int): Double =
        if (denominator == 0) 0.0 else numerator.toDouble() / denominator

    private fun percent(value: Double): String =
        String.format(Locale.US, "%.1f%%", value * 100.0)

    private data class EvaluatedCase(
        val case: SyntheticRegressionCase,
        val predicted: ScreenshotCategory,
    )

    private data class ConfusionCell(
        val expected: ScreenshotCategory,
        val actual: ScreenshotCategory,
    )
}
