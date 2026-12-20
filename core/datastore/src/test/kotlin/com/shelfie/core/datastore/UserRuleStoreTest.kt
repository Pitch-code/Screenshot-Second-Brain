package com.shelfie.core.datastore

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.model.ScreenshotCategory
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UserRuleStoreTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `add returns the stored rule and keeps its id when a keyword is repointed`() = runTest {
        val dataStore = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { File(temporaryFolder.root, "rules.preferences_pb") },
        )
        val store = UserRuleStore(dataStore)

        val created = checkNotNull(store.add("  Zerodha  ", ScreenshotCategory.DOCUMENTS))
        val repointed = checkNotNull(store.add("zerodha", ScreenshotCategory.PAYMENTS))

        assertThat(created).isEqualTo(
            StoredRule(1, "Zerodha", ScreenshotCategory.DOCUMENTS),
        )
        assertThat(repointed.id).isEqualTo(created.id)
        assertThat(repointed.category).isEqualTo(ScreenshotCategory.PAYMENTS)
        assertThat(store.current()).containsExactly(repointed)
    }

    @Test
    fun `deleting the highest rule never reuses its id`() = runTest {
        val dataStore = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { File(temporaryFolder.root, "monotonic.preferences_pb") },
        )
        val store = UserRuleStore(dataStore)

        val first = checkNotNull(store.add("alpha", ScreenshotCategory.DOCUMENTS))
        val deleted = checkNotNull(store.add("beta", ScreenshotCategory.PAYMENTS))
        store.remove(deleted.id)
        val replacement = checkNotNull(store.add("gamma", ScreenshotCategory.STUDY))

        assertThat(first.id).isEqualTo(1L)
        assertThat(deleted.id).isEqualTo(2L)
        assertThat(replacement.id).isEqualTo(3L)
    }

    @Test
    fun `upgrade without an allocation cursor starts above the current maximum`() = runTest {
        val dataStore = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { File(temporaryFolder.root, "upgrade.preferences_pb") },
        )
        dataStore.edit { prefs ->
            prefs[stringPreferencesKey("user_rules_v1")] = RuleCodec.encodeAll(
                listOf(
                    StoredRule(4, "alpha", ScreenshotCategory.DOCUMENTS),
                    StoredRule(9, "beta", ScreenshotCategory.PAYMENTS),
                ),
            )
        }
        val store = UserRuleStore(dataStore)

        // Removing the legacy maximum is the dangerous first post-upgrade edit:
        // remove() must initialise the cursor from the pre-delete rule set.
        store.remove(9)
        val firstNew = checkNotNull(store.add("gamma", ScreenshotCategory.STUDY))
        store.remove(firstNew.id)
        val secondNew = checkNotNull(store.add("delta", ScreenshotCategory.TRAVEL))

        assertThat(firstNew.id).isEqualTo(10L)
        assertThat(secondNew.id).isEqualTo(11L)
    }

    @Test
    fun `invalid legacy rule stays repairable without lowering allocation cursor`() = runTest {
        val dataStore = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { File(temporaryFolder.root, "invalid-upgrade.preferences_pb") },
        )
        dataStore.edit { prefs ->
            prefs[stringPreferencesKey("user_rules_v1")] = RuleCodec.encodeAll(
                listOf(
                    StoredRule(4, "alpha rule", ScreenshotCategory.DOCUMENTS),
                    StoredRule(9, "123456", ScreenshotCategory.PAYMENTS),
                ),
            )
        }
        val store = UserRuleStore(dataStore)

        assertThat(store.current().map { it.id }).containsExactly(4L, 9L).inOrder()
        val added = checkNotNull(store.add("gamma rule", ScreenshotCategory.STUDY))
        val repaired = store.update(
            ruleId = 9L,
            keyword = "payment reference",
            category = ScreenshotCategory.PAYMENTS,
        ) as RuleUpdateResult.Updated

        assertThat(added.id).isEqualTo(10L)
        assertThat(repaired.rule.id).isEqualTo(9L)
        assertThat(repaired.rule.keyword).isEqualTo("payment reference")
        assertThat(store.current().map { it.id }).containsExactly(4L, 9L, 10L).inOrder()
    }

    @Test
    fun `update preserves id and cursor while normalizing the keyword`() = runTest {
        val dataStore = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { File(temporaryFolder.root, "update.preferences_pb") },
        )
        val store = UserRuleStore(dataStore)
        val first = checkNotNull(store.add("alpha rule", ScreenshotCategory.DOCUMENTS))
        val second = checkNotNull(store.add("beta rule", ScreenshotCategory.PAYMENTS))

        val result = store.update(
            ruleId = first.id,
            keyword = "  gamma   rule  ",
            category = ScreenshotCategory.STUDY,
        )

        val updated = result as RuleUpdateResult.Updated
        assertThat(updated.previous).isEqualTo(first)
        assertThat(updated.rule).isEqualTo(
            StoredRule(first.id, "gamma rule", ScreenshotCategory.STUDY),
        )
        assertThat(store.current()).containsExactly(updated.rule, second).inOrder()

        store.remove(second.id)
        val next = checkNotNull(store.add("delta rule", ScreenshotCategory.TRAVEL))
        assertThat(next.id).isEqualTo(3L)
    }

    @Test
    fun `update rejects invalid and duplicate keywords without changing rules`() = runTest {
        val dataStore = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { File(temporaryFolder.root, "update-rejections.preferences_pb") },
        )
        val store = UserRuleStore(dataStore)
        val first = checkNotNull(store.add("alpha rule", ScreenshotCategory.DOCUMENTS))
        val second = checkNotNull(store.add("beta rule", ScreenshotCategory.PAYMENTS))
        val before = store.current()

        val duplicate = store.update(first.id, "  BETA   RULE ", ScreenshotCategory.STUDY)
        val invalid = store.update(first.id, "₹ 1,299", ScreenshotCategory.STUDY)
        val missing = store.update(999L, "gamma rule", ScreenshotCategory.STUDY)

        assertThat(duplicate).isEqualTo(RuleUpdateResult.DuplicateKeyword(second.id))
        assertThat(invalid).isInstanceOf(RuleUpdateResult.InvalidKeyword::class.java)
        assertThat(missing).isEqualTo(RuleUpdateResult.NotFound)
        assertThat(store.current()).containsExactlyElementsIn(before).inOrder()
    }

    @Test
    fun `invalid add never persists or allocates an id`() = runTest {
        val dataStore = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { File(temporaryFolder.root, "invalid-add.preferences_pb") },
        )
        val store = UserRuleStore(dataStore)

        listOf("123456", "OTP 123456", "₹ 500", "to").forEach { keyword ->
            assertThat(store.add(keyword, ScreenshotCategory.STUDY)).isNull()
        }
        val valid = checkNotNull(store.add("  study   notes ", ScreenshotCategory.STUDY))

        assertThat(valid.id).isEqualTo(1L)
        assertThat(valid.keyword).isEqualTo("study notes")
        assertThat(store.current()).containsExactly(valid)
    }

    @Test
    fun `blank keyword is rejected without allocating an id`() = runTest {
        val dataStore = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { File(temporaryFolder.root, "blank.preferences_pb") },
        )
        val store = UserRuleStore(dataStore)

        assertThat(store.add("   ", ScreenshotCategory.STUDY)).isNull()
        assertThat(store.current()).isEmpty()
    }
}
