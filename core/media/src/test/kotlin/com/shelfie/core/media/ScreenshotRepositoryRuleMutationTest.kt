package com.shelfie.core.media

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.database.IndexRecoveryBarrier
import com.shelfie.core.database.ShelfieDatabase
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.FolderEntity
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.database.entity.ScreenshotTextEntity
import com.shelfie.core.datastore.RuleUpdateResult
import com.shelfie.core.datastore.ShelfiePreferences
import com.shelfie.core.datastore.UserRuleStore
import com.shelfie.core.model.CategorySource
import com.shelfie.core.model.IndexState
import com.shelfie.core.model.MediaAccess
import com.shelfie.core.model.ScreenshotAction
import com.shelfie.core.model.ScreenshotCategory
import com.shelfie.core.model.ScreenshotSource
import com.shelfie.core.ocr.BitmapDecoder
import com.shelfie.core.ocr.ThumbnailStore
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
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

    private lateinit var context: Context
    private lateinit var database: ShelfieDatabase
    private lateinit var dao: ScreenshotDao
    private lateinit var dataStoreScope: CoroutineScope
    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var preferences: ShelfiePreferences
    private lateinit var ruleStore: UserRuleStore
    private lateinit var ruleMutationCoordinator: RuleMutationCoordinator
    private lateinit var repository: ScreenshotRepository

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, ShelfieDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = database.screenshotDao()

        dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        dataStore = PreferenceDataStoreFactory.create(
            scope = dataStoreScope,
            produceFile = { File(temporaryFolder.root, "repository-rules.preferences_pb") },
        )
        ruleStore = UserRuleStore(dataStore)
        preferences = ShelfiePreferences(dataStore)
        ruleMutationCoordinator = RuleMutationCoordinator()
        val accessChecker = MediaAccessChecker(context)
        repository = ScreenshotRepository(
            dao = dao,
            mediaStore = MediaStoreScreenshotSource(
                context = context,
                contentResolver = context.contentResolver,
                accessChecker = accessChecker,
            ),
            preferences = preferences,
            ruleStore = ruleStore,
            accessChecker = accessChecker,
            recoveryBarrier = IndexRecoveryBarrier(dao),
            ruleMutationCoordinator = ruleMutationCoordinator,
            deleter = newDeleter(
                requestFactory = AndroidMediaStoreRequestFactory(context.contentResolver),
                pickerFiles = ThumbnailPickerFileDeletionBoundary(
                    ThumbnailStore(
                        context = context,
                        bitmapDecoder = BitmapDecoder(context.contentResolver),
                    ),
                ),
            ),
        )
    }

    @After
    fun tearDown() {
        dataStoreScope.cancel()
        database.close()
    }

    @Test
    fun `Detail creation detects and rejects an equivalent existing rule`() = runTest {
        repository.addRuleAndApply("Zerodha", ScreenshotCategory.DOCUMENTS)
        val originalRule = repository.currentRules().single()
        val ownedId = insert(
            category = ScreenshotCategory.DOCUMENTS,
            source = CategorySource.USER_RULE,
            matchedRuleId = originalRule.id,
            primaryValue = "old document value",
        )

        val preview = checkNotNull(repository.previewRuleMatches("zerodha"))
        val moved = repository.addRuleAndApply("ZERODHA", ScreenshotCategory.PAYMENTS)

        assertThat(preview.existingRules.map { it.id }).containsExactly(originalRule.id)
        assertThat(moved).isEqualTo(0)
        assertThat(repository.currentRules()).containsExactly(originalRule)

        val owned = row(ownedId)
        assertThat(owned.category).isEqualTo(ScreenshotCategory.DOCUMENTS)
        assertThat(owned.categorySource).isEqualTo(CategorySource.USER_RULE)
        assertThat(owned.matchedRuleId).isEqualTo(originalRule.id)
        assertThat(owned.indexState).isEqualTo(IndexState.INDEXED)
        assertThat(owned.primaryValue).isEqualTo("old document value")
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
    fun `case and canonical equivalent edit preserves owned row values and state`() = runTest {
        repository.addRule("Café menu", ScreenshotCategory.DOCUMENTS)
        val rule = repository.currentRules().single()
        val ownedId = insert(
            category = rule.category,
            source = CategorySource.USER_RULE,
            matchedRuleId = rule.id,
            primaryValue = "keep me",
        )

        val result = repository.editRule(
            ruleId = rule.id,
            keyword = "CAFE\u0301 MENU",
            category = rule.category,
        ) as RuleEditResult.Updated

        assertThat(result.rule.keyword).isEqualTo("CAFÉ MENU")
        assertThat(result.requeuedCount).isEqualTo(0)
        assertThat(ruleStore.pendingMutation()).isNull()
        val owned = row(ownedId)
        assertThat(owned.indexState).isEqualTo(IndexState.INDEXED)
        assertThat(owned.primaryValue).isEqualTo("keep me")
        assertThat(owned.primaryAction).isEqualTo(ScreenshotAction.COPY_TEXT)
        assertThat(owned.matchedRuleId).isEqualTo(rule.id)
    }

    @Test
    fun `pending edit recovery repairs Room then clears marker idempotently`() = runTest {
        repository.addRule("alpha rule", ScreenshotCategory.DOCUMENTS)
        val rule = repository.currentRules().single()
        val ownedId = insert(
            category = rule.category,
            source = CategorySource.USER_RULE,
            matchedRuleId = rule.id,
            primaryValue = "stale value",
        )

        val interrupted = ruleStore.update(
            ruleId = rule.id,
            keyword = "beta rule",
            category = ScreenshotCategory.PAYMENTS,
        ) as RuleUpdateResult.Updated
        assertThat(ruleStore.pendingMutation()).isEqualTo(interrupted.pendingMutation)
        assertThat(row(ownedId).category).isEqualTo(ScreenshotCategory.DOCUMENTS)

        assertThat(repository.recoverPendingRuleMutation()).isEqualTo(1)
        assertThat(ruleStore.pendingMutation()).isNull()
        assertThat(row(ownedId).category).isEqualTo(ScreenshotCategory.PAYMENTS)
        assertThat(row(ownedId).indexState).isEqualTo(IndexState.PENDING)

        // Simulate death after the Room side but before marker clearing: replaying
        // the same id/category write is safe and then removes the durable marker.
        val second = ruleStore.update(
            ruleId = rule.id,
            keyword = "gamma rule",
            category = ScreenshotCategory.STUDY,
        ) as RuleUpdateResult.Updated
        val pending = checkNotNull(second.pendingMutation)
        dao.repointRuleAndRequeue(
            ruleId = pending.ruleId,
            category = pending.category,
            classifierVersion = 1,
        )
        assertThat(ruleStore.pendingMutation()).isEqualTo(pending)

        assertThat(repository.recoverPendingRuleMutation()).isEqualTo(1)
        assertThat(ruleStore.pendingMutation()).isNull()
        assertThat(row(ownedId).category).isEqualTo(ScreenshotCategory.STUDY)
        assertThat(row(ownedId).matchedRuleId).isEqualTo(rule.id)
    }

    @Test
    fun `retrying an interrupted edit reports recovered rows for scheduling`() = runTest {
        repository.addRule("alpha rule", ScreenshotCategory.DOCUMENTS)
        val rule = repository.currentRules().single()
        val ownedId = insert(
            category = rule.category,
            source = CategorySource.USER_RULE,
            matchedRuleId = rule.id,
            primaryValue = "stale value",
        )

        val interrupted = ruleStore.update(
            ruleId = rule.id,
            keyword = "beta rule",
            category = ScreenshotCategory.PAYMENTS,
        ) as RuleUpdateResult.Updated
        assertThat(interrupted.pendingMutation).isNotNull()

        val retried = repository.editRule(
            ruleId = rule.id,
            keyword = "beta rule",
            category = ScreenshotCategory.PAYMENTS,
        ) as RuleEditResult.Updated

        assertThat(retried.requeuedCount).isEqualTo(1)
        assertThat(ruleStore.pendingMutation()).isNull()
        assertThat(row(ownedId).category).isEqualTo(ScreenshotCategory.PAYMENTS)
        assertThat(row(ownedId).indexState).isEqualTo(IndexState.PENDING)
    }

    @Test
    fun `legacy equivalent collisions preserve both DataStore ids and Room owners`() = runTest {
        val field = '\u001F'
        dataStore.edit { prefs ->
            prefs[stringPreferencesKey("user_rules_v1")] = listOf(
                listOf("4", "HDFC  Bank", "DOCUMENTS", "true").joinToString(field.toString()),
                listOf("9", "HDFC Bank", "PAYMENTS", "true").joinToString(field.toString()),
            ).joinToString("\n")
        }
        val firstOwner = insert(
            category = ScreenshotCategory.DOCUMENTS,
            source = CategorySource.USER_RULE,
            matchedRuleId = 4L,
            primaryValue = "owner four",
        )
        val secondOwner = insert(
            category = ScreenshotCategory.PAYMENTS,
            source = CategorySource.USER_RULE,
            matchedRuleId = 9L,
            primaryValue = "owner nine",
        )

        val preview = checkNotNull(repository.previewRuleMatches("hdfc bank"))
        val added = repository.addRuleAndApply("HDFC Bank", ScreenshotCategory.STUDY)

        assertThat(preview.existingRules.map { it.id }).containsExactly(4L, 9L).inOrder()
        assertThat(added).isEqualTo(0)
        assertThat(repository.currentRules().map { it.id }).containsExactly(4L, 9L).inOrder()
        assertThat(row(firstOwner).matchedRuleId).isEqualTo(4L)
        assertThat(row(firstOwner).category).isEqualTo(ScreenshotCategory.DOCUMENTS)
        assertThat(row(secondOwner).matchedRuleId).isEqualTo(9L)
        assertThat(row(secondOwner).category).isEqualTo(ScreenshotCategory.PAYMENTS)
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
        assertThat(preview.existingRules).isEmpty()
        assertThat(repository.previewRuleMatches("123456")).isNull()
    }

    @Test
    fun `preview caps at newest 2000 and reports the 2001st row`() = runTest {
        repeat(2_001) { index ->
            val id = insert(
                category = ScreenshotCategory.NOT_SORTED,
                source = CategorySource.UNSORTED,
                matchedRuleId = null,
                primaryValue = "preview-$index",
                dateAdded = index.toLong() + 1L,
            )
            val text = if (index == 0 || index == 2_000) {
                "Café menu"
            } else {
                "unrelated text $index"
            }
            dao.putText(ScreenshotTextEntity(id, text))
        }

        val preview = checkNotNull(repository.previewRuleMatches("Cafe\u0301 menu"))

        // Only the newest match is in the 2,000-row sample. The matching oldest
        // (2,001st) row proves ordering is newest-first rather than insertion order.
        assertThat(preview.matchingCount).isEqualTo(1)
        assertThat(preview.scannedCount).isEqualTo(2_000)
        assertThat(preview.isLimited).isTrue()
    }

    @Test
    fun `reconcile reports picker expiry even when MediaStore access is denied`() = runTest {
        val id = dao.insertDiscovered(
            ScreenshotEntity(
                mediaStoreId = -99L,
                uri = File(temporaryFolder.root, "missing-picker.jpg").absolutePath,
                displayName = "expired-picker.jpg",
                relativePath = "",
                dateAdded = 1,
                sizeBytes = 100,
                width = 10,
                height = 10,
                isDeleted = true,
                deletedAt = 1,
                source = ScreenshotSource.PICKER,
                localThumbnailPath = File(temporaryFolder.root, "missing-picker.jpg").absolutePath,
            ),
        )
        dao.putText(ScreenshotTextEntity(id, "expired private OCR"))

        val report = repository.reconcile(nowSeconds = 30L * 24 * 60 * 60 + 2)

        assertThat(report).isEqualTo(
            ReconcileReport.Completed(discovered = 0, pruned = 0, purged = 1),
        )
        assertThat(dao.entityById(id)).isNull()
        assertThat(dao.textFor(id)).isNull()
    }

    @Test
    fun `reconcile restores only staged media whose file still exists`() = runTest {
        val liveMediaId = 301L
        val missingMediaId = 302L
        val liveRowId = dao.insertDiscovered(
            ScreenshotEntity(
                mediaStoreId = liveMediaId,
                uri = "content://media/external/images/media/$liveMediaId",
                displayName = "Screenshot_live.png",
                relativePath = "Pictures/Screenshots/",
                dateAdded = 3,
                sizeBytes = 100,
                width = 10,
                height = 10,
            ),
        )
        val missingRowId = dao.insertDiscovered(
            ScreenshotEntity(
                mediaStoreId = missingMediaId,
                uri = "content://media/external/images/media/$missingMediaId",
                displayName = "Screenshot_missing.png",
                relativePath = "Pictures/Screenshots/",
                dateAdded = 2,
                sizeBytes = 100,
                width = 10,
                height = 10,
            ),
        )
        dao.stagePermanentConfirmation(listOf(liveRowId, missingRowId))

        val access = FullMediaAccessChecker(context)
        val source = FixedMediaStoreSource(
            context = context,
            accessChecker = access,
            screenshots = listOf(
                MediaStoreScreenshot(
                    mediaStoreId = liveMediaId,
                    uri = "content://media/external/images/media/$liveMediaId",
                    displayName = "Screenshot_live.png",
                    relativePath = "Pictures/Screenshots/",
                    dateAdded = 3,
                    sizeBytes = 100,
                    width = 10,
                    height = 10,
                ),
            ),
            liveIds = setOf(liveMediaId),
        )
        val deleter = newDeleter(
            requestFactory = AndroidMediaStoreRequestFactory(context.contentResolver),
            pickerFiles = PickerFileDeletionBoundary { _, _ -> PickerFileDeletionResult.DELETED },
        )
        val isolatedRepository = ScreenshotRepository(
            dao = dao,
            mediaStore = source,
            preferences = preferences,
            ruleStore = ruleStore,
            accessChecker = access,
            recoveryBarrier = IndexRecoveryBarrier(dao),
            ruleMutationCoordinator = ruleMutationCoordinator,
            deleter = deleter,
        )

        val report = isolatedRepository.reconcile(nowSeconds = 5_000)

        assertThat(report).isEqualTo(
            ReconcileReport.Completed(
                discovered = 0,
                pruned = 1,
                purged = 0,
                stagingRestored = 1,
            ),
        )
        assertThat(dao.entityById(liveRowId)?.isDeleted).isFalse()
        assertThat(dao.entityById(missingRowId)).isNull()
    }

    @Test
    fun `folder rows remain when screenshot finalization fails`() = runTest {
        val folderId = dao.insertFolder(
            FolderEntity(name = "Retry folder", nameKey = "retry folder"),
        )
        val pickerId = dao.insertDiscovered(
            ScreenshotEntity(
                mediaStoreId = -300L,
                uri = File(temporaryFolder.root, "retained-picker.jpg").absolutePath,
                displayName = "retained-picker.jpg",
                relativePath = "",
                dateAdded = 1,
                sizeBytes = 100,
                width = 10,
                height = 10,
                source = ScreenshotSource.PICKER,
                folderId = folderId,
            ),
        )
        val access = MediaAccessChecker(context)
        val failingDeleter = newDeleter(
            requestFactory = AndroidMediaStoreRequestFactory(context.contentResolver),
            pickerFiles = PickerFileDeletionBoundary { _, _ -> PickerFileDeletionResult.RETAINED },
        )
        val isolatedRepository = ScreenshotRepository(
            dao = dao,
            mediaStore = MediaStoreScreenshotSource(
                context = context,
                contentResolver = context.contentResolver,
                accessChecker = access,
            ),
            preferences = preferences,
            ruleStore = ruleStore,
            accessChecker = access,
            recoveryBarrier = IndexRecoveryBarrier(dao),
            ruleMutationCoordinator = ruleMutationCoordinator,
            deleter = failingDeleter,
        )

        val result = isolatedRepository.finalizeFolderDeletion(
            folderIds = listOf(folderId),
            screenshotIds = listOf(pickerId),
        )

        assertThat(result).isEqualTo(
            FolderPermanentDeletionResult.FinalizationFailed(
                PermanentDeletionOutcome(
                    failedCount = 1,
                    restoredRowIds = setOf(pickerId),
                ),
            ),
        )
        assertThat(dao.folderByNameKey("retry folder")?.id).isEqualTo(folderId)
        assertThat(dao.entityById(pickerId)?.isDeleted).isFalse()
        assertThat(dao.entityById(pickerId)?.folderId).isEqualTo(folderId)
    }

    @Test
    fun `reconcile continues discovery and pruning after picker expiry failure`() = runTest {
        val expiredPickerId = dao.insertDiscovered(
            ScreenshotEntity(
                mediaStoreId = -200L,
                uri = File(temporaryFolder.root, "undeletable-picker.jpg").absolutePath,
                displayName = "undeletable-picker.jpg",
                relativePath = "",
                dateAdded = 1,
                sizeBytes = 100,
                width = 10,
                height = 10,
                isDeleted = true,
                deletedAt = 1,
                source = ScreenshotSource.PICKER,
            ),
        )
        dao.putText(ScreenshotTextEntity(expiredPickerId, "retry private OCR"))

        val staleMediaId = 200L
        val staleRowId = dao.insertDiscovered(
            ScreenshotEntity(
                mediaStoreId = staleMediaId,
                uri = "content://media/external/images/media/$staleMediaId",
                displayName = "Screenshot_stale.png",
                relativePath = "Pictures/Screenshots/",
                dateAdded = 2,
                sizeBytes = 100,
                width = 10,
                height = 10,
            ),
        )
        dao.putText(ScreenshotTextEntity(staleRowId, "stale OCR"))

        val discoveredMediaId = 201L
        val access = FullMediaAccessChecker(context)
        val source = FixedMediaStoreSource(
            context = context,
            accessChecker = access,
            screenshots = listOf(
                MediaStoreScreenshot(
                    mediaStoreId = discoveredMediaId,
                    uri = "content://media/external/images/media/$discoveredMediaId",
                    displayName = "Screenshot_new.png",
                    relativePath = "Pictures/Screenshots/",
                    dateAdded = 3,
                    sizeBytes = 100,
                    width = 10,
                    height = 10,
                ),
            ),
            liveIds = setOf(discoveredMediaId),
        )
        val failingPickerDeleter = newDeleter(
            requestFactory = AndroidMediaStoreRequestFactory(context.contentResolver),
            pickerFiles = PickerFileDeletionBoundary { _, _ -> PickerFileDeletionResult.RETAINED },
        )
        val isolatedRepository = ScreenshotRepository(
            dao = dao,
            mediaStore = source,
            preferences = preferences,
            ruleStore = ruleStore,
            accessChecker = access,
            recoveryBarrier = IndexRecoveryBarrier(dao),
            ruleMutationCoordinator = ruleMutationCoordinator,
            deleter = failingPickerDeleter,
        )

        val now = 30L * 24 * 60 * 60 + 2
        val report = isolatedRepository.reconcile(nowSeconds = now)

        assertThat(report).isEqualTo(
            ReconcileReport.Completed(
                discovered = 1,
                pruned = 1,
                purged = 0,
                purgeFailed = 1,
                purgeHidden = 1,
            ),
        )
        assertThat(dao.entityById(expiredPickerId)?.isDeleted).isTrue()
        assertThat(dao.entityById(expiredPickerId)?.deletedAt)
            .isEqualTo(com.shelfie.core.database.dao.PERMANENT_DELETION_PENDING_AT)
        assertThat(dao.entityById(staleRowId)).isNull()
        assertThat(dao.idForMediaStoreId(discoveredMediaId)).isNotNull()
        assertThat(preferences.lastReconcileAt.first()).isEqualTo(now)
    }

    private fun newDeleter(
        requestFactory: MediaStoreRequestFactory,
        pickerFiles: PickerFileDeletionBoundary,
    ): ScreenshotDeleter {
        val reminderStateCoordinator = ReminderStateCoordinator()
        val reminderScheduler = ReminderScheduler(
            dao,
            NoOpReminderWorkOperations,
            reminderStateCoordinator,
        )
        return ScreenshotDeleter(
            dao = dao,
            requestFactory = requestFactory,
            pickerFiles = pickerFiles,
            mediaMutationCoordinator = MediaMutationCoordinator(),
            reminderScheduler = reminderScheduler,
            reminderStateCoordinator = reminderStateCoordinator,
        )
    }

    private suspend fun insert(
        category: ScreenshotCategory,
        source: CategorySource,
        matchedRuleId: Long?,
        primaryValue: String,
        folderId: Long? = null,
        dateAdded: Long = 1_800_000_000L,
    ): Long = dao.insertDiscovered(
        ScreenshotEntity(
            mediaStoreId = System.nanoTime(),
            uri = "content://test/$primaryValue",
            displayName = "$primaryValue.png",
            relativePath = "Pictures/Screenshots/",
            dateAdded = dateAdded,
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

    private object NoOpReminderWorkOperations : ReminderWorkOperations {
        override suspend fun enqueue(spec: ReminderScheduleSpec) = Unit
        override suspend fun cancelGeneration(screenshotId: Long, targetEpochSeconds: Long) = Unit
        override suspend fun cancelNotification(screenshotId: Long) = Unit
        override suspend fun cancelAll(screenshotId: Long) = Unit
    }

    private class FullMediaAccessChecker(context: Context) : MediaAccessChecker(context) {
        override fun current(): MediaAccess = MediaAccess.FULL
        override fun canReadAnyMedia(): Boolean = true
    }

    private class FixedMediaStoreSource(
        context: Context,
        accessChecker: MediaAccessChecker,
        private val screenshots: List<MediaStoreScreenshot>,
        private val liveIds: Set<Long>,
    ) : MediaStoreScreenshotSource(context, context.contentResolver, accessChecker) {
        override suspend fun queryScreenshotsSince(
            sinceDateAddedSeconds: Long,
            limit: Int,
            includeFolders: Set<String>,
        ): List<MediaStoreScreenshot> = screenshots

        override suspend fun queryAllImageIds(): Set<Long> = liveIds
    }
}
