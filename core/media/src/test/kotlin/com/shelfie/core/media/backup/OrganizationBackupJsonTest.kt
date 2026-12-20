package com.shelfie.core.media.backup

import com.google.common.truth.Truth.assertThat
import com.shelfie.core.model.ScreenshotCategory
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OrganizationBackupJsonTest {

    @Test
    fun `version one round trip preserves organization without private source fields`() {
        val key = ByteArray(32) { it.toByte() }
        val fingerprint = OrganizationBackupJson.encodeBytes(ByteArray(32) { (it + 1).toByte() })
        val document = OrganizationBackupDocument(
            createdAtEpochMillis = 1234L,
            fingerprintKey = key,
            folders = listOf(OrganizationBackupFolder("folder-1", "Receipts", "MONEY")),
            rules = listOf(
                OrganizationBackupRule("Zerodha", ScreenshotCategory.PAYMENTS, true),
            ),
            items = listOf(
                OrganizationBackupItem(
                    fingerprint = fingerprint,
                    sizeBytes = 100,
                    width = 1080,
                    height = 2400,
                    folderRef = "folder-1",
                    note = "Submit Friday",
                    keep = true,
                    manualCategory = ScreenshotCategory.DOCUMENTS,
                ),
            ),
        )

        val json = OrganizationBackupJson.encode(document)
        val restored = OrganizationBackupJson.decode(json)

        assertThat(restored.createdAtEpochMillis).isEqualTo(1234L)
        assertThat(restored.fingerprintKey.asList()).containsExactlyElementsIn(key.asList()).inOrder()
        assertThat(restored.folders).isEqualTo(document.folders)
        assertThat(restored.rules).isEqualTo(document.rules)
        assertThat(restored.items).isEqualTo(document.items)
        assertThat(json).doesNotContain("content://")
        assertThat(json).doesNotContain("recognised text")
        assertThat(json).doesNotContain("primaryValue")
        assertThat(json).doesNotContain("purchase")
    }

    @Test
    fun `unsupported version duplicate keys and dangling folder are rejected`() {
        val key = OrganizationBackupJson.encodeBytes(ByteArray(32))
        val fingerprint = OrganizationBackupJson.encodeBytes(ByteArray(32) { 1 })
        val valid = """
            {
              "format":"${OrganizationBackupJson.FORMAT}",
              "formatVersion":1,
              "createdAtEpochMillis":1,
              "fingerprintKey":"$key",
              "folders":[],
              "rules":[],
              "items":[]
            }
        """.trimIndent()

        assertRejected(valid.replace("\"formatVersion\":1", "\"formatVersion\":2"))
        assertRejected(valid.replace("\"formatVersion\":1", "\"formatVersion\":1,\"formatVersion\":1"))
        assertRejected(
            valid.replace(
                "\"items\":[]",
                "\"items\":[{\"fingerprint\":\"$fingerprint\",\"sizeBytes\":1," +
                    "\"width\":1,\"height\":1,\"folderRef\":\"missing\"}]",
            ),
        )
    }

    @Test
    fun `oversized note and duplicate fingerprint are rejected`() {
        val key = OrganizationBackupJson.encodeBytes(ByteArray(32))
        val fingerprint = OrganizationBackupJson.encodeBytes(ByteArray(32) { 2 })
        val item = """{"fingerprint":"$fingerprint","sizeBytes":1,"width":1,"height":1,"keep":true}"""
        val duplicate = """
            {"format":"${OrganizationBackupJson.FORMAT}","formatVersion":1,
             "createdAtEpochMillis":1,"fingerprintKey":"$key","folders":[],"rules":[],
             "items":[$item,$item]}
        """.trimIndent()
        assertRejected(duplicate)

        val longNote = "x".repeat(501)
        val oversized = duplicate.replace("$item,$item", item.dropLast(1) + ",\"note\":\"$longNote\"}")
        assertRejected(oversized)
    }

    private fun assertRejected(json: String) {
        var rejected = false
        try {
            OrganizationBackupJson.decode(json)
        } catch (_: Throwable) {
            rejected = true
        }
        assertThat(rejected).isTrue()
    }
}
