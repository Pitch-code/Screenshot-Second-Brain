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

data class RuleRestoreImport(
    val keyword: String,
    val category: ScreenshotCategory,
    val enabled: Boolean,
)

data class RuleRestoreMergeResult(
    val created: Int,
    val reused: Int,
    val conflicts: Int,
)

enum class RuleMutationOperation {
    REPOINT,
}

/**
 * Durable hand-off from a committed DataStore edit to Room ownership repair.
 *
 * The marker is stored in the same DataStore transaction as the changed rule and is
 * removed only after Room reconciliation succeeds. Replaying it is intentionally
 * idempotent, so process death before or after the Room write heals on startup.
 */
data class PendingRuleMutation(
    val ruleId: Long,
    val operation: RuleMutationOperation,
    val category: ScreenshotCategory,
)

/** Deterministic result of editing an existing stored rule. */
sealed interface RuleUpdateResult {
    data class Updated(
        val previous: StoredRule,
        val rule: StoredRule,
        val pendingMutation: PendingRuleMutation?,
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

    /**
     * Creates a new rule. Equivalent existing rules are rejected, never repointed.
     *
     * In particular, several legacy records may collapse to the same equivalence
     * key after normalisation. Every id remains visible for Settings repair; an
     * implicit add is not allowed to choose one id and discard the others.
     */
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
            prefs[KEY_NEXT_RULE_ID] = nextId

            if (existing.any { UserRuleKeyword.areEquivalent(it.keyword, normalized) }) {
                return@edit
            }

            check(nextId < Long.MAX_VALUE) { "User rule id space exhausted" }
            val created = StoredRule(nextId, normalized, category)
            prefs[KEY_RULES] = RuleCodec.encodeAll(existing + created)
            prefs[KEY_NEXT_RULE_ID] = nextId + 1L
            stored = created
        }
        return stored
    }

    /**
     * Edits one rule without reallocating its id or moving the allocation cursor.
     *
     * A keyword owned by another rule is rejected instead of silently repointing or
     * merging ids. A semantic keyword/category change writes [PendingRuleMutation]
     * atomically with the rule so Room ownership can be repaired after process death.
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
                    UserRuleKeyword.areEquivalent(it.keyword, validation.normalized)
            }
            if (duplicate != null) {
                result = RuleUpdateResult.DuplicateKeyword(duplicate.id)
                return@edit
            }

            val pendingRaw = prefs[KEY_PENDING_MUTATION].orEmpty()
            val activePending = PendingRuleMutationCodec.decode(pendingRaw)
            if (pendingRaw.isNotEmpty() && activePending == null) {
                // Corrupt markers cannot be replayed; discard them rather than
                // permanently blocking every future Settings edit.
                prefs.remove(KEY_PENDING_MUTATION)
            }
            check(activePending == null) {
                "Pending rule mutation must be reconciled before another edit"
            }

            val updated = previous.copy(
                keyword = validation.normalized,
                category = category,
            )
            val semanticChanged =
                !UserRuleKeyword.areEquivalent(previous.keyword, updated.keyword) ||
                    previous.category != updated.category
            val pending = if (semanticChanged) {
                PendingRuleMutation(
                    ruleId = updated.id,
                    operation = RuleMutationOperation.REPOINT,
                    category = updated.category,
                )
            } else {
                null
            }

            prefs[KEY_RULES] = RuleCodec.encodeAll(
                existing.map { rule -> if (rule.id == ruleId) updated else rule },
            )
            if (pending != null) {
                prefs[KEY_PENDING_MUTATION] = PendingRuleMutationCodec.encode(pending)
            }
            result = RuleUpdateResult.Updated(
                previous = previous,
                rule = updated,
                pendingMutation = pending,
            )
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

    suspend fun pendingMutation(): PendingRuleMutation? {
        var pending: PendingRuleMutation? = null
        dataStore.edit { prefs ->
            val raw = prefs[KEY_PENDING_MUTATION].orEmpty()
            pending = PendingRuleMutationCodec.decode(raw)
            if (raw.isNotEmpty() && pending == null) {
                prefs.remove(KEY_PENDING_MUTATION)
            }
        }
        return pending
    }

    /** Clears only the marker that the caller actually reconciled. */
    suspend fun clearPendingMutation(expected: PendingRuleMutation): Boolean {
        var cleared = false
        dataStore.edit { prefs ->
            val current = PendingRuleMutationCodec.decode(
                prefs[KEY_PENDING_MUTATION].orEmpty(),
            )
            if (current == expected) {
                prefs.remove(KEY_PENDING_MUTATION)
                cleared = true
            }
        }
        return cleared
    }

    // setEnabled lived here and had no callers: the rules screen offers create and
    // delete, not a toggle. [StoredRule.enabled] stays in the model and the codec
    // regardless — it is part of the persisted format, so dropping it would mean a
    // migration for a field that costs nothing to keep round-tripping.

    /**
     * Idempotently appends validated imported rules after all destination rules.
     * Existing order and ids win; entitlement and every non-rule preference are untouched.
     */
    suspend fun mergeForRestore(imports: List<RuleRestoreImport>): RuleRestoreMergeResult {
        var result = RuleRestoreMergeResult(created = 0, reused = 0, conflicts = 0)
        dataStore.edit { prefs ->
            check(prefs[KEY_PENDING_MUTATION].isNullOrEmpty()) {
                "Pending rule mutation must be reconciled before restore"
            }
            val decoded = RuleCodec.decodeAll(prefs[KEY_RULES].orEmpty())
            val merged = normalizedRules(decoded).toMutableList()
            val upgradeNextId = nextIdAfter(decoded.maxOfOrNull { it.id } ?: 0L)
            var nextId = maxOf(
                prefs[KEY_NEXT_RULE_ID] ?: upgradeNextId,
                upgradeNextId,
                FIRST_RULE_ID,
            )
            var created = 0
            var reused = 0
            var conflicts = 0

            imports.forEach { imported ->
                val normalized = UserRuleKeyword.normalizeIfValid(imported.keyword)
                if (normalized == null) {
                    conflicts++
                    return@forEach
                }
                val equivalent = merged.filter {
                    UserRuleKeyword.areEquivalent(it.keyword, normalized)
                }
                when {
                    equivalent.isEmpty() -> {
                        check(nextId < Long.MAX_VALUE) { "User rule id space exhausted" }
                        merged += StoredRule(
                            id = nextId++,
                            keyword = normalized,
                            category = imported.category,
                            enabled = imported.enabled,
                        )
                        created++
                    }
                    equivalent.size == 1 &&
                        equivalent.single().category == imported.category &&
                        equivalent.single().enabled == imported.enabled -> reused++
                    else -> conflicts++
                }
            }

            prefs[KEY_RULES] = RuleCodec.encodeAll(merged)
            prefs[KEY_NEXT_RULE_ID] = nextId
            result = RuleRestoreMergeResult(created, reused, conflicts)
        }
        return result
    }

    suspend fun current(): List<StoredRule> = rules.first()

    /**
     * Normalises historical records without hiding or merging them.
     *
     * Older versions accepted value-shaped keywords. [com.shelfie.core.classify.UserRule]
     * keeps those records inert, but returning them here lets Settings edit or delete
     * them and keeps every Room owner repairable. NFKC/whitespace collisions remain as
     * separate records with their original ids until the user repairs them.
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
        val KEY_PENDING_MUTATION = stringPreferencesKey("user_rule_pending_mutation_v1")
    }
}

/** Encoding for [PendingRuleMutation]. Unknown/corrupt markers remain inert. */
internal object PendingRuleMutationCodec {
    private const val FIELD = '\u001F'

    fun encode(mutation: PendingRuleMutation): String = listOf(
        mutation.ruleId.toString(),
        mutation.operation.name,
        mutation.category.name,
    ).joinToString(FIELD.toString())

    fun decode(encoded: String): PendingRuleMutation? {
        val parts = encoded.split(FIELD)
        if (parts.size != 3) return null
        val ruleId = parts[0].toLongOrNull() ?: return null
        val operation = runCatching { RuleMutationOperation.valueOf(parts[1]) }.getOrNull()
            ?: return null
        val category = runCatching { ScreenshotCategory.valueOf(parts[2]) }.getOrNull()
            ?: return null
        return PendingRuleMutation(ruleId, operation, category)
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
