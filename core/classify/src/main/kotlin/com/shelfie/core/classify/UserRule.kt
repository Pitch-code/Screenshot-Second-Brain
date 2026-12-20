package com.shelfie.core.classify

import com.shelfie.core.model.ScreenshotCategory
import java.text.Normalizer
import java.util.Locale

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
 * Display text is compatibility-normalised with NFKC, then whitespace is collapsed.
 * Identity and matching use [equivalenceKey], which applies the same normalisation and
 * a locale-independent upper-then-lower fold. The two-step fold handles practical
 * multi-character mappings such as German ß/SS that simple ignore-case regexes miss.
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

    // ISO 4217 active/special codes plus Unicode currency symbols and "Rs.".
    // An explicit list avoids treating every three-letter word (for example "pay")
    // as currency while still rejecting uncommon codes such as ARS, CZK and TWD.
    private const val ISO_CURRENCY =
        """(?:AED|AFN|ALL|AMD|ANG|AOA|ARS|AUD|AWG|AZN|BAM|BBD|BDT|BGN|BHD|BIF|BMD|BND|BOB|BOV|BRL|BSD|BTN|BWP|BYN|BZD|CAD|CDF|CHE|CHF|CHW|CLF|CLP|CNY|COP|COU|CRC|CUC|CUP|CVE|CZK|DJF|DKK|DOP|DZD|EGP|ERN|ETB|EUR|FJD|FKP|GBP|GEL|GHS|GIP|GMD|GNF|GTQ|GYD|HKD|HNL|HRK|HTG|HUF|IDR|ILS|INR|IQD|IRR|ISK|JMD|JOD|JPY|KES|KGS|KHR|KMF|KPW|KRW|KWD|KYD|KZT|LAK|LBP|LKR|LRD|LSL|LYD|MAD|MDL|MGA|MKD|MMK|MNT|MOP|MRU|MUR|MVR|MWK|MXN|MXV|MYR|MZN|NAD|NGN|NIO|NOK|NPR|NZD|OMR|PAB|PEN|PGK|PHP|PKR|PLN|PYG|QAR|RON|RSD|RUB|RWF|SAR|SBD|SCR|SDG|SEK|SGD|SHP|SLE|SLL|SOS|SRD|SSP|STN|SVC|SYP|SZL|THB|TJS|TMT|TND|TOP|TRY|TTD|TWD|TZS|UAH|UGX|USD|USN|UYI|UYU|UYW|UZS|VED|VES|VND|VUV|WST|XAD|XAF|XAG|XAU|XBA|XBB|XBC|XBD|XCD|XCG|XDR|XOF|XPD|XPF|XPT|XSU|XTS|XUA|XXX|YER|ZAR|ZMW|ZWG)"""
    private const val CURRENCY = """(?:\p{Sc}|Rs\.?|$ISO_CURRENCY)"""
    private const val NUMBER =
        """[+-]?(?:\p{N}{1,3}(?:[,\s.]\p{N}{2,3})+|\p{N}+)(?:[.,]\p{N}{1,2})?"""

    private val currencyOnly = Regex("""^$CURRENCY$""", RegexOption.IGNORE_CASE)
    private val currencyAmount = Regex(
        """^(?:$CURRENCY\s*)?$NUMBER\s*(?:$CURRENCY)?$""",
        RegexOption.IGNORE_CASE,
    )
    /** Future uppercase ISO codes remain value-shaped even before the list updates. */
    private val uppercaseCodeAmount = Regex(
        """^(?:[A-Z]{3}\s*$NUMBER|$NUMBER\s*[A-Z]{3})$""",
    )

    /** A compact letter-and-digit token such as a PNR, UTR, OTP, or order id. */
    private val compactReference = Regex("""^[\p{L}\p{N}][\p{L}\p{N}._:/#-]*$""")

    /** Explicitly labelled values remain references even when their value is grouped. */
    private val labelledReference = Regex(
        """^(?:otp|pnr|utr|upi\s*(?:ref(?:erence)?|id)?|txn\s*(?:id|no)?|transaction\s*(?:id|no)?|ref(?:erence)?\s*(?:id|no)?|order\s*(?:id|no))\s*[:#-]?\s*[\p{L}\p{N}][\p{L}\p{N}._:/#\-\s]{3,}$""",
        RegexOption.IGNORE_CASE,
    )

    /** NFKC-normalises, trims ends, and collapses whitespace to one ordinary space. */
    fun normalize(raw: String): String = Normalizer
        .normalize(raw, Normalizer.Form.NFKC)
        .trim()
        .replace(whitespace, " ")

    /**
     * The sole semantic identity used for matching, duplicate checks, and edits.
     *
     * [Locale.ROOT] keeps behavior independent of the phone's language. Uppercase
     * first expands full-fold cases such as ß to SS; lowercasing then produces a
     * stable comparison key. A final NFKC pass canonicalises any casing output.
     */
    fun equivalenceKey(raw: String): String {
        val folded = normalize(raw)
            .uppercase(Locale.ROOT)
            // Java's case conversion expands lowercase ß to SS but may retain the
            // uppercase code point ẞ. Collapse both forms explicitly so all three
            // spellings share one durable identity.
            .replace("ẞ", "SS")
            .lowercase(Locale.ROOT)
            .replace("ß", "ss")
        return Normalizer.normalize(folded, Normalizer.Form.NFKC)
    }

    fun areEquivalent(first: String, second: String): Boolean =
        equivalenceKey(first) == equivalenceKey(second)

    fun validate(raw: String): UserRuleKeywordValidation {
        val normalized = normalize(raw)
        val counts = codePointCounts(normalized)

        val error = when {
            counts.total < MIN_LENGTH -> UserRuleKeywordError.TOO_SHORT
            counts.total > MAX_LENGTH -> UserRuleKeywordError.TOO_LONG
            counts.digits > 0 && counts.letters == 0 -> UserRuleKeywordError.NUMERIC_ONLY
            currencyOnly.matches(normalized) || currencyAmount.matches(normalized) ||
                uppercaseCodeAmount.matches(normalized) ->
                UserRuleKeywordError.CURRENCY_VALUE
            counts.letters < MIN_LETTERS -> UserRuleKeywordError.TOO_FEW_LETTERS
            labelledReference.matches(normalized) -> UserRuleKeywordError.REFERENCE_LIKE
            counts.digits >= 3 && counts.total >= 6 && compactReference.matches(normalized) ->
                UserRuleKeywordError.REFERENCE_LIKE
            else -> null
        }

        return UserRuleKeywordValidation(normalized = normalized, error = error)
    }

    fun normalizeIfValid(raw: String): String? =
        validate(raw).takeIf(UserRuleKeywordValidation::isValid)?.normalized

    /** Builds a matcher over an already-created [equivalenceKey]. */
    internal fun matcherFor(key: String): Regex {
        val escaped = key
            .split(' ')
            .joinToString("""\s+""") { Regex.escape(it) }
        return Regex("""(?<![\p{L}\p{M}\p{N}])$escaped(?![\p{L}\p{M}\p{N}])""")
    }

    private fun codePointCounts(value: String): CodePointCounts {
        var index = 0
        var total = 0
        var letters = 0
        var digits = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            total += 1
            if (Character.isLetter(codePoint)) letters += 1
            if (Character.isDigit(codePoint)) digits += 1
            index += Character.charCount(codePoint)
        }
        return CodePointCounts(total = total, letters = letters, digits = digits)
    }

    private data class CodePointCounts(
        val total: Int,
        val letters: Int,
        val digits: Int,
    )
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
    /** Plain text the user typed. Matched as a folded whole term. */
    val keyword: String,
    val category: ScreenshotCategory,
    /** A user-supplied label, which may differ from the enum's default name. */
    val displayLabel: String? = null,
    val enabled: Boolean = true,
) {
    val keywordValidation: UserRuleKeywordValidation by lazy {
        UserRuleKeyword.validate(keyword)
    }

    val keywordEquivalenceKey: String by lazy {
        UserRuleKeyword.equivalenceKey(keyword)
    }

    private val matcher: Regex? by lazy {
        keywordValidation
            .takeIf(UserRuleKeywordValidation::isValid)
            ?.let { UserRuleKeyword.matcherFor(keywordEquivalenceKey) }
    }

    fun matches(text: String): Boolean =
        matchesEquivalenceKey(UserRuleKeyword.equivalenceKey(text))

    internal fun matchesEquivalenceKey(textKey: String): Boolean =
        enabled && matcher?.containsMatchIn(textKey) == true

    /**
     * Of the given (id, text) rows, the ids whose text this rule matches.
     *
     * Pulled out of the repository so backlog sweeps and previews use exactly the
     * same whole-term matcher as future classification.
     */
    fun selectMatchingIds(rows: List<Pair<Long, String?>>): List<Long> =
        rows.filter { matches(it.second.orEmpty()) }.map { it.first }
}
