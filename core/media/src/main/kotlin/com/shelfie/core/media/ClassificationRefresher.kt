package com.shelfie.core.media

import com.shelfie.core.classify.ScreenshotClassifier
import com.shelfie.core.classify.UserRule
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.datastore.StoredRule
import com.shelfie.core.datastore.UserRuleStore
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Re-runs classification against stored OCR text without decoding an image or
 * changing the text pipeline.
 *
 * Each bounded page holds [RuleMutationCoordinator]'s lock while it loads the
 * latest rules, classifies, and commits. DAO predicates admit only live INDEXED
 * rows and repeat that state at write time, so an indexing claim, deletion, manual
 * move, or visual repair that races this work wins. Partial pages are safe: every
 * successful row advances its classifier version and the next pass resumes with
 * the remaining rows.
 */
@Singleton
class ClassificationRefresher @Inject constructor(
    private val dao: ScreenshotDao,
    private val classifier: ScreenshotClassifier,
    private val ruleStore: UserRuleStore,
    private val ruleMutationCoordinator: RuleMutationCoordinator,
) {

    suspend fun refreshBatch(limit: Int): ClassificationRefreshResult {
        require(limit > 0) { "limit must be positive" }

        return ruleMutationCoordinator.withRuleLock {
            val normalizedVisualRows = dao.normalizeLegacyVisualClassifications(
                ScreenshotClassifier.VERSION,
            )
            val rules = ruleStore.current().map(::toUserRule)
            val candidates = dao.nextClassificationRefreshCandidates(
                classifierVersion = ScreenshotClassifier.VERSION,
                limit = limit,
            )

            var refreshedRows = 0
            candidates.forEach { candidate ->
                val result = classifier.classify(candidate.text, rules)
                refreshedRows += dao.updateClassificationOnly(
                    id = candidate.id,
                    category = result.category,
                    confidence = result.confidence.toFloat(),
                    categorySource = result.source,
                    categoryScore = result.rawScore.toFloat(),
                    categoryMargin = result.scoreMargin.toFloat(),
                    matchedRuleId = result.matchedRuleId,
                    classifierVersion = result.classifierVersion,
                    primaryValue = result.primaryValue,
                    primaryAction = result.primaryAction,
                )
            }

            ClassificationRefreshResult(
                refreshedRows = refreshedRows,
                normalizedVisualRows = normalizedVisualRows,
                workMayRemain = dao.classificationRefreshCandidateCount(
                    ScreenshotClassifier.VERSION,
                ) > 0,
            )
        }
    }

    private fun toUserRule(rule: StoredRule) = UserRule(
        id = rule.id,
        keyword = rule.keyword,
        category = rule.category,
        enabled = rule.enabled,
    )
}

data class ClassificationRefreshResult(
    val refreshedRows: Int,
    val normalizedVisualRows: Int,
    val workMayRemain: Boolean,
)
