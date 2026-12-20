package com.shelfie.core.media

import com.shelfie.core.classify.ImageQuality
import com.shelfie.core.database.entity.ScreenshotEntity
import kotlin.math.abs
import kotlin.math.max

/** The persisted signals needed for pure duplicate-component analysis. */
internal data class DuplicateFingerprint(
    val id: Long,
    val perceptualHash: String,
    val width: Int,
    val height: Int,
)

internal data class DuplicateMatchResult(
    val components: List<List<Long>>,
    /** True when the conservative identical-dHash fallback omitted more near-hash work. */
    val comparisonLimitReached: Boolean,
    /** Hash-pair and aspect-cluster comparisons completed before returning. */
    val comparisonsPerformed: Int,
)

/**
 * Pure duplicate matching and keeper policy.
 *
 * Identical dHash rows are connected without a comparison cap. Near hashes use six
 * disjoint bit bands: two 64-bit hashes at Hamming distance five or less must
 * share at least one band, so unrelated hash pairs never need comparing. A
 * deterministic shared budget protects pathological libraries where hashes or
 * aspect clusters collide. The budget counts both each distinct hash pair and
 * every cross-hash aspect-cluster check. If it is exhausted, identical-dHash
 * components remain available and unexamined near-hash edges are omitted. This
 * can miss a suggestion, but it cannot create an unsafe one.
 */
internal object DuplicateAnalysis {

    /** Allows uniform resizing and small crops while rejecting different screen shapes. */
    const val ASPECT_RATIO_RELATIVE_TOLERANCE = 0.05

    /** Maximum hash-pair plus aspect-cluster checks in one cleanup analysis. */
    const val MAX_NEAR_COMPARISONS = 250_000

    private val bandWidths: IntArray = run {
        val bandCount = ImageQuality.NEAR_DUPLICATE_DISTANCE + 1
        val baseWidth = ULong.SIZE_BITS / bandCount
        val remainder = ULong.SIZE_BITS % bandCount
        IntArray(bandCount) { index -> baseWidth + if (index < remainder) 1 else 0 }
    }

    /**
     * True when both dimensions describe the same shape within the documented
     * tolerance. There is deliberately no resolution-ratio limit: a uniformly
     * resized copy is still the same screenshot.
     */
    fun dimensionsCompatible(
        firstWidth: Int,
        firstHeight: Int,
        secondWidth: Int,
        secondHeight: Int,
    ): Boolean {
        if (firstWidth <= 0 || firstHeight <= 0 || secondWidth <= 0 || secondHeight <= 0) {
            return false
        }

        // Cross multiplication compares width/height without early floating-point
        // division. Positive Int products fit in a signed Long.
        val firstCross = firstWidth.toLong() * secondHeight.toLong()
        val secondCross = secondWidth.toLong() * firstHeight.toLong()
        val relativeDifference = abs(firstCross - secondCross).toDouble() /
            max(firstCross, secondCross).toDouble()
        return relativeDifference <= ASPECT_RATIO_RELATIVE_TOLERANCE
    }

    /**
     * Returns deterministic connected components with at least two members.
     * Connected components, rather than one-hop folding, preserve transitivity:
     * when A resembles B and B resembles C, all three belong to one review group
     * as long as the component's dimensions remain compatible.
     */
    fun connectedComponents(
        candidates: List<DuplicateFingerprint>,
        maxNearComparisons: Int = MAX_NEAR_COMPARISONS,
    ): DuplicateMatchResult {
        require(maxNearComparisons >= 0) { "Comparison limit must be non-negative" }

        val entries = candidates
            .sortedBy(DuplicateFingerprint::id)
            .distinctBy(DuplicateFingerprint::id)
            .mapNotNull { candidate ->
                val hash = candidate.perceptualHash.toULongOrNull(16) ?: return@mapNotNull null
                if (!hasUsableDimensions(candidate)) return@mapNotNull null
                Entry(
                    fingerprint = candidate,
                    hash = hash,
                    aspectRatio = candidate.width.toDouble() / candidate.height.toDouble(),
                )
            }
        if (entries.size < 2) {
            return DuplicateMatchResult(
                components = emptyList(),
                comparisonLimitReached = false,
                comparisonsPerformed = 0,
            )
        }

        val unionFind = UnionFind(
            DoubleArray(entries.size) { index -> entries[index].aspectRatio },
        )
        val hashGroups = entries.indices
            .groupBy { index -> entries[index].hash }
            .toSortedMap()
            .map { (hash, indices) ->
                HashGroup(
                    hash = hash,
                    clusters = connectExactHashClusters(entries, indices, unionFind),
                )
            }

        val candidateBuckets = sortedMapOf<Int, MutableList<Int>>()
        hashGroups.forEachIndexed { hashIndex, group ->
            bandKeys(group.hash).forEach { key ->
                candidateBuckets.getOrPut(key) { mutableListOf() } += hashIndex
            }
        }

        val seenPairs = HashSet<Long>()
        val comparisonBudget = ComparisonBudget(maxNearComparisons)
        var limitReached = false

        bucketLoop@ for (hashIndices in candidateBuckets.values) {
            for (leftOffset in 0 until hashIndices.lastIndex) {
                val leftIndex = hashIndices[leftOffset]
                for (rightOffset in leftOffset + 1..hashIndices.lastIndex) {
                    val rightIndex = hashIndices[rightOffset]
                    val pairKey = pairKey(leftIndex, rightIndex)
                    if (!seenPairs.add(pairKey)) continue

                    if (!comparisonBudget.tryConsume()) {
                        limitReached = true
                        break@bucketLoop
                    }

                    val left = hashGroups[leftIndex]
                    val right = hashGroups[rightIndex]
                    if ((left.hash xor right.hash).countOneBits() >
                        ImageQuality.NEAR_DUPLICATE_DISTANCE
                    ) {
                        continue
                    }

                    if (!connectCompatibleClusters(
                            first = left.clusters,
                            second = right.clusters,
                            unionFind = unionFind,
                            comparisonBudget = comparisonBudget,
                        )
                    ) {
                        limitReached = true
                        break@bucketLoop
                    }
                }
            }
        }

        val components = entries.indices
            .groupBy(unionFind::find)
            .values
            .map { indices -> indices.map { entries[it].fingerprint.id }.sorted() }
            .filter { it.size > 1 }
            .sortedWith(compareBy<List<Long>> { it.first() }.thenBy { it.size })

        return DuplicateMatchResult(
            components = components,
            comparisonLimitReached = limitReached,
            comparisonsPerformed = comparisonBudget.consumed,
        )
    }

    /**
     * Picks the safest retained copy. A member whose complete bytes were read is
     * always preferred over an unreadable or only partially read member. Within
     * the same readability class, sharpness, pixels, bytes, age, and id retain the
     * original deterministic policy.
     */
    fun recommendedKeeper(
        candidates: List<ScreenshotEntity>,
        readableMemberIds: Set<Long> = emptySet(),
    ): ScreenshotEntity {
        require(candidates.isNotEmpty()) { "A duplicate group must have a member" }
        return candidates.minWith(
            compareByDescending<ScreenshotEntity> { it.id in readableMemberIds }
                .thenByDescending { candidate ->
                    candidate.blurScore?.takeIf { it.isFinite() } ?: Float.NEGATIVE_INFINITY
                }
                .thenByDescending(::pixelCount)
                .thenByDescending { it.sizeBytes.coerceAtLeast(0L) }
                .thenBy(ScreenshotEntity::dateAdded)
                .thenBy(ScreenshotEntity::id),
        )
    }

    private fun hasUsableDimensions(candidate: DuplicateFingerprint): Boolean =
        candidate.width > 0 && candidate.height > 0

    private fun pixelCount(candidate: ScreenshotEntity): Long =
        candidate.width.coerceAtLeast(0).toLong() * candidate.height.coerceAtLeast(0).toLong()

    /** Splits a hash into clusters whose full aspect-ratio span is compatible. */
    private fun connectExactHashClusters(
        entries: List<Entry>,
        indices: List<Int>,
        unionFind: UnionFind,
    ): List<AspectCluster> {
        val sorted = indices.sortedWith(
            compareBy<Int> { entries[it].aspectRatio }
                .thenBy { entries[it].fingerprint.id },
        )
        if (sorted.isEmpty()) return emptyList()

        val clusters = mutableListOf<AspectCluster>()
        var representative = sorted.first()
        var minimum = entries[representative].aspectRatio
        var maximum = minimum

        for (current in sorted.drop(1)) {
            val currentRatio = entries[current].aspectRatio
            if (aspectRatiosCompatible(minimum, currentRatio)) {
                unionFind.union(representative, current)
                maximum = currentRatio
            } else {
                clusters += AspectCluster(representative, minimum, maximum)
                representative = current
                minimum = currentRatio
                maximum = currentRatio
            }
        }
        clusters += AspectCluster(representative, minimum, maximum)
        return clusters
    }

    private fun connectCompatibleClusters(
        first: List<AspectCluster>,
        second: List<AspectCluster>,
        unionFind: UnionFind,
        comparisonBudget: ComparisonBudget,
    ): Boolean {
        for (left in first) {
            for (right in second) {
                if (!comparisonBudget.tryConsume()) return false
                if (clusterRangesCompatible(left, right)) {
                    unionFind.union(left.representative, right.representative)
                }
            }
        }
        return true
    }

    private fun clusterRangesCompatible(first: AspectCluster, second: AspectCluster): Boolean =
        aspectRatiosCompatible(
            minOf(first.minimum, second.minimum),
            maxOf(first.maximum, second.maximum),
        )

    private fun aspectRatiosCompatible(first: Double, second: Double): Boolean =
        abs(first - second) / max(first, second) <= ASPECT_RATIO_RELATIVE_TOLERANCE

    /**
     * Splits all 64 bits into distance+1 disjoint bands. By the pigeonhole
     * principle, hashes within the configured distance share one complete band.
     */
    private fun bandKeys(hash: ULong): IntArray {
        var offset = 0
        return IntArray(bandWidths.size) { bandIndex ->
            val width = bandWidths[bandIndex]
            val mask = (1uL shl width) - 1uL
            val value = ((hash shr offset) and mask).toInt()
            offset += width
            // Twelve value bits fit the largest (11-bit) band and keep band ids apart.
            (bandIndex shl 12) or value
        }
    }

    private fun pairKey(first: Int, second: Int): Long =
        (first.toLong() shl Int.SIZE_BITS) or (second.toLong() and 0xffff_ffffL)

    private data class Entry(
        val fingerprint: DuplicateFingerprint,
        val hash: ULong,
        val aspectRatio: Double,
    )

    private data class HashGroup(
        val hash: ULong,
        val clusters: List<AspectCluster>,
    )

    private data class AspectCluster(
        val representative: Int,
        val minimum: Double,
        val maximum: Double,
    )

    private class ComparisonBudget(private val maximum: Int) {
        var consumed: Int = 0
            private set

        fun tryConsume(): Boolean {
            if (consumed >= maximum) return false
            consumed++
            return true
        }
    }

    private class UnionFind(aspectRatios: DoubleArray) {
        private val parent = IntArray(aspectRatios.size) { it }
        private val rank = ByteArray(aspectRatios.size)
        private val minimumAspectRatio = aspectRatios.copyOf()
        private val maximumAspectRatio = aspectRatios.copyOf()

        fun find(value: Int): Int {
            var root = value
            while (parent[root] != root) root = parent[root]

            var current = value
            while (parent[current] != current) {
                val next = parent[current]
                parent[current] = root
                current = next
            }
            return root
        }

        fun union(first: Int, second: Int) {
            var firstRoot = find(first)
            var secondRoot = find(second)
            if (firstRoot == secondRoot) return

            val combinedMinimum = minOf(
                minimumAspectRatio[firstRoot],
                minimumAspectRatio[secondRoot],
            )
            val combinedMaximum = maxOf(
                maximumAspectRatio[firstRoot],
                maximumAspectRatio[secondRoot],
            )
            if (!aspectRatiosCompatible(combinedMinimum, combinedMaximum)) return

            if (rank[firstRoot] < rank[secondRoot]) {
                val swap = firstRoot
                firstRoot = secondRoot
                secondRoot = swap
            }
            parent[secondRoot] = firstRoot
            minimumAspectRatio[firstRoot] = combinedMinimum
            maximumAspectRatio[firstRoot] = combinedMaximum
            if (rank[firstRoot] == rank[secondRoot]) rank[firstRoot]++
        }
    }
}
