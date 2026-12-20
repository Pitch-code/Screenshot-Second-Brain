package com.shelfie.core.media

import com.google.common.truth.Truth.assertThat
import com.shelfie.core.classify.ImageQuality
import com.shelfie.core.database.entity.ScreenshotEntity
import org.junit.Test

class DuplicateAnalysisTest {

    @Test
    fun `connected components preserve near duplicate transitivity`() {
        val result = DuplicateAnalysis.connectedComponents(
            listOf(
                fingerprint(id = 1, hash = "0000000000000000"),
                // Five bits from A.
                fingerprint(id = 2, hash = "000000000000001f"),
                // One bit from B but six bits from A.
                fingerprint(id = 3, hash = "000000000000003f"),
            ),
        )

        assertThat(result.components).containsExactly(listOf(1L, 2L, 3L))
        assertThat(result.comparisonLimitReached).isFalse()
    }

    @Test
    fun `band search finds distance five across every bit boundary`() {
        repeat(ULong.SIZE_BITS - ImageQuality.NEAR_DUPLICATE_DISTANCE + 1) { start ->
            val changedBits = ((1uL shl ImageQuality.NEAR_DUPLICATE_DISTANCE) - 1uL) shl start
            val result = DuplicateAnalysis.connectedComponents(
                listOf(
                    fingerprint(id = 1, hash = "0000000000000000"),
                    fingerprint(id = 2, hash = changedBits.toString(16).padStart(16, '0')),
                ),
            )

            assertThat(result.components)
                .containsExactly(listOf(1L, 2L))
        }
    }

    @Test
    fun `component output is stable across input permutations`() {
        val candidates = listOf(
            fingerprint(id = 4, hash = "ffffffffffffffff"),
            fingerprint(id = 1, hash = "0000000000000000"),
            fingerprint(id = 3, hash = "000000000000003f"),
            fingerprint(id = 2, hash = "000000000000001f"),
        )
        val expected = DuplicateAnalysis.connectedComponents(candidates).components

        listOf(
            candidates.reversed(),
            listOf(candidates[2], candidates[0], candidates[3], candidates[1]),
            listOf(candidates[1], candidates[3], candidates[0], candidates[2]),
        ).forEach { permutation ->
            assertThat(DuplicateAnalysis.connectedComponents(permutation).components)
                .isEqualTo(expected)
        }
    }

    @Test
    fun `nonzero partial budget keeps completed near work and reports truncation`() {
        val result = DuplicateAnalysis.connectedComponents(
            candidates = listOf(
                fingerprint(id = 1, hash = "0000000000000000"),
                fingerprint(id = 2, hash = "0000000000000000"),
                fingerprint(id = 3, hash = "0000000000000001"),
                fingerprint(id = 4, hash = "0000000000000003"),
            ),
            maxNearComparisons = 2,
        )

        assertThat(result.components).containsExactly(listOf(1L, 2L, 3L))
        assertThat(result.comparisonLimitReached).isTrue()
        assertThat(result.comparisonsPerformed).isEqualTo(2)
    }

    @Test
    fun `dimension compatibility allows uniform resize and rejects different shapes`() {
        assertThat(
            DuplicateAnalysis.dimensionsCompatible(1080, 2400, 720, 1600),
        ).isTrue()
        assertThat(
            DuplicateAnalysis.dimensionsCompatible(1080, 2400, 1080, 2340),
        ).isTrue()

        assertThat(
            DuplicateAnalysis.dimensionsCompatible(1080, 2400, 1080, 1920),
        ).isFalse()
        assertThat(
            DuplicateAnalysis.dimensionsCompatible(1080, 2400, 2400, 1080),
        ).isFalse()
        assertThat(
            DuplicateAnalysis.dimensionsCompatible(0, 2400, 720, 1600),
        ).isFalse()
    }

    @Test
    fun `matching hashes with incompatible dimensions do not form a group`() {
        val result = DuplicateAnalysis.connectedComponents(
            listOf(
                fingerprint(id = 1, hash = "0123456789abcdef", width = 1080, height = 2400),
                fingerprint(id = 2, hash = "0123456789abcdef", width = 1080, height = 1920),
            ),
        )

        assertThat(result.components).isEmpty()
    }

    @Test
    fun `aspect compatibility cannot bridge clearly incompatible endpoints`() {
        val result = DuplicateAnalysis.connectedComponents(
            listOf(
                fingerprint(
                    id = 1,
                    hash = "0123456789abcdef",
                    width = 450,
                    height = 1000,
                ),
                fingerprint(
                    id = 2,
                    hash = "0123456789abcdef",
                    width = 470,
                    height = 1000,
                ),
                fingerprint(
                    id = 3,
                    hash = "0123456789abcdef",
                    width = 490,
                    height = 1000,
                ),
            ),
        )

        assertThat(result.components).containsExactly(listOf(1L, 2L))
    }

    @Test
    fun `comparison cap retains exact hash fallback without unsafe near merge`() {
        val result = DuplicateAnalysis.connectedComponents(
            candidates = listOf(
                fingerprint(id = 1, hash = "0000000000000000"),
                fingerprint(id = 2, hash = "0000000000000000"),
                fingerprint(id = 3, hash = "0000000000000001"),
            ),
            maxNearComparisons = 0,
        )

        assertThat(result.components).containsExactly(listOf(1L, 2L))
        assertThat(result.comparisonLimitReached).isTrue()
    }

    @Test
    fun `aspect cluster products consume the shared comparison budget`() {
        val fingerprints = buildList {
            var id = 1L
            // Each hash has ten mutually incompatible aspect clusters. Without
            // cluster accounting this one hash pair would perform 100 checks.
            repeat(10) { cluster ->
                add(
                    fingerprint(
                        id = id++,
                        hash = "0000000000000000",
                        width = 100 shl cluster,
                        height = 1_000,
                    ),
                )
            }
            repeat(10) { cluster ->
                add(
                    fingerprint(
                        id = id++,
                        hash = "0000000000000001",
                        width = 100 shl cluster,
                        height = 1_000,
                    ),
                )
            }
        }

        val result = DuplicateAnalysis.connectedComponents(
            candidates = fingerprints,
            maxNearComparisons = 10,
        )

        assertThat(result.comparisonLimitReached).isTrue()
        assertThat(result.comparisonsPerformed).isEqualTo(10)
    }

    @Test
    fun `readable member outranks an unreadable higher scoring member`() {
        val keeper = DuplicateAnalysis.recommendedKeeper(
            candidates = listOf(
                entity(id = 1, blur = 500f, width = 2000, height = 3000, size = 9_000),
                entity(id = 2, blur = 1f, width = 100, height = 100, size = 100),
            ),
            readableMemberIds = setOf(2),
        )

        assertThat(keeper.id).isEqualTo(2)
    }

    @Test
    fun `keeper policy orders sharpness pixels size age then stable id`() {
        assertThat(
            DuplicateAnalysis.recommendedKeeper(
                listOf(
                    entity(id = 1, blur = 90f, width = 2000, height = 3000, size = 9_000),
                    entity(id = 2, blur = 100f, width = 100, height = 100, size = 100),
                ),
            ).id,
        ).isEqualTo(2)

        assertThat(
            DuplicateAnalysis.recommendedKeeper(
                listOf(
                    entity(id = 1, blur = 100f, width = 1000, height = 2000, size = 9_000),
                    entity(id = 2, blur = 100f, width = 1200, height = 2400, size = 100),
                ),
            ).id,
        ).isEqualTo(2)

        assertThat(
            DuplicateAnalysis.recommendedKeeper(
                listOf(
                    entity(id = 1, blur = 100f, width = 1000, height = 2000, size = 1_000),
                    entity(id = 2, blur = 100f, width = 1000, height = 2000, size = 2_000),
                ),
            ).id,
        ).isEqualTo(2)

        assertThat(
            DuplicateAnalysis.recommendedKeeper(
                listOf(
                    entity(id = 1, blur = 100f, dateAdded = 200),
                    entity(id = 2, blur = 100f, dateAdded = 100),
                ),
            ).id,
        ).isEqualTo(2)

        assertThat(
            DuplicateAnalysis.recommendedKeeper(
                listOf(
                    entity(id = 2, blur = 100f, dateAdded = 100),
                    entity(id = 1, blur = 100f, dateAdded = 100),
                ),
            ).id,
        ).isEqualTo(1)
    }

    @Test
    fun `missing sharpness ranks below a successful score`() {
        val keeper = DuplicateAnalysis.recommendedKeeper(
            listOf(
                entity(id = 1, blur = null, width = 2000, height = 3000, size = 9_000),
                entity(id = 2, blur = 1f, width = 100, height = 100, size = 100),
            ),
        )

        assertThat(keeper.id).isEqualTo(2)
    }

    private fun fingerprint(
        id: Long,
        hash: String,
        width: Int = 1080,
        height: Int = 2400,
    ) = DuplicateFingerprint(
        id = id,
        perceptualHash = hash,
        width = width,
        height = height,
    )

    private fun entity(
        id: Long,
        blur: Float?,
        width: Int = 1000,
        height: Int = 2000,
        size: Long = 1_000,
        dateAdded: Long = 100,
    ) = ScreenshotEntity(
        id = id,
        mediaStoreId = id,
        uri = "content://media/$id",
        displayName = "Screenshot_$id.png",
        relativePath = "Pictures/Screenshots/",
        dateAdded = dateAdded,
        sizeBytes = size,
        width = width,
        height = height,
        blurScore = blur,
    )
}
