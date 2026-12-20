package com.shelfie.core.media

import com.shelfie.core.classify.ImageQuality
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.database.entity.toDomain
import com.shelfie.core.model.Screenshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** Hard limits for one cleanup analysis. */
internal data class CleanupAnalysisLimits(
    val maxNearComparisons: Int = DuplicateAnalysis.MAX_NEAR_COMPARISONS,
    val maxDigestMembersPerGroup: Int = 100,
    val maxTotalDigestMembers: Int = 1_000,
    val maxDigestBytesPerFile: Long = 64L * 1024 * 1024,
    val maxTotalDigestBytes: Long = 256L * 1024 * 1024,
) {
    init {
        require(maxNearComparisons >= 0) { "Comparison limit must be non-negative" }
        require(maxDigestMembersPerGroup >= 0) {
            "Per-group digest member limit must be non-negative"
        }
        require(maxTotalDigestMembers >= 0) {
            "Total digest member limit must be non-negative"
        }
        require(maxDigestBytesPerFile >= 0) {
            "Per-file digest byte limit must be non-negative"
        }
        require(maxTotalDigestBytes >= 0) {
            "Total digest byte limit must be non-negative"
        }
    }
}

/**
 * Finds screenshots worth reviewing for deletion.
 *
 * Cleanup is the second retention hook after search: people install to find
 * things and stay because the app keeps giving them storage back. The figures
 * shown must be honest and the selection conservative. One wrongly deleted image
 * produces a one-star review that never goes away.
 */
@Singleton
class CleanupAnalyzer @Inject constructor(
    private val dao: ScreenshotDao,
    private val contentDigestService: ContentDigestService,
) {

    suspend fun analyze(
        nowSeconds: Long = System.currentTimeMillis() / 1000,
    ): CleanupReport = analyze(nowSeconds, CleanupAnalysisLimits())

    /** Test seam for exercising hard work limits without a pathological database. */
    internal suspend fun analyze(
        nowSeconds: Long,
        limits: CleanupAnalysisLimits,
    ): CleanupReport = withContext(Dispatchers.Default) {
        val duplicates = findDuplicateGroups(limits)
        val blurry = dao.blurryScreenshots(ImageQuality.BLUR_VARIANCE_THRESHOLD.toFloat())
            .map(ScreenshotEntity::toDomain)
        val reviewCutoff = nowSeconds - OLDER_THRESHOLD_SECONDS
        val older = dao.olderNotRecentlyOpened(
            olderThan = reviewCutoff,
            notOpenedSince = reviewCutoff,
        ).map(ScreenshotEntity::toDomain)

        CleanupReport(
            duplicateGroups = duplicates.groups,
            blurry = blurry,
            olderScreenshots = older,
            comparisonLimitReached = duplicates.comparisonLimitReached,
        )
    }

    /**
     * Builds deterministic perceptual connected components, then performs bounded
     * full-content reads only for their members. A component is exact only when
     * every member reaches EOF and every complete SHA-256 digest is the same.
     */
    private suspend fun findDuplicateGroups(
        limits: CleanupAnalysisLimits,
    ): DuplicateGroupAnalysis {
        val candidates = dao.duplicateCandidates()
        if (candidates.size < 2) return DuplicateGroupAnalysis(emptyList(), false)

        val entitiesById = candidates.associateBy(ScreenshotEntity::id)
        val matches = DuplicateAnalysis.connectedComponents(
            candidates = candidates.mapNotNull { candidate ->
                val hash = candidate.perceptualHash ?: return@mapNotNull null
                DuplicateFingerprint(
                    id = candidate.id,
                    perceptualHash = hash,
                    width = candidate.width,
                    height = candidate.height,
                )
            },
            maxNearComparisons = limits.maxNearComparisons,
        )
        val verificationBudget = VerificationBudget(limits)

        val groups = buildList {
            for (componentIds in matches.components) {
                val entities = componentIds.mapNotNull(entitiesById::get)
                if (entities.size < 2) continue

                val verification = verifyContent(entities, verificationBudget)
                val keeper = DuplicateAnalysis.recommendedKeeper(
                    candidates = entities,
                    readableMemberIds = verification.readableMemberIds,
                )
                val members = entities
                    .sortedWith(compareBy<ScreenshotEntity> { it.dateAdded }.thenBy { it.id })
                    .map(ScreenshotEntity::toDomain)

                add(
                    DuplicateGroup(
                        id = componentIds.first(),
                        kind = verification.kind,
                        keep = keeper.toDomain(),
                        allMembers = members,
                        readableMemberIds = verification.readableMemberIds,
                        verificationLimitReached = verification.limitReached,
                    ),
                )
            }
        }

        return DuplicateGroupAnalysis(
            groups = groups,
            comparisonLimitReached = matches.comparisonLimitReached,
        )
    }

    private suspend fun verifyContent(
        members: List<ScreenshotEntity>,
        budget: VerificationBudget,
    ): ContentVerification {
        val readableIds = linkedSetOf<Long>()
        var sharedDigest: String? = null
        var allDigestsMatch = true
        var allMembersComplete = true
        var limitReached = members.size > budget.limits.maxDigestMembersPerGroup
        var attemptedInGroup = 0

        for (member in members) {
            if (attemptedInGroup >= budget.limits.maxDigestMembersPerGroup) {
                allMembersComplete = false
                break
            }
            if (!budget.canAttemptMember()) {
                allMembersComplete = false
                limitReached = true
                break
            }

            val maxBytes = budget.maxBytesForNextFile()
            if (maxBytes <= 0L) {
                allMembersComplete = false
                limitReached = true
                break
            }

            attemptedInGroup++
            budget.startMember()
            val rawResult = try {
                contentDigestService.sha256(
                    uriOrPath = member.localThumbnailPath ?: member.uri,
                    maxBytes = maxBytes,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Third-party or test implementations cannot report progress when
                // they throw. Charge the full allowance so failures cannot bypass
                // the analysis-wide byte budget.
                ContentDigestResult.Unavailable(bytesRead = maxBytes)
            }

            val result = if (rawResult.bytesRead in 0..maxBytes) {
                rawResult
            } else {
                // A service implementation that violates its bound cannot provide
                // exact proof. Charge the whole allowance and fail closed.
                ContentDigestResult.LimitReached(maxBytes)
            }
            budget.recordBytes(result.bytesRead)

            when (result) {
                is ContentDigestResult.Complete -> {
                    readableIds += member.id
                    if (sharedDigest == null) {
                        sharedDigest = result.digest
                    } else if (sharedDigest != result.digest) {
                        allDigestsMatch = false
                    }
                }

                is ContentDigestResult.LimitReached -> {
                    allMembersComplete = false
                    limitReached = true
                }

                is ContentDigestResult.Unavailable -> allMembersComplete = false
            }
        }

        if (attemptedInGroup < members.size) allMembersComplete = false
        val kind = if (
            allMembersComplete &&
            allDigestsMatch &&
            sharedDigest != null &&
            readableIds.size == members.size
        ) {
            DuplicateKind.EXACT
        } else {
            DuplicateKind.NEAR
        }

        return ContentVerification(
            kind = kind,
            readableMemberIds = readableIds,
            limitReached = limitReached,
        )
    }

    private companion object {
        /** Six months. Null usage means only "not opened since v6 tracking began". */
        const val OLDER_THRESHOLD_SECONDS = 182L * 24 * 60 * 60
    }

    private data class DuplicateGroupAnalysis(
        val groups: List<DuplicateGroup>,
        val comparisonLimitReached: Boolean,
    )

    private data class ContentVerification(
        val kind: DuplicateKind,
        val readableMemberIds: Set<Long>,
        val limitReached: Boolean,
    )

    private class VerificationBudget(val limits: CleanupAnalysisLimits) {
        private var attemptedMembers = 0
        private var consumedBytes = 0L

        fun canAttemptMember(): Boolean =
            attemptedMembers < limits.maxTotalDigestMembers &&
                consumedBytes < limits.maxTotalDigestBytes

        fun maxBytesForNextFile(): Long = minOf(
            limits.maxDigestBytesPerFile,
            limits.maxTotalDigestBytes - consumedBytes,
        )

        fun startMember() {
            attemptedMembers++
        }

        fun recordBytes(count: Long) {
            consumedBytes += count
        }
    }
}

enum class DuplicateKind {
    /** Every member was read successfully and had one shared SHA-256 digest. */
    EXACT,

    /** Visually related, or exact-content verification could not be completed. */
    NEAR,
}

/**
 * One connected set of duplicate candidates.
 *
 * [id] depends only on component membership, never on the current keeper.
 * [removable] is always derived from [allMembers], so changing the keeper cannot
 * accidentally leave that member available for deletion.
 */
data class DuplicateGroup(
    val id: Long,
    val kind: DuplicateKind,
    val keep: Screenshot,
    val allMembers: List<Screenshot>,
    /** Members whose complete local bytes were read during exact verification. */
    val readableMemberIds: Set<Long> = emptySet(),
    /** True when a member or byte budget prevented complete verification. */
    val verificationLimitReached: Boolean = false,
) {
    init {
        require(allMembers.size > 1) { "A duplicate group needs at least two members" }
        require(allMembers.map(Screenshot::id).distinct().size == allMembers.size) {
            "Duplicate group members must have unique ids"
        }
        require(allMembers.any { it.id == keep.id }) { "Keeper must belong to its group" }
        require(readableMemberIds.all { readableId ->
            allMembers.any { it.id == readableId }
        }) { "Readable ids must belong to their duplicate group" }
    }

    val removable: List<Screenshot>
        get() = allMembers.filterNot { it.id == keep.id }

    val reclaimableBytes: Long
        get() = removable.sumOf { it.sizeBytes }

    fun keeping(memberId: Long): DuplicateGroup {
        val member = allMembers.firstOrNull { it.id == memberId } ?: return this
        return copy(keep = member)
    }
}

data class CleanupReport(
    val duplicateGroups: List<DuplicateGroup> = emptyList(),
    val blurry: List<Screenshot> = emptyList(),
    val olderScreenshots: List<Screenshot> = emptyList(),
    /** Near-hash or aspect-cluster work was omitted after the comparison budget. */
    val comparisonLimitReached: Boolean = false,
) {
    val duplicateCount: Int
        get() = duplicateGroups.sumOf { it.removable.size }

    val duplicateBytes: Long
        get() = duplicateGroups.sumOf { it.reclaimableBytes }

    val blurryBytes: Long
        get() = blurry.sumOf { it.sizeBytes }

    val olderBytes: Long
        get() = olderScreenshots.sumOf { it.sizeBytes }

    /** Exact verification was bounded; affected groups remain conservatively NEAR. */
    val verificationLimitReached: Boolean
        get() = duplicateGroups.any(DuplicateGroup::verificationLimitReached)

    /** Unique screenshot count across overlapping cleanup categories. */
    val totalCandidateCount: Int
        get() = uniqueCandidates().size

    /** Unique bytes across overlapping cleanup categories. */
    val totalReclaimableBytes: Long
        get() = uniqueCandidates().sumOf { it.sizeBytes }

    /**
     * Truncated similarity analysis is not an empty result. The UI must explain
     * that suggestions may be missing instead of claiming that no duplicates exist.
     */
    val isEmpty: Boolean
        get() = !comparisonLimitReached &&
            duplicateGroups.isEmpty() &&
            blurry.isEmpty() &&
            olderScreenshots.isEmpty()

    fun keeping(groupId: Long, memberId: Long): CleanupReport = copy(
        duplicateGroups = duplicateGroups.map { group ->
            if (group.id == groupId) group.keeping(memberId) else group
        },
    )

    private fun uniqueCandidates(): List<Screenshot> = (
        duplicateGroups.flatMap(DuplicateGroup::removable) + blurry + olderScreenshots
        ).distinctBy(Screenshot::id)
}
