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
