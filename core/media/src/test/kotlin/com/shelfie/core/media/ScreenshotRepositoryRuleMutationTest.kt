package com.shelfie.core.media

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.database.IndexRecoveryBarrier
import com.shelfie.core.database.ShelfieDatabase
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.database.entity.ScreenshotTextEntity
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

    @Test
    fun `editing a rule preserves its id manual ownership and folder assignment`() = runTest {
        repository.addRuleAndApply("alpha rule", ScreenshotCategory.DOCUMENTS)
        val rule = repository.currentRules().single()
        val ownedId = insert(
            category = ScreenshotCategory.DOCUMENTS,
            source = CategorySource.USER_RULE,
            matchedRuleId = rule.id,
            primaryValue = "owned",
        )
        val manualId = insert(
            category = ScreenshotCategory.DOCUMENTS,
            source = CategorySource.MANUAL,
            matchedRuleId = rule.id,
            primaryValue = "manual",
        )
        val filedId = insert(
            category = ScreenshotCategory.DOCUMENTS,
            source = CategorySource.USER_RULE,
            matchedRuleId = rule.id,
            primaryValue = "filed",
            folderId = 44L,
        )

        val result = repository.editRule(
            ruleId = rule.id,
            keyword = "  gamma   rule ",
            category = ScreenshotCategory.PAYMENTS,
        ) as RuleEditResult.Updated

        assertThat(result.rule.id).isEqualTo(rule.id)
        assertThat(result.rule.keyword).isEqualTo("gamma rule")
        assertThat(result.requeuedCount).isEqualTo(2)
        assertThat(repository.currentRules()).containsExactly(result.rule)

        val owned = row(ownedId)
        assertThat(owned.category).isEqualTo(ScreenshotCategory.PAYMENTS)
        assertThat(owned.indexState).isEqualTo(IndexState.PENDING)
        assertThat(owned.matchedRuleId).isEqualTo(rule.id)

        val manual = row(manualId)
        assertThat(manual.category).isEqualTo(ScreenshotCategory.DOCUMENTS)
        assertThat(manual.indexState).isEqualTo(IndexState.INDEXED)
        assertThat(manual.primaryValue).isEqualTo("manual")

        val filed = row(filedId)
        assertThat(filed.category).isEqualTo(ScreenshotCategory.PAYMENTS)
        assertThat(filed.indexState).isEqualTo(IndexState.PENDING)
        assertThat(filed.matchedRuleId).isEqualTo(rule.id)
        assertThat(filed.folderId).isEqualTo(44L)
    }

    @Test
    fun `edit rejects invalid and duplicate keywords without touching either store`() = runTest {
        repository.addRule("alpha rule", ScreenshotCategory.DOCUMENTS)
        repository.addRule("beta rule", ScreenshotCategory.PAYMENTS)
        val rules = repository.currentRules()
        val first = rules.first { it.keyword == "alpha rule" }
        val second = rules.first { it.keyword == "beta rule" }
        val ownedId = insert(
            category = first.category,
            source = CategorySource.USER_RULE,
            matchedRuleId = first.id,
            primaryValue = "owned",
        )

        val invalid = repository.editRule(
            first.id,
            "OTP 123456",
            ScreenshotCategory.STUDY,
        )
        val duplicate = repository.editRule(
            first.id,
            "  BETA   RULE ",
            ScreenshotCategory.STUDY,
        )

        assertThat(invalid).isInstanceOf(RuleEditResult.InvalidKeyword::class.java)
        assertThat(duplicate).isEqualTo(RuleEditResult.DuplicateKeyword(second.id))
        assertThat(repository.currentRules()).containsExactlyElementsIn(rules).inOrder()
        assertThat(row(ownedId).category).isEqualTo(first.category)
        assertThat(row(ownedId).indexState).isEqualTo(IndexState.INDEXED)
    }

    @Test
    fun `edit can apply its new keyword to matching safe backlog rows`() = runTest {
        repository.addRule("alpha rule", ScreenshotCategory.DOCUMENTS)
        val rule = repository.currentRules().single()
        val matchingId = insert(
            category = ScreenshotCategory.NOT_SORTED,
            source = CategorySource.UNSORTED,
            matchedRuleId = null,
            primaryValue = "matching",
        )
        val otherId = insert(
            category = ScreenshotCategory.NOT_SORTED,
            source = CategorySource.UNSORTED,
            matchedRuleId = null,
            primaryValue = "other",
        )
        dao.putText(ScreenshotTextEntity(matchingId, "A GAMMA   RULE appears here"))
        dao.putText(ScreenshotTextEntity(otherId, "Nothing relevant here"))

        val result = repository.editRule(
            ruleId = rule.id,
            keyword = "gamma rule",
            category = ScreenshotCategory.STUDY,
            applyToBacklog = true,
        ) as RuleEditResult.Updated

        assertThat(result.backlogUpdatedCount).isEqualTo(1)
        assertThat(row(matchingId).category).isEqualTo(ScreenshotCategory.STUDY)
        assertThat(row(matchingId).categorySource).isEqualTo(CategorySource.USER_RULE)
        assertThat(row(matchingId).matchedRuleId).isEqualTo(rule.id)
        assertThat(row(otherId).category).isEqualTo(ScreenshotCategory.NOT_SORTED)
        assertThat(row(otherId).categorySource).isEqualTo(CategorySource.UNSORTED)
    }

    @Test
    fun `preview counts only matching live unfiled unsorted rows`() = runTest {
        val first = insert(
            category = ScreenshotCategory.NOT_SORTED,
            source = CategorySource.UNSORTED,
            matchedRuleId = null,
            primaryValue = "first",
        )
        val second = insert(
            category = ScreenshotCategory.NOT_SORTED,
            source = CategorySource.UNSORTED,
            matchedRuleId = null,
            primaryValue = "second",
        )
        val largerWord = insert(
            category = ScreenshotCategory.NOT_SORTED,
            source = CategorySource.UNSORTED,
            matchedRuleId = null,
            primaryValue = "larger",
        )
        val manual = insert(
            category = ScreenshotCategory.NOT_SORTED,
            source = CategorySource.MANUAL,
            matchedRuleId = null,
            primaryValue = "manual-preview",
        )
        val filed = insert(
            category = ScreenshotCategory.NOT_SORTED,
            source = CategorySource.UNSORTED,
            matchedRuleId = null,
            primaryValue = "filed-preview",
            folderId = 9L,
        )
        dao.putText(ScreenshotTextEntity(first, "HDFC Bank statement"))
        dao.putText(ScreenshotTextEntity(second, "your hdfc   BANK account"))
        dao.putText(ScreenshotTextEntity(largerWord, "MYHDFC Bank account"))
        dao.putText(ScreenshotTextEntity(manual, "HDFC Bank manual"))
        dao.putText(ScreenshotTextEntity(filed, "HDFC Bank filed"))

        val preview = checkNotNull(repository.previewRuleMatches(" hdfc   bank "))

        assertThat(preview.keyword).isEqualTo("hdfc bank")
        assertThat(preview.matchingCount).isEqualTo(2)
        assertThat(preview.scannedCount).isEqualTo(3)
        assertThat(preview.isLimited).isFalse()
        assertThat(repository.previewRuleMatches("123456")).isNull()
    }

    private suspend fun insert(
        category: ScreenshotCategory,
        source: CategorySource,
        matchedRuleId: Long?,
        primaryValue: String,
        folderId: Long? = null,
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
            folderId = folderId,
        ),
    )

    private suspend fun row(id: Long): ScreenshotEntity = dao.byIds(listOf(id)).single()
}
