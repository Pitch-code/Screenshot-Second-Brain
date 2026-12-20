package com.shelfie.core.model

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test

class SearchSpecTest {

    @Test
    fun `ordinary blank or punctuation-only text has no criteria`() {
        assertThat(SearchSpec().hasCriteria).isFalse()
        assertThat(SearchSpec(rawText = " -- !!! ").hasCriteria).isFalse()
    }

    @Test
    fun `entity date and scope filters can run without text`() {
        assertThat(SearchSpec(hasLink = true).hasCriteria).isTrue()
        assertThat(SearchSpec(hasAmount = true).hasCriteria).isTrue()
        assertThat(SearchSpec(hasCode = true).hasCriteria).isTrue()
        assertThat(SearchSpec(dateRange = SearchDateRange.LAST_30_DAYS).hasCriteria).isTrue()
        assertThat(
            SearchSpec(scope = ShelfFilter.InFolder(folderId = 42)).hasCriteria,
        ).isTrue()
    }

    @Test
    fun `all shelf filter is not a valid optional scope`() {
        assertThrows(IllegalArgumentException::class.java) {
            SearchSpec(scope = ShelfFilter.All)
        }
    }

    @Test
    fun `date cutoffs are computed as epoch seconds`() {
        val now = 1_800_000_000L

        assertThat(SearchDateRange.ANY.cutoffEpochSeconds(now)).isNull()
        assertThat(SearchDateRange.LAST_7_DAYS.cutoffEpochSeconds(now))
            .isEqualTo(now - 7L * 24L * 60L * 60L)
        assertThat(SearchDateRange.LAST_30_DAYS.cutoffEpochSeconds(now))
            .isEqualTo(now - 30L * 24L * 60L * 60L)
        assertThat(SearchDateRange.LAST_YEAR.cutoffEpochSeconds(now))
            .isEqualTo(now - 365L * 24L * 60L * 60L)
    }
}
