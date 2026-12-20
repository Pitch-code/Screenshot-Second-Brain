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
    ): CleanupReport = withContext(Dispatchers.Default) {
        val duplicates = findDuplicateGroups()
        val blurry = dao.blurryScreenshots(ImageQuality.BLUR_VARIANCE_THRESHOLD.toFloat())
            .map(ScreenshotEntity::toDomain)
        val older = dao.olderThan(nowSeconds - OLDER_THRESHOLD_SECONDS)
            .map(ScreenshotEntity::toDomain)

        CleanupReport(
            duplicateGroups = duplicates,
            blurry = blurry,
            olderScreenshots = older,
        )
    }

    /**
     * Builds deterministic perceptual connected components, then reads full file
     * bytes only for members of those components. A component is exact only when
     * every read succeeds and every SHA-256 digest is the same.
     */
    private suspend fun findDuplicateGroups(): List<DuplicateGroup> {
        val candidates = dao.duplicateCandidates()
        if (candidates.size < 2) return emptyList()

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
        )

        return buildList {
            for (componentIds in matches.components) {
                val entities = componentIds.mapNotNull(entitiesById::get)
                if (entities.size < 2) continue

                val keeper = DuplicateAnalysis.recommendedKeeper(entities)
                val members = entities
                    .sortedWith(compareBy<ScreenshotEntity> { it.dateAdded }.thenBy { it.id })
                    .map(ScreenshotEntity::toDomain)

                add(
                    DuplicateGroup(
                        id = componentIds.first(),
                        kind = classifyKind(entities),
                        keep = keeper.toDomain(),
                        allMembers = members,
                    ),
                )
            }
        }
    }

    private suspend fun classifyKind(members: List<ScreenshotEntity>): DuplicateKind {
        var sharedDigest: String? = null
        for (member in members) {
            val digest = try {
                contentDigestService.sha256(member.localThumbnailPath ?: member.uri)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            } ?: return DuplicateKind.NEAR

            if (sharedDigest == null) {
                sharedDigest = digest
            } else if (digest != sharedDigest) {
                return DuplicateKind.NEAR
            }
        }
        return if (sharedDigest != null) DuplicateKind.EXACT else DuplicateKind.NEAR
    }

    private companion object {
        /** Six months. Open tracking does not exist, so age is the only claim made. */
        const val OLDER_THRESHOLD_SECONDS = 182L * 24 * 60 * 60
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
) {
    init {
        require(allMembers.size > 1) { "A duplicate group needs at least two members" }
        require(allMembers.map(Screenshot::id).distinct().size == allMembers.size) {
            "Duplicate group members must have unique ids"
        }
        require(allMembers.any { it.id == keep.id }) { "Keeper must belong to its group" }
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
) {
    val duplicateCount: Int
        get() = duplicateGroups.sumOf { it.removable.size }

    val duplicateBytes: Long
        get() = duplicateGroups.sumOf { it.reclaimableBytes }

    val blurryBytes: Long
        get() = blurry.sumOf { it.sizeBytes }

    val olderBytes: Long
        get() = olderScreenshots.sumOf { it.sizeBytes }

    /** Unique screenshot count across overlapping cleanup categories. */
    val totalCandidateCount: Int
        get() = uniqueCandidates().size

    /** Unique bytes across overlapping cleanup categories. */
    val totalReclaimableBytes: Long
        get() = uniqueCandidates().sumOf { it.sizeBytes }

    val isEmpty: Boolean
        get() = duplicateGroups.isEmpty() && blurry.isEmpty() && olderScreenshots.isEmpty()

    fun keeping(groupId: Long, memberId: Long): CleanupReport = copy(
        duplicateGroups = duplicateGroups.map { group ->
            if (group.id == groupId) group.keeping(memberId) else group
        },
    )

    private fun uniqueCandidates(): List<Screenshot> = (
        duplicateGroups.flatMap(DuplicateGroup::removable) + blurry + olderScreenshots
        ).distinctBy(Screenshot::id)
}
