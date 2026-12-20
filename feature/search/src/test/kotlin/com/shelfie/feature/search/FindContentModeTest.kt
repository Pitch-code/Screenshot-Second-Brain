package com.shelfie.feature.search

import com.google.common.truth.Truth.assertThat
import com.shelfie.core.model.SearchDateRange
import com.shelfie.core.model.ScreenshotCategory
import com.shelfie.core.model.ShelfFilter
import org.junit.Test

class FindContentModeTest {

    private val scope = ShelfFilter.Category(ScreenshotCategory.DOCUMENTS)

    @Test
    fun `scope alone routes only to scoped browse`() {
        val mode = findContentMode(
            rawText = "",
            scope = scope,
            filters = SearchFilterState(),
        )

        assertThat(mode).isEqualTo(FindContentMode.ScopedBrowse(scope))
        assertThat(mode).isNotInstanceOf(FindContentMode.Search::class.java)
    }

    @Test
    fun `usable text routes only to search and preserves scope and raw text`() {
        val mode = findContentMode(
            rawText = "  Invoice #42  ",
            scope = scope,
            filters = SearchFilterState(),
        )

        assertThat(mode).isInstanceOf(FindContentMode.Search::class.java)
        val spec = (mode as FindContentMode.Search).spec
        assertThat(spec.rawText).isEqualTo("  Invoice #42  ")
        assertThat(spec.scope).isEqualTo(scope)
    }

    @Test
    fun `punctuation-only text does not hide scoped browse`() {
        val mode = findContentMode(
            rawText = " -- !!! ",
            scope = scope,
            filters = SearchFilterState(),
        )

        assertThat(mode).isEqualTo(FindContentMode.ScopedBrowse(scope))
    }

    @Test
    fun `structured filter routes only to search without text`() {
        val filters = SearchFilterState(
            dateRange = SearchDateRange.LAST_30_DAYS,
            hasAmount = true,
        )

        val mode = findContentMode(rawText = "", scope = scope, filters = filters)

        assertThat(mode).isInstanceOf(FindContentMode.Search::class.java)
        val spec = (mode as FindContentMode.Search).spec
        assertThat(spec.scope).isEqualTo(scope)
        assertThat(spec.dateRange).isEqualTo(SearchDateRange.LAST_30_DAYS)
        assertThat(spec.hasAmount).isTrue()
    }

    @Test
    fun `clearing text and structured filters resumes scoped browse`() {
        val searching = findContentMode(
            rawText = "invoice",
            scope = scope,
            filters = SearchFilterState(hasLink = true),
        )
        val resumed = findContentMode(
            rawText = "",
            scope = scope,
            filters = SearchFilterState(),
        )

        assertThat(searching).isInstanceOf(FindContentMode.Search::class.java)
        assertThat(resumed).isEqualTo(FindContentMode.ScopedBrowse(scope))
    }

    @Test
    fun `active count treats date as one and counts each entity toggle`() {
        assertThat(SearchFilterState().activeCount).isEqualTo(0)
        assertThat(
            SearchFilterState(
                dateRange = SearchDateRange.LAST_7_DAYS,
                hasLink = true,
                hasAmount = true,
                hasCode = true,
            ).activeCount,
        ).isEqualTo(4)
    }

    @Test
    fun `entity toggle changes active count and paging mode`() {
        val inactive = SearchFilterState()
        val active = inactive.copy(hasCode = true)
        val cleared = active.copy(hasCode = false)

        assertThat(inactive.activeCount).isEqualTo(0)
        assertThat(findContentMode("", scope, inactive))
            .isEqualTo(FindContentMode.ScopedBrowse(scope))
        assertThat(active.activeCount).isEqualTo(1)
        assertThat(findContentMode("", scope, active))
            .isInstanceOf(FindContentMode.Search::class.java)
        assertThat(cleared.activeCount).isEqualTo(0)
        assertThat(findContentMode("", scope, cleared))
            .isEqualTo(FindContentMode.ScopedBrowse(scope))
    }
}
