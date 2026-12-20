package com.shelfie.core.classify

import com.google.common.truth.Truth.assertThat
import com.shelfie.core.model.ScreenshotCategory
import org.junit.Test

class UserRuleValidationTest {

    @Test
    fun `normalization trims and collapses whitespace`() {
        val validation = UserRuleKeyword.validate("  HDFC\t  Bank\nStatement  ")

        assertThat(validation.isValid).isTrue()
        assertThat(validation.normalized).isEqualTo("HDFC Bank Statement")
    }

    @Test
    fun `amounts and currency values are rejected`() {
        val values = listOf(
            "1299",
            "1,299.00",
            "₹ 1,299",
            "INR 1,299.00",
            "\$49.99",
            "USD",
        )

        values.forEach { value ->
            assertThat(UserRuleKeyword.validate(value).isValid).isFalse()
        }
    }

    @Test
    fun `otps and reference shaped values are rejected`() {
        val values = listOf(
            "123456",
            "OTP 123456",
            "AB12CD345678",
            "PNR ABC123",
            "UTR 9876543210",
            "order id A12B3456",
        )

        values.forEach { value ->
            assertThat(UserRuleKeyword.validate(value).isValid).isFalse()
        }
    }

    @Test
    fun `short and overly broad fragments are rejected`() {
        assertThat(UserRuleKeyword.validate("a").error)
            .isEqualTo(UserRuleKeywordError.TOO_SHORT)
        assertThat(UserRuleKeyword.validate("to").error)
            .isEqualTo(UserRuleKeywordError.TOO_SHORT)
        assertThat(UserRuleKeyword.validate("1-a").error)
            .isEqualTo(UserRuleKeywordError.TOO_FEW_LETTERS)
        assertThat(UserRuleKeyword.validate("a".repeat(41)).error)
            .isEqualTo(UserRuleKeywordError.TOO_LONG)
    }

    @Test
    fun `human readable multiword and Unicode terms are accepted`() {
        val expected = mapOf(
            "  HDFC   Bank " to "HDFC Bank",
            "Café menu" to "Café menu",
            "मुंबई यात्रा" to "मुंबई यात्रा",
            "東京 旅行" to "東京 旅行",
        )

        expected.forEach { (raw, normalized) ->
            val validation = UserRuleKeyword.validate(raw)
            assertThat(validation.isValid).isTrue()
            assertThat(validation.normalized).isEqualTo(normalized)
        }
    }

    @Test
    fun `safe matcher is whole term case insensitive and Unicode aware`() {
        val latin = rule("HDFC Bank")
        val unicode = rule("मुंबई यात्रा")

        assertThat(latin.matches("Your hdfc   BANK statement is ready")).isTrue()
        assertThat(latin.matches("MYHDFC Bank statement")).isFalse()
        assertThat(unicode.matches("आज मुंबई यात्रा शुरू हुई")).isTrue()
        assertThat(unicode.matches("आज मुंबई यात्राएं शुरू हुईं")).isFalse()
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
