package com.shelfie.core.classify

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.shelfie.core.model.ScreenshotCategory
import java.util.Locale
import org.junit.Test

class ClassifierEvaluationTest {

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
    fun `locked corpus decisions remain stable`() {
        val mismatches = evaluate().filter { it.predicted != it.case.expectedDecision }

        assertWithMessage(
            mismatches.joinToString(
                prefix = "Locked corpus decision mismatches:\n",
                separator = "\n",
            ) { result ->
                "${result.case.id}: expected=${result.case.expectedDecision} " +
                    "actual=${result.predicted} text=${result.case.text.replace('\n', ' ')}"
            },
        ).that(mismatches).isEmpty()
    }

    @Test
    fun `corpus covers required categories languages and failure shapes`() {
        val cases = ClassifierEvaluationCorpus.cases

        assertThat(cases.size).isAtLeast(100)
        assertThat(cases.map { it.id }.toSet()).hasSize(cases.size)
        assertThat(cases.map { it.language }.toSet()).containsExactlyElementsIn(
            CorpusLanguage.entries,
        )
        assertThat(cases.map { it.kind }.toSet()).containsAtLeast(
            CorpusKind.POSITIVE,
            CorpusKind.HARD_NEGATIVE,
            CorpusKind.OCR_CORRUPTION,
            CorpusKind.AMBIGUITY,
            CorpusKind.ABSTENTION,
            CorpusKind.NOT_SORTED,
        )
        assertThat(cases.map { it.truthCategory }.toSet()).containsAtLeastElementsIn(
            textCategories,
        )
        assertThat(cases.map { it.truthCategory }).containsNoneIn(visualCategories)
    }

    @Test
    fun `selective precision and sensitive precision clear release gates`() {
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
            assertWithMessage("No auto-filed evaluation cases for $category")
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
            assertWithMessage("No labelled corpus cases for $category")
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
            appendLine("Classifier evaluation: ${evaluated.size} cases")
            appendLine("Selective precision: ${percent(selectivePrecision)}")
            appendLine("Positive coverage: ${percent(coverage)}")
            sensitivePrecision.forEach { (category, precision) ->
                appendLine("$category precision: ${percent(precision)}")
            }
            appendLine("Confusion matrix inputs:")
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
        // Coverage is measured and bounded rather than forcing uncertain positives
        // into a category. Damaged positives in the corpus intentionally abstain.
        assertWithMessage(report).that(coverage).isAtLeast(0.75)
    }

    private fun evaluate(): List<EvaluatedCase> =
        ClassifierEvaluationCorpus.cases.map { case ->
            EvaluatedCase(case, classifier.classify(case.text).category)
        }

    private fun ratio(numerator: Int, denominator: Int): Double =
        if (denominator == 0) 0.0 else numerator.toDouble() / denominator

    private fun percent(value: Double): String =
        String.format(Locale.US, "%.1f%%", value * 100.0)

    private data class EvaluatedCase(
        val case: ClassifierEvaluationCase,
        val predicted: ScreenshotCategory,
    )

    private data class ConfusionCell(
        val expected: ScreenshotCategory,
        val actual: ScreenshotCategory,
    )
}
