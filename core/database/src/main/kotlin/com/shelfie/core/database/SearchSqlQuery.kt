package com.shelfie.core.database

import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import com.shelfie.core.model.SearchDateRange
import com.shelfie.core.model.SearchQuery
import com.shelfie.core.model.SearchSpec
import com.shelfie.core.model.ShelfFilter

/**
 * Builds Find's ranked, filtered query.
 *
 * SQL fragments come only from closed model types and constants in this file. Every
 * runtime value, including generated FTS expressions and conservative OCR patterns,
 * is passed as a bound argument. No user value is interpolated into SQL.
 *
 * Link, amount, and code filters inspect stored OCR text. They are deliberately
 * conservative text/entity hints, not source-app metadata or a guarantee about the
 * original image.
 */
object SearchSqlQuery {

    fun search(
        spec: SearchSpec,
        dateCutoffEpochSeconds: Long?,
    ): SupportSQLiteQuery? = statement(spec, dateCutoffEpochSeconds)?.let { statement ->
        SimpleSQLiteQuery(statement.sql, statement.args.toTypedArray())
    }

    internal fun statement(
        spec: SearchSpec,
        dateCutoffEpochSeconds: Long?,
    ): SearchStatement? {
        val anyTerms = SearchQuery.toAnyTermPrefixMatch(spec.rawText)
        if (anyTerms == null && !spec.hasStructuredFilters) return null

        val exactPhrase = SearchQuery.toExactPhraseMatch(spec.rawText)
        val allTerms = SearchQuery.toAllTermsPrefixMatch(spec.rawText)
        val hasText = anyTerms != null
        val hasEntityFilter = spec.hasLink || spec.hasAmount || spec.hasCode

        val args = mutableListOf<Any>()
        val predicates = mutableListOf("s.is_deleted = 0")

        if (hasText) {
            predicates += """
                s.id IN (
                    SELECT rowid FROM screenshot_text_fts
                    WHERE screenshot_text_fts MATCH ?
                )
            """.trimIndent()
            args += checkNotNull(anyTerms)
        }

        when (val scope = spec.scope) {
            null -> Unit
            is ShelfFilter.Category -> {
                predicates += "s.category = ?"
                predicates += "s.folder_id IS NULL"
                args += scope.category.name
            }
            is ShelfFilter.InFolder -> {
                predicates += "s.folder_id = ?"
                args += scope.folderId
            }
            ShelfFilter.All -> error("SearchSpec rejects ShelfFilter.All")
        }

        if (spec.dateRange != SearchDateRange.ANY) {
            predicates += "s.date_added >= ?"
            args += requireNotNull(dateCutoffEpochSeconds) {
                "A non-ANY date range requires a precomputed cutoff"
            }
        }

        if (spec.hasLink) {
            predicates += boundGlobPredicate("LOWER(f.text)", LINK_PATTERNS, args)
        }
        if (spec.hasAmount) {
            predicates += boundGlobPredicate("LOWER(f.text)", AMOUNT_PATTERNS, args)
        }
        if (spec.hasCode) {
            predicates += boundGlobPredicate("LOWER(f.text)", CODE_PATTERNS, args)
        }

        val orderBy = if (hasText) {
            // FTS4 MATCH cannot safely sit directly inside a CASE expression on all
            // Android SQLite builds. The MATCH operations stay in independent
            // subqueries, whose membership is then ranked by CASE.
            args += checkNotNull(exactPhrase)
            args += checkNotNull(allTerms)
            """
                CASE
                    WHEN s.id IN (
                        SELECT rowid FROM screenshot_text_fts
                        WHERE screenshot_text_fts MATCH ?
                    ) THEN 0
                    WHEN s.id IN (
                        SELECT rowid FROM screenshot_text_fts
                        WHERE screenshot_text_fts MATCH ?
                    ) THEN 1
                    ELSE 2
                END ASC,
                s.date_added DESC,
                s.id DESC
            """.trimIndent()
        } else {
            "s.date_added DESC, s.id DESC"
        }

        val ocrJoin = if (hasEntityFilter) {
            "JOIN screenshot_text_fts AS f ON s.id = f.rowid"
        } else {
            ""
        }

        return SearchStatement(
            sql = """
                SELECT s.*
                FROM screenshots AS s
                $ocrJoin
                WHERE ${predicates.joinToString(separator = "\n  AND ")}
                ORDER BY $orderBy
            """.trimIndent(),
            args = args,
        )
    }

    private fun boundGlobPredicate(
        expression: String,
        patterns: List<String>,
        args: MutableList<Any>,
    ): String {
        args.addAll(patterns)
        return patterns.joinToString(
            separator = " OR ",
            prefix = "(",
            postfix = ")",
        ) { "$expression GLOB ?" }
    }

    /** Requires a URL scheme or a visible `www.` host prefix and at least one character. */
    private val LINK_PATTERNS = listOf(
        "*https://?*",
        "*http://?*",
        "*www.?*",
    )

    /** Currency marker/ISO code followed by a digit; bare numbers are intentionally excluded. */
    private val AMOUNT_PATTERNS = listOf(
        "*[$€£₹¥][0-9]*",
        "*[$€£₹¥] [0-9]*",
        "*usd [0-9]*",
        "*eur [0-9]*",
        "*gbp [0-9]*",
        "*inr [0-9]*",
        "*jpy [0-9]*",
    )

    /** Explicit code labels followed by at least four contiguous digits. */
    private val CODE_PATTERNS = listOf(
        "*otp*[0-9][0-9][0-9][0-9]*",
        "*verification code*[0-9][0-9][0-9][0-9]*",
        "*security code*[0-9][0-9][0-9][0-9]*",
        "*passcode*[0-9][0-9][0-9][0-9]*",
    )
}

internal data class SearchStatement(
    val sql: String,
    val args: List<Any>,
)
