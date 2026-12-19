package com.shelfie.core.media

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.database.IndexRecoveryBarrier
import com.shelfie.core.database.ShelfieDatabase
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.datastore.ShelfiePreferences
import com.shelfie.core.datastore.UserRuleStore
import com.shelfie.core.model.CategorySource
import com.shelfie.core.model.IndexState
import com.shelfie.core.model.ScreenshotAction
import com.shelfie.core.model.ScreenshotCategory
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Cross-store rule mutation behavior exercised with real DataStore and Room. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ScreenshotRepositoryRuleMutationTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var database: ShelfieDatabase
    private lateinit var dao: ScreenshotDao
    private lateinit var dataStoreScope: CoroutineScope
    private lateinit var repository: ScreenshotRepository

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, ShelfieDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = database.screenshotDao()

        dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dataStore = PreferenceDataStoreFactory.create(
            scope = dataStoreScope,
            produceFile = { File(temporaryFolder.root, "repository-rules.preferences_pb") },
        )
        val accessChecker = MediaAccessChecker(context)
        repository = ScreenshotRepository(
            dao = dao,
            mediaStore = MediaStoreScreenshotSource(
                context = context,
                contentResolver = context.contentResolver,
                accessChecker = accessChecker,
            ),
            preferences = ShelfiePreferences(dataStore),
            ruleStore = UserRuleStore(dataStore),
            accessChecker = accessChecker,
            recoveryBarrier = IndexRecoveryBarrier(dao),
            ruleMutationCoordinator = RuleMutationCoordinator(),
        )
    }

    @After
    fun tearDown() {
        dataStoreScope.cancel()
        database.close()
    }

    @Test
    fun `repointing a keyword refreshes rows owned by its durable id`() = runTest {
        repository.addRuleAndApply("Zerodha", ScreenshotCategory.DOCUMENTS)
        val originalRule = repository.currentRules().single()
        val ownedId = insert(
            category = ScreenshotCategory.DOCUMENTS,
            source = CategorySource.USER_RULE,
            matchedRuleId = originalRule.id,
            primaryValue = "old document value",
        )
        val manualId = insert(
            category = ScreenshotCategory.DOCUMENTS,
            source = CategorySource.MANUAL,
            // Source is authoritative even if legacy/corrupt evidence retained an id.
            matchedRuleId = originalRule.id,
            primaryValue = "manual value",
        )

        repository.addRuleAndApply("zerodha", ScreenshotCategory.PAYMENTS)

        val repointedRule = repository.currentRules().single()
        assertThat(repointedRule.id).isEqualTo(originalRule.id)
        assertThat(repointedRule.category).isEqualTo(ScreenshotCategory.PAYMENTS)

        val owned = row(ownedId)
        assertThat(owned.category).isEqualTo(ScreenshotCategory.PAYMENTS)
        assertThat(owned.categorySource).isEqualTo(CategorySource.USER_RULE)
        assertThat(owned.matchedRuleId).isEqualTo(originalRule.id)
        assertThat(owned.indexState).isEqualTo(IndexState.PENDING)
        assertThat(owned.primaryValue).isNull()
        assertThat(owned.primaryAction).isNull()

        val manual = row(manualId)
        assertThat(manual.category).isEqualTo(ScreenshotCategory.DOCUMENTS)
        assertThat(manual.categorySource).isEqualTo(CategorySource.MANUAL)
        assertThat(manual.primaryValue).isEqualTo("manual value")
    }

    private suspend fun insert(
        category: ScreenshotCategory,
        source: CategorySource,
        matchedRuleId: Long?,
        primaryValue: String,
    ): Long = dao.insertDiscovered(
        ScreenshotEntity(
            mediaStoreId = System.nanoTime(),
            uri = "content://test/$primaryValue",
            displayName = "$primaryValue.png",
            relativePath = "Pictures/Screenshots/",
            dateAdded = 1_800_000_000L,
            sizeBytes = 1_000L,
            width = 1080,
            height = 2400,
            indexState = IndexState.INDEXED,
            category = category,
            categoryConfidence = 1f,
            categorySource = source,
            matchedRuleId = matchedRuleId,
            classifierVersion = 1,
            primaryValue = primaryValue,
            primaryAction = ScreenshotAction.COPY_TEXT,
        ),
    )

    private suspend fun row(id: Long): ScreenshotEntity = dao.byIds(listOf(id)).single()
}
