package com.shelfie.core.classify

import com.shelfie.core.model.ScreenshotCategory

/** Why a sorting-rule keyword is unsafe to persist or apply. */
enum class UserRuleKeywordError {
    TOO_SHORT,
    TOO_LONG,
    TOO_FEW_LETTERS,
    NUMERIC_ONLY,
    CURRENCY_VALUE,
    REFERENCE_LIKE,
}

/** Normalised input and its deterministic validation outcome. */
data class UserRuleKeywordValidation(
    val normalized: String,
    val error: UserRuleKeywordError? = null,
) {
    val isValid: Boolean
        get() = error == null
}

/**
 * One pure policy for every place that accepts or applies a user rule.
 *
 * Rules are deliberately conservative. OCR often promotes an amount, OTP, PNR, or
 * transaction reference to the screenshot's primary value; treating one of those as
 * a standing rule would either never help again or match unrelated screenshots. The
 * policy therefore accepts human-readable terms while rejecting value-shaped input.
 */
object UserRuleKeyword {
    const val MIN_LENGTH = 3
    const val MAX_LENGTH = 40
    const val MIN_LETTERS = 2

    private val whitespace = Regex("""[\s\p{Z}]+""")

    private const val CURRENCY =
        """(?:₹|₨|\$|€|£|¥|₩|₽|฿|Rs\.?|INR|USD|EUR|GBP|JPY|AUD|CAD|CNY)"""

    private val currencyOnly = Regex("""^$CURRENCY$""", RegexOption.IGNORE_CASE)
    private val currencyAmount = Regex(
        """^(?:$CURRENCY\s*)?[+-]?(?:\p{N}{1,3}(?:[,\s]\p{N}{2,3})+|\p{N}+)(?:[.,]\p{N}{1,2})?\s*(?:$CURRENCY)?$""",
        RegexOption.IGNORE_CASE,
    )

    /** A compact letter-and-digit token such as a PNR, UTR, OTP, or order id. */
    private val compactReference = Regex("""^[\p{L}\p{N}][\p{L}\p{N}._:/#-]*$""")

    /** Explicitly labelled values remain references even when the label adds spaces. */
    private val labelledReference = Regex(
        """^(?:otp|pnr|utr|upi\s*(?:ref(?:erence)?|id)?|txn\s*(?:id|no)?|transaction\s*(?:id|no)?|ref(?:erence)?\s*(?:id|no)?|order\s*(?:id|no))\s*[:#-]?\s*[\p{L}\p{N}._/-]{4,}$""",
        RegexOption.IGNORE_CASE,
    )

    /** Trims ends and collapses every run of whitespace to one ordinary space. */
    fun normalize(raw: String): String = raw.trim().replace(whitespace, " ")

    fun validate(raw: String): UserRuleKeywordValidation {
        val normalized = normalize(raw)
        val length = normalized.length
        val letterCount = normalized.count(Char::isLetter)
        val digitCount = normalized.count(Char::isDigit)

        val error = when {
            length < MIN_LENGTH -> UserRuleKeywordError.TOO_SHORT
            length > MAX_LENGTH -> UserRuleKeywordError.TOO_LONG
            digitCount > 0 && letterCount == 0 -> UserRuleKeywordError.NUMERIC_ONLY
            currencyOnly.matches(normalized) || currencyAmount.matches(normalized) ->
                UserRuleKeywordError.CURRENCY_VALUE
            letterCount < MIN_LETTERS -> UserRuleKeywordError.TOO_FEW_LETTERS
            labelledReference.matches(normalized) -> UserRuleKeywordError.REFERENCE_LIKE
            digitCount >= 3 && length >= 6 && compactReference.matches(normalized) ->
                UserRuleKeywordError.REFERENCE_LIKE
            else -> null
        }

        return UserRuleKeywordValidation(normalized = normalized, error = error)
    }

    fun normalizeIfValid(raw: String): String? =
        validate(raw).takeIf(UserRuleKeywordValidation::isValid)?.normalized

    /** Builds the matcher used by classification, backlog application, and previews. */
    internal fun matcherFor(normalized: String): Regex {
        val escaped = normalized
            .split(' ')
            .joinToString("""\s+""") { Regex.escape(it) }
        return Regex(
            """(?<![\p{L}\p{M}\p{N}])$escaped(?![\p{L}\p{M}\p{N}])""",
            RegexOption.IGNORE_CASE,
        )
    }
}

/**
 * A user-defined sorting rule: "anything containing Zerodha goes to Investments".
 *
 * This exists because the single most substantive complaint about every
 * competitor in this category is that the built-in categories don't match what
 * people actually screenshot. Rules always beat the built-in scorer, so the
 * user's judgement is final and one correction fixes every future screenshot.
 */
data class UserRule(
    val id: Long,
    /** Plain text the user typed. Matched case-insensitively as a whole term. */
    val keyword: String,
    val category: ScreenshotCategory,
    /** A user-supplied label, which may differ from the enum's default name. */
    val displayLabel: String? = null,
    val enabled: Boolean = true,
) {
    val keywordValidation: UserRuleKeywordValidation by lazy {
        UserRuleKeyword.validate(keyword)
    }

    private val matcher: Regex? by lazy {
        keywordValidation
            .takeIf(UserRuleKeywordValidation::isValid)
            ?.normalized
            ?.let(UserRuleKeyword::matcherFor)
    }

    fun matches(text: String): Boolean =
        enabled && matcher?.containsMatchIn(text) == true

    /**
     * Of the given (id, text) rows, the ids whose text this rule matches.
     *
     * Pulled out of the repository so backlog sweeps and previews use exactly the
     * same whole-term, case-insensitive matcher as future classification.
     */
    fun selectMatchingIds(rows: List<Pair<Long, String?>>): List<Long> =
        rows.filter { matches(it.second.orEmpty()) }.map { it.first }
}
