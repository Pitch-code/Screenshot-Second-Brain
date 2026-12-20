package com.shelfie.core.database

import com.google.common.truth.Truth.assertThat
import com.shelfie.core.model.SearchDateRange
import com.shelfie.core.model.SearchSpec
import com.shelfie.core.model.ScreenshotCategory
import com.shelfie.core.model.ShelfFilter
import org.junit.Assert.assertThrows
import org.junit.Test

class SearchSqlQueryTest {

    @Test
    fun `blank text without filters does not build a query`() {
        assertThat(SearchSqlQuery.statement(SearchSpec(rawText = " -- "), null)).isNull()
    }

    @Test
    fun `candidate and ranking expressions are bound parameters`() {
        val statement = checkNotNull(
            SearchSqlQuery.statement(
                SearchSpec(rawText = "alpha beta"),
                dateCutoffEpochSeconds = null,
            ),
        )

        assertThat(statement.sql).doesNotContain("alpha")
        assertThat(statement.sql).doesNotContain("beta")
        assertThat(statement.args).containsExactly(
            "alpha* OR beta*",
            "\"alpha beta\"",
            "alpha* beta*",
        ).inOrder()
    }

    @Test
    fun `SQL injection punctuation never reaches SQL syntax`() {
        val raw = "x' OR 1=1 -- \" MATCH *"
        val statement = checkNotNull(
            SearchSqlQuery.statement(SearchSpec(rawText = raw), null),
        )

        assertThat(statement.sql).doesNotContain(raw)
        assertThat(statement.sql).doesNotContain("1=1")
        assertThat(statement.args.first()).isEqualTo("x* OR or* OR 1* OR 1* OR match*")
        assertThat(statement.args).contains("\"x or 1 1 match\"")
    }

    @Test
    fun `folder and category scopes bind values and preserve category folder semantics`() {
        val folder = checkNotNull(
            SearchSqlQuery.statement(
                SearchSpec(scope = ShelfFilter.InFolder(9_876_543_210L)),
                null,
            ),
        )
        assertThat(folder.sql).contains("s.folder_id = ?")
        assertThat(folder.sql).doesNotContain("9876543210")
        assertThat(folder.args).containsExactly(9_876_543_210L)

        val category = checkNotNull(
            SearchSqlQuery.statement(
                SearchSpec(scope = ShelfFilter.Category(ScreenshotCategory.PAYMENTS)),
                null,
            ),
        )
        assertThat(category.sql).contains("s.category = ?")
        assertThat(category.sql).contains("s.folder_id IS NULL")
        assertThat(category.sql).doesNotContain("PAYMENTS")
        assertThat(category.args).containsExactly("PAYMENTS")
    }

    @Test
    fun `date cutoff is supplied outside SQL and bound`() {
        val cutoff = 1_700_000_000L
        val statement = checkNotNull(
            SearchSqlQuery.statement(
                SearchSpec(dateRange = SearchDateRange.LAST_7_DAYS),
                cutoff,
            ),
        )

        assertThat(statement.sql).contains("s.date_added >= ?")
        assertThat(statement.sql).doesNotContain(cutoff.toString())
        assertThat(statement.args).containsExactly(cutoff)
    }

    @Test
    fun `non-any date range rejects a missing cutoff`() {
        assertThrows(IllegalArgumentException::class.java) {
            SearchSqlQuery.statement(
                SearchSpec(dateRange = SearchDateRange.LAST_YEAR),
                dateCutoffEpochSeconds = null,
            )
        }
    }

    @Test
    fun `blank entity-only search joins OCR and binds every conservative pattern`() {
        val statement = checkNotNull(
            SearchSqlQuery.statement(
                SearchSpec(hasLink = true, hasAmount = true, hasCode = true),
                null,
            ),
        )

        assertThat(statement.sql).contains("JOIN screenshot_text_fts AS f")
        assertThat(statement.sql).doesNotContain(" MATCH ?")
        assertThat(statement.sql).contains("LOWER(f.text) GLOB ?")
        assertThat(statement.args).isNotEmpty()
        assertThat(statement.args).containsNoneOf("OPEN_LINK", "PAYMENTS", "OTP_CODES")
        assertThat(statement.args.all { it is String }).isTrue()
    }

    @Test
    fun `every search order ends with a stable id tiebreaker`() {
        val text = checkNotNull(SearchSqlQuery.statement(SearchSpec(rawText = "alpha"), null))
        val filterOnly = checkNotNull(SearchSqlQuery.statement(SearchSpec(hasLink = true), null))

        assertThat(text.sql).contains("s.date_added DESC")
        assertThat(text.sql.substringAfter("s.date_added DESC")).contains("s.id DESC")
        assertThat(filterOnly.sql).contains("ORDER BY s.date_added DESC, s.id DESC")
    }
}
