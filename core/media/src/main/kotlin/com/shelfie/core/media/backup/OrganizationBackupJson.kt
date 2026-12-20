package com.shelfie.core.media.backup

import android.util.JsonReader
import android.util.JsonToken
import android.util.JsonWriter
import com.shelfie.core.classify.UserRuleKeyword
import com.shelfie.core.media.MAX_USER_NOTE_LENGTH
import com.shelfie.core.model.Folder
import com.shelfie.core.model.FolderIcon
import com.shelfie.core.model.ScreenshotCategory
import java.io.StringReader
import java.io.StringWriter
import java.util.Base64

internal object OrganizationBackupJson {
    const val FORMAT = "com.pitchcode.shelfie.organization"
    const val VERSION = 1
    const val MAX_DOCUMENT_BYTES = 16L * 1024L * 1024L
    const val MAX_FOLDERS = 1_000
    const val MAX_RULES = 1_000
    const val MAX_ITEMS = 100_000
    private const val MAX_REF_LENGTH = 64
    private const val FINGERPRINT_BYTES = 32

    fun encode(document: OrganizationBackupDocument): String {
        val output = StringWriter()
        JsonWriter(output).use { writer ->
            writer.beginObject()
            writer.name("format").value(FORMAT)
            writer.name("formatVersion").value(VERSION.toLong())
            writer.name("createdAtEpochMillis").value(document.createdAtEpochMillis)
            writer.name("fingerprintKey").value(encodeBytes(document.fingerprintKey))
            writer.name("folders").beginArray()
            document.folders.forEach { folder ->
                writer.beginObject()
                writer.name("ref").value(folder.ref)
                writer.name("name").value(folder.name)
                writer.name("icon").value(folder.icon)
                writer.endObject()
            }
            writer.endArray()
            writer.name("rules").beginArray()
            document.rules.forEach { rule ->
                writer.beginObject()
                writer.name("keyword").value(rule.keyword)
                writer.name("category").value(rule.category.name)
                writer.name("enabled").value(rule.enabled)
                writer.endObject()
            }
            writer.endArray()
            writer.name("items").beginArray()
            document.items.forEach { item ->
                writer.beginObject()
                writer.name("fingerprint").value(item.fingerprint)
                writer.name("sizeBytes").value(item.sizeBytes)
                writer.name("width").value(item.width.toLong())
                writer.name("height").value(item.height.toLong())
                item.folderRef?.let { writer.name("folderRef").value(it) }
                item.note?.let { writer.name("note").value(it) }
                if (item.keep) writer.name("keep").value(true)
                item.manualCategory?.let {
                    writer.name("manualCategory").value(it.name)
                }
                writer.endObject()
            }
            writer.endArray()
            writer.endObject()
        }
        return output.toString()
    }

    fun decode(json: String): OrganizationBackupDocument {
        require(json.toByteArray(Charsets.UTF_8).size <= MAX_DOCUMENT_BYTES)
        var format: String? = null
        var version: Int? = null
        var createdAt: Long? = null
        var key: ByteArray? = null
        var folders: List<OrganizationBackupFolder>? = null
        var rules: List<OrganizationBackupRule>? = null
        var items: List<OrganizationBackupItem>? = null

        JsonReader(StringReader(json)).use { reader ->
            reader.isLenient = false
            val names = mutableSetOf<String>()
            reader.beginObject()
            while (reader.hasNext()) {
                val name = uniqueName(reader, names)
                when (name) {
                    "format" -> format = reader.nextString()
                    "formatVersion" -> version = reader.nextInt()
                    "createdAtEpochMillis" -> createdAt = reader.nextLong()
                    "fingerprintKey" -> key = decodeBytes(reader.nextString())
                    "folders" -> folders = readFolders(reader)
                    "rules" -> rules = readRules(reader)
                    "items" -> items = readItems(reader)
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            require(reader.peek() == JsonToken.END_DOCUMENT)
        }

        require(format == FORMAT)
        require(version == VERSION)
        require(createdAt != null && createdAt >= 0L)
        require(key?.size == FINGERPRINT_BYTES)
        val parsedFolders = requireNotNull(folders)
        val parsedRules = requireNotNull(rules)
        val parsedItems = requireNotNull(items)
        val folderRefs = parsedFolders.map { it.ref }
        require(folderRefs.size == folderRefs.toSet().size)
        val knownRefs = folderRefs.toSet()
        require(parsedItems.all { it.folderRef == null || it.folderRef in knownRefs })
        require(parsedItems.map { it.fingerprint }.toSet().size == parsedItems.size)

        return OrganizationBackupDocument(
            createdAtEpochMillis = createdAt,
            fingerprintKey = key,
            folders = parsedFolders,
            rules = parsedRules,
            items = parsedItems,
        )
    }

    private fun readFolders(reader: JsonReader): List<OrganizationBackupFolder> {
        val folders = mutableListOf<OrganizationBackupFolder>()
        reader.beginArray()
        while (reader.hasNext()) {
            require(folders.size < MAX_FOLDERS)
            var ref: String? = null
            var name: String? = null
            var icon: String? = null
            val names = mutableSetOf<String>()
            reader.beginObject()
            while (reader.hasNext()) {
                when (uniqueName(reader, names)) {
                    "ref" -> ref = bounded(reader.nextString(), MAX_REF_LENGTH)
                    "name" -> name = reader.nextString()
                    "icon" -> icon = reader.nextString()
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            val rawName = requireNotNull(name)
            require(rawName.trim().length <= Folder.MAX_NAME_LENGTH)
            val cleanName = Folder.normaliseName(rawName)
            val validIcon = FolderIcon.valueOf(requireNotNull(icon)).name
            folders += OrganizationBackupFolder(
                ref = bounded(requireNotNull(ref), MAX_REF_LENGTH),
                name = cleanName,
                icon = validIcon,
            )
        }
        reader.endArray()
        val keys = folders.map { it.name.lowercase() }
        require(keys.size == keys.toSet().size)
        return folders
    }

    private fun readRules(reader: JsonReader): List<OrganizationBackupRule> {
        val rules = mutableListOf<OrganizationBackupRule>()
        reader.beginArray()
        while (reader.hasNext()) {
            require(rules.size < MAX_RULES)
            var keyword: String? = null
            var category: ScreenshotCategory? = null
            var enabled: Boolean? = null
            val names = mutableSetOf<String>()
            reader.beginObject()
            while (reader.hasNext()) {
                when (uniqueName(reader, names)) {
                    "keyword" -> keyword = reader.nextString()
                    "category" -> category = ScreenshotCategory.valueOf(reader.nextString())
                    "enabled" -> enabled = reader.nextBoolean()
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            val normalized = UserRuleKeyword.normalizeIfValid(requireNotNull(keyword))
            requireNotNull(normalized)
            rules += OrganizationBackupRule(
                keyword = normalized,
                category = requireNotNull(category),
                enabled = requireNotNull(enabled),
            )
        }
        reader.endArray()
        return rules
    }

    private fun readItems(reader: JsonReader): List<OrganizationBackupItem> {
        val items = mutableListOf<OrganizationBackupItem>()
        reader.beginArray()
        while (reader.hasNext()) {
            require(items.size < MAX_ITEMS)
            var fingerprint: String? = null
            var sizeBytes: Long? = null
            var width: Int? = null
            var height: Int? = null
            var folderRef: String? = null
            var note: String? = null
            var keep = false
            var manualCategory: ScreenshotCategory? = null
            val names = mutableSetOf<String>()
            reader.beginObject()
            while (reader.hasNext()) {
                when (uniqueName(reader, names)) {
                    "fingerprint" -> fingerprint = reader.nextString()
                    "sizeBytes" -> sizeBytes = reader.nextLong()
                    "width" -> width = reader.nextInt()
                    "height" -> height = reader.nextInt()
                    "folderRef" -> folderRef = nullableString(reader)?.let {
                        bounded(it, MAX_REF_LENGTH)
                    }
                    "note" -> note = nullableString(reader)?.also {
                        require(it.length <= MAX_USER_NOTE_LENGTH)
                    }
                    "keep" -> keep = reader.nextBoolean()
                    "manualCategory" -> manualCategory = nullableString(reader)?.let {
                        ScreenshotCategory.valueOf(it)
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            val encodedFingerprint = requireNotNull(fingerprint)
            require(decodeBytes(encodedFingerprint).size == FINGERPRINT_BYTES)
            val parsedSize = requireNotNull(sizeBytes)
            val parsedWidth = requireNotNull(width)
            val parsedHeight = requireNotNull(height)
            require(parsedSize >= 0 && parsedWidth >= 0 && parsedHeight >= 0)
            require(folderRef != null || !note.isNullOrBlank() || keep || manualCategory != null)
            items += OrganizationBackupItem(
                fingerprint = encodedFingerprint,
                sizeBytes = parsedSize,
                width = parsedWidth,
                height = parsedHeight,
                folderRef = folderRef,
                note = note?.takeIf(String::isNotBlank),
                keep = keep,
                manualCategory = manualCategory,
            )
        }
        reader.endArray()
        return items
    }

    private fun uniqueName(reader: JsonReader, names: MutableSet<String>): String {
        val name = reader.nextName()
        require(names.add(name)) { "Duplicate JSON key: $name" }
        return name
    }

    private fun nullableString(reader: JsonReader): String? =
        if (reader.peek() == JsonToken.NULL) {
            reader.nextNull()
            null
        } else {
            reader.nextString()
        }

    private fun bounded(value: String, maxLength: Int): String {
        require(value.isNotBlank() && value.length <= maxLength)
        return value
    }

    fun encodeBytes(value: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(value)

    fun decodeBytes(value: String): ByteArray = Base64.getUrlDecoder().decode(value)
}
