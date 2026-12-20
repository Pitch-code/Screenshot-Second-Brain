package com.shelfie.core.classify

import com.google.common.truth.Truth.assertThat
import com.shelfie.core.model.ScreenshotCategory
import org.junit.Test

class UserRuleValidationTest {

    @Test
    fun `normalization uses NFKC and collapses whitespace`() {
        val validation = UserRuleKeyword.validate("  ＨＤＦＣ\t  Cafe\u0301\nStatement  ")

        assertThat(validation.isValid).isTrue()
        assertThat(validation.normalized).isEqualTo("HDFC Café Statement")
    }

    @Test
    fun `amounts Unicode currency symbols and common ISO currencies are rejected`() {
        val values = listOf(
            "1299",
            "1,299.00",
            "₹ 1,299",
            "₺ 120",
            "1 299 ₫",
            "INR 1,299.00",
            "CHF 1,299",
            "AED 250",
            "SGD 49.99",
            "NZD 80",
            "HKD 100",
            "ZAR 1 299",
            "ARS 1,299",
            "CZK 500",
            "TWD 100",
            "XCG 500",
            "500 XCG",
            "XAD 500",
            "500 XAD",
            "\$49.99",
            "USD",
            "CHF",
        )

        values.forEach { value ->
            assertThat(UserRuleKeyword.validate(value).isValid).isFalse()
        }
    }

    @Test
    fun `compact and grouped labelled references are rejected`() {
        val values = listOf(
            "123456",
            "OTP 123456",
            "OTP 123 456",
            "AB12CD345678",
            "PNR ABC123",
            "PNR ABC 123",
            "UTR 9876543210",
            "Ref AB 12345",
            "Ref: AB 12345",
            "order id A12B3456",
        )

        values.forEach { value ->
            assertThat(UserRuleKeyword.validate(value).isValid).isFalse()
        }
    }

    @Test
    fun `short and overly broad fragments are rejected by code point count`() {
        assertThat(UserRuleKeyword.validate("a").error)
            .isEqualTo(UserRuleKeywordError.TOO_SHORT)
        assertThat(UserRuleKeyword.validate("to").error)
            .isEqualTo(UserRuleKeywordError.TOO_SHORT)
        assertThat(UserRuleKeyword.validate("1-a").error)
            .isEqualTo(UserRuleKeywordError.TOO_FEW_LETTERS)
        assertThat(UserRuleKeyword.validate("a".repeat(41)).error)
            .isEqualTo(UserRuleKeywordError.TOO_LONG)
        assertThat(UserRuleKeyword.validate("𐐀".repeat(41)).error)
            .isEqualTo(UserRuleKeywordError.TOO_LONG)
    }

    @Test
    fun `human readable terms and supplementary letters are accepted`() {
        val expected = mapOf(
            "  HDFC   Bank " to "HDFC Bank",
            "Cafe\u0301 menu" to "Café menu",
            "मुंबई यात्रा" to "मुंबई यात्रा",
            "東京 旅行" to "東京 旅行",
            "𐐀𐐁𐐂" to "𐐀𐐁𐐂",
            "𠀀𠀁 notes" to "𠀀𠀁 notes",
        )

        expected.forEach { (raw, normalized) ->
            val validation = UserRuleKeyword.validate(raw)
            assertThat(validation.isValid).isTrue()
            assertThat(validation.normalized).isEqualTo(normalized)
        }
    }

    @Test
    fun `matcher uses canonical equivalence full folding and whole terms`() {
        val latin = rule("HDFC Bank")
        val canonical = rule("Café menu")
        val fullFold = rule("straße")
        val supplementary = rule("𐐀𐐁𐐂")
        val unicode = rule("मुंबई यात्रा")

        assertThat(latin.matches("Your hdfc   BANK statement is ready")).isTrue()
        assertThat(latin.matches("MYHDFC Bank statement")).isFalse()
        assertThat(canonical.matches("Try our Cafe\u0301 menu today")).isTrue()
        assertThat(fullFold.matches("STRASSE closure")).isTrue()
        assertThat(fullFold.matches("STRAẞE closure")).isTrue()
        assertThat(supplementary.matches("letters 𐐨𐐩𐐪 here")).isTrue()
        assertThat(unicode.matches("आज मुंबई यात्रा शुरू हुई")).isTrue()
        assertThat(unicode.matches("आज मुंबई यात्राएं शुरू हुईं")).isFalse()
    }

    @Test
    fun `one equivalence key covers canonical and full-fold forms`() {
        assertThat(UserRuleKeyword.areEquivalent("Café", "Cafe\u0301")).isTrue()
        assertThat(UserRuleKeyword.areEquivalent("straße", "STRASSE")).isTrue()
        assertThat(UserRuleKeyword.areEquivalent("straße", "STRAẞE")).isTrue()
        assertThat(UserRuleKeyword.areEquivalent("ＡＢＣ  bank", "abc bank")).isTrue()
    }

    @Test
    fun `an invalid constructed rule cannot match`() {
        assertThat(rule("123456").matches("OTP 123456 is valid now")).isFalse()
    }

    private fun rule(keyword: String) = UserRule(
        id = 1L,
        keyword = keyword,
        category = ScreenshotCategory.DOCUMENTS,
    )
}
