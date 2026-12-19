package com.shelfie.core.datastore

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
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
