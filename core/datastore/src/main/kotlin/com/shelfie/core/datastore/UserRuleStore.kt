package com.shelfie.core.datastore

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.shelfie.core.classify.UserRuleKeyword
import com.shelfie.core.classify.UserRuleKeywordValidation
import com.shelfie.core.model.ScreenshotCategory
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/** A persisted sorting rule, decoupled from the classifier's own type. */
data class StoredRule(
    val id: Long,
    val keyword: String,
    val category: ScreenshotCategory,
    val enabled: Boolean = true,
)

/** Deterministic result of editing an existing stored rule. */
sealed interface RuleUpdateResult {
    data class Updated(
        val previous: StoredRule,
        val rule: StoredRule,
    ) : RuleUpdateResult

    data class InvalidKeyword(
        val validation: UserRuleKeywordValidation,
    ) : RuleUpdateResult

    data class DuplicateKeyword(
        val existingRuleId: Long,
    ) : RuleUpdateResult

    data object NotFound : RuleUpdateResult
}

/**
 * Storage for user sorting rules.
 *
 * Encoded as a single delimited string rather than pulling in a serialisation
 * library, because the shape is trivial and stable. [RuleCodec] holds the
 * encoding and is unit-tested independently.
 */
@Singleton
class UserRuleStore @Inject constructor(
    private val dataStore: DataStore<Preferences>,
) {

    val rules: Flow<List<StoredRule>> = dataStore.data.map { prefs ->
        normalizedRules(RuleCodec.decodeAll(prefs[KEY_RULES].orEmpty()))
    }

    suspend fun add(keyword: String, category: ScreenshotCategory): StoredRule? {
        val normalized = UserRuleKeyword.normalizeIfValid(keyword) ?: return null

        var stored: StoredRule? = null
        dataStore.edit { prefs ->
            val decoded = RuleCodec.decodeAll(prefs[KEY_RULES].orEmpty())
            val existing = normalizedRules(decoded)

            // A separate allocation cursor is durable even when the highest live
            // rule is deleted. Installs upgrading from the old format have no cursor,
            // so initialise it above every id already present. maxOf also repairs a
            // corrupt or downgraded cursor that trails the live rules.
            val upgradeNextId = nextIdAfter(decoded.maxOfOrNull { it.id } ?: 0L)
            val nextId = maxOf(
                prefs[KEY_NEXT_RULE_ID] ?: upgradeNextId,
                upgradeNextId,
                FIRST_RULE_ID,
            )

            // Re-pointing an existing keyword updates that same durable rule id.
            // Rows already owned by it must not become orphaned under a new id.
            val duplicate = existing.firstOrNull {
                it.keyword.equals(normalized, ignoreCase = true)
            }
            val id = duplicate?.id ?: nextId.also { allocatedId ->
                check(allocatedId < Long.MAX_VALUE) { "User rule id space exhausted" }
                prefs[KEY_NEXT_RULE_ID] = allocatedId + 1L
            }
            if (duplicate != null) {
                // Persist the upgrade fallback even when this edit only repoints an
                // existing rule, so a later deletion still cannot lower the cursor.
                prefs[KEY_NEXT_RULE_ID] = nextId
            }

            val updatedRule = StoredRule(id, normalized, category)
            val withoutDuplicate = existing.filterNot {
                it.keyword.equals(normalized, ignoreCase = true)
            }

            prefs[KEY_RULES] = RuleCodec.encodeAll(withoutDuplicate + updatedRule)
            stored = updatedRule
        }
        return stored
    }

    /**
     * Edits one rule without reallocating its id or moving the allocation cursor.
     *
     * A keyword owned by another rule is rejected instead of silently repointing or
     * merging ids. This makes a Settings edit deterministic and leaves both DataStore
     * and Room ownership untouched when the input cannot be accepted.
     */
    suspend fun update(
        ruleId: Long,
        keyword: String,
        category: ScreenshotCategory,
    ): RuleUpdateResult {
        val validation = UserRuleKeyword.validate(keyword)
        if (!validation.isValid) return RuleUpdateResult.InvalidKeyword(validation)

        var result: RuleUpdateResult = RuleUpdateResult.NotFound
        dataStore.edit { prefs ->
            val decoded = RuleCodec.decodeAll(prefs[KEY_RULES].orEmpty())
            val existing = normalizedRules(decoded)
            val upgradeNextId = nextIdAfter(decoded.maxOfOrNull { it.id } ?: 0L)
            prefs[KEY_NEXT_RULE_ID] = maxOf(
                prefs[KEY_NEXT_RULE_ID] ?: upgradeNextId,
                upgradeNextId,
                FIRST_RULE_ID,
            )

            val previous = existing.firstOrNull { it.id == ruleId } ?: return@edit
            val duplicate = existing.firstOrNull {
                it.id != ruleId &&
                    it.keyword.equals(validation.normalized, ignoreCase = true)
            }
            if (duplicate != null) {
                result = RuleUpdateResult.DuplicateKeyword(duplicate.id)
                return@edit
            }

            val updated = previous.copy(
                keyword = validation.normalized,
                category = category,
            )
            prefs[KEY_RULES] = RuleCodec.encodeAll(
                existing.map { rule -> if (rule.id == ruleId) updated else rule },
            )
            result = RuleUpdateResult.Updated(previous = previous, rule = updated)
        }
        return result
    }

    suspend fun remove(id: Long) {
        dataStore.edit { prefs ->
            val decoded = RuleCodec.decodeAll(prefs[KEY_RULES].orEmpty())
            val existing = normalizedRules(decoded)
            // An upgraded install may delete its highest legacy id before adding a
            // new rule. Capture the pre-delete maximum now; deriving it after the
            // deletion would make that id reusable.
            val upgradeNextId = nextIdAfter(decoded.maxOfOrNull { it.id } ?: 0L)
            prefs[KEY_NEXT_RULE_ID] = maxOf(
                prefs[KEY_NEXT_RULE_ID] ?: upgradeNextId,
                upgradeNextId,
                FIRST_RULE_ID,
            )
            prefs[KEY_RULES] = RuleCodec.encodeAll(existing.filterNot { it.id == id })
        }
    }

    // setEnabled lived here and had no callers: the rules screen offers create and
    // delete, not a toggle. [StoredRule.enabled] stays in the model and the codec
    // regardless — it is part of the persisted format, so dropping it would mean a
    // migration for a field that costs nothing to keep round-tripping.

    suspend fun current(): List<StoredRule> = rules.first()

    /**
     * Normalises historical records without hiding them.
     *
     * Older versions accepted value-shaped keywords. [UserRule] keeps those records
     * inert, but returning them here lets Settings edit or delete them and keeps their
     * Room ownership repairable. New adds and edits still reject invalid input before
     * DataStore is opened.
     */
    private fun normalizedRules(rules: List<StoredRule>): List<StoredRule> = rules.map { rule ->
        rule.copy(keyword = UserRuleKeyword.normalize(rule.keyword))
    }

    private fun nextIdAfter(currentMax: Long): Long = when {
        currentMax < FIRST_RULE_ID -> FIRST_RULE_ID
        currentMax == Long.MAX_VALUE -> Long.MAX_VALUE
        else -> currentMax + 1L
    }

    private companion object {
        const val FIRST_RULE_ID = 1L
        val KEY_RULES = stringPreferencesKey("user_rules_v1")
        val KEY_NEXT_RULE_ID = longPreferencesKey("user_rules_next_id_v1")
    }
}

/**
 * Encoding for [StoredRule].
 *
 * Records are separated by `\n` and fields by `\u001F` (unit separator), a
 * control character that cannot appear in a keyword the user typed. Unparseable
 * records are dropped rather than throwing — a corrupt preference must never
 * prevent the app from starting.
 */
internal object RuleCodec {

    private const val FIELD = '\u001F'
    private const val RECORD = '\n'

    fun encodeAll(rules: List<StoredRule>): String =
        rules.joinToString(RECORD.toString()) { rule ->
            listOf(
                rule.id.toString(),
                rule.keyword.replace(FIELD.toString(), "").replace(RECORD.toString(), " "),
                rule.category.name,
                rule.enabled.toString(),
            ).joinToString(FIELD.toString())
        }

    fun decodeAll(encoded: String): List<StoredRule> {
        if (encoded.isBlank()) return emptyList()

        return encoded.split(RECORD).mapNotNull { record ->
            val parts = record.split(FIELD)
            if (parts.size < 4) return@mapNotNull null

            val id = parts[0].toLongOrNull() ?: return@mapNotNull null
            val keyword = parts[1]
            if (keyword.isBlank()) return@mapNotNull null

            val category = runCatching { ScreenshotCategory.valueOf(parts[2]) }.getOrNull()
                ?: return@mapNotNull null

            StoredRule(
                id = id,
                keyword = keyword,
                category = category,
                enabled = parts[3].toBooleanStrictOrNull() ?: true,
            )
        }
    }
}
