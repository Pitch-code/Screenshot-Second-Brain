package com.shelfie.core.model

/**
 * Everything that narrows a Find search.
 *
 * [rawText] remains the text the person entered so snippets and highlights never
 * include labels from the structured filters. A scope is optional and may only be
 * a folder or category; [ShelfFilter.All] is represented by `null`.
 *
 * Entity filters inspect conservative patterns in stored OCR text. They do not
 * describe the screenshot's source app or guarantee that the underlying image
 * contains machine-readable metadata.
 */
data class SearchSpec(
    val rawText: String = "",
    val scope: ShelfFilter? = null,
    val dateRange: SearchDateRange = SearchDateRange.ANY,
    val hasLink: Boolean = false,
    val hasAmount: Boolean = false,
    val hasCode: Boolean = false,
) {
    init {
        require(scope == null || scope is ShelfFilter.Category || scope is ShelfFilter.InFolder) {
            "Search scope must be a folder, category, or null"
        }
    }

    /** True when a structured filter, excluding text, is active. */
    val hasStructuredFilters: Boolean
        get() = scope != null || dateRange != SearchDateRange.ANY ||
            hasLink || hasAmount || hasCode

    /**
     * Whether this spec can produce a search query.
     *
     * Punctuation-only text has no searchable tokens, so it behaves like blank
     * input. Structured filters can still run without text.
     */
    val hasCriteria: Boolean
        get() = SearchQuery.tokenize(rawText).isNotEmpty() || hasStructuredFilters
}

/** Date windows offered by Find. */
enum class SearchDateRange(private val days: Long?) {
    ANY(null),
    LAST_7_DAYS(7),
    LAST_30_DAYS(30),
    LAST_YEAR(365),
    ;

    /**
     * Computes the epoch-second cutoff in Kotlin so SQL receives only a bound value.
     */
    fun cutoffEpochSeconds(nowEpochSeconds: Long): Long? =
        days?.let { nowEpochSeconds - it * SECONDS_PER_DAY }

    private companion object {
        const val SECONDS_PER_DAY = 24L * 60L * 60L
    }
}
