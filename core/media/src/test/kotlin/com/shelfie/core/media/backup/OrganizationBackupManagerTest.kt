package com.shelfie.core.media.backup

import android.content.Context
import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.database.ShelfieDatabase
import com.shelfie.core.database.entity.FolderEntity
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.database.entity.ScreenshotTextEntity
import com.shelfie.core.datastore.UserRuleStore
import com.shelfie.core.media.ContentDigestResult
import com.shelfie.core.media.ContentDigestService
import com.shelfie.core.media.RuleMutationCoordinator
import com.shelfie.core.model.CategorySource
import com.shelfie.core.model.ScreenshotCategory
import java.io.File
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OrganizationBackupManagerTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var database: ShelfieDatabase

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, ShelfieDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        File(context.filesDir, "organization_restore_pending.json").delete()
    }

    @After
    fun tearDown() {
        database.close()
        File(context.filesDir, "organization_restore_pending.json").delete()
    }

    @Test
    fun `confirmation revalidates bytes instead of applying stale preview`() = runTest {
        val dao = database.screenshotDao()
        val dataStore = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { File(temporaryFolder.root, "stale.preferences_pb") },
        )
        var digest = "11".repeat(32)
        val manager = OrganizationBackupManager(
            context,
            dao,
            UserRuleStore(dataStore),
            ContentDigestService { _, _ -> ContentDigestResult.Complete(digest, 10) },
            RuleMutationCoordinator(),
        )
        val id = dao.insertDiscovered(
            ScreenshotEntity(
                mediaStoreId = 30,
                uri = "content://stale/30",
                displayName = "30.png",
                relativePath = "",
                dateAdded = 30,
                sizeBytes = 10,
                width = 10,
                height = 20,
                isKept = true,
            ),
        )
        val file = File(temporaryFolder.root, "stale.json")
        manager.backupTo(Uri.fromFile(file))
        database.openHelper.writableDatabase.execSQL(
            "UPDATE screenshots SET is_kept = 0 WHERE id = $id",
        )
        val plan = (
            manager.previewRestore(Uri.fromFile(file)) as OrganizationBackupOperation.Success
        ).value
        assertThat(plan.summary.matched).isEqualTo(1)

        digest = "22".repeat(32)
        val applied = manager.applyRestore(plan) as OrganizationBackupOperation.Success

        assertThat(applied.value.unmatched).isEqualTo(1)
        assertThat(applied.value.itemsUpdated).isEqualTo(0)
        assertThat(dao.entityById(id)!!.isKept).isFalse()
    }

    @Test
    fun `journal remains recoverable when a pending rule mutation blocks apply`() = runTest {
        val dao = database.screenshotDao()
        val dataStore = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { File(temporaryFolder.root, "journal.preferences_pb") },
        )
        val store = UserRuleStore(dataStore)
        val manager = OrganizationBackupManager(
            context,
            dao,
            store,
            ContentDigestService { _, _ -> ContentDigestResult.Complete("33".repeat(32), 10) },
            RuleMutationCoordinator(),
        )
        val id = dao.insertDiscovered(
            ScreenshotEntity(
                mediaStoreId = 31,
                uri = "content://journal/31",
                displayName = "31.png",
                relativePath = "",
                dateAdded = 31,
                sizeBytes = 10,
                width = 10,
                height = 20,
                isKept = true,
            ),
        )
        val file = File(temporaryFolder.root, "journal.json")
        manager.backupTo(Uri.fromFile(file))
        database.openHelper.writableDatabase.execSQL(
            "UPDATE screenshots SET is_kept = 0 WHERE id = $id",
        )
        val plan = (
            manager.previewRestore(Uri.fromFile(file)) as OrganizationBackupOperation.Success
        ).value
        val rule = checkNotNull(store.add("alpha rule", ScreenshotCategory.DOCUMENTS))
        val update = store.update(rule.id, "beta rule", ScreenshotCategory.PAYMENTS)
            as com.shelfie.core.datastore.RuleUpdateResult.Updated
        val blocked = manager.applyRestore(plan)
        assertThat(blocked).isEqualTo(
            OrganizationBackupOperation.Failure(
                OrganizationBackupFailure.INCOMPLETE_RULE_MUTATION,
            ),
        )
        assertThat(dao.entityById(id)!!.isKept).isFalse()

        assertThat(store.clearPendingMutation(checkNotNull(update.pendingMutation))).isTrue()
        val recovered = manager.recoverPendingRestore()
            as OrganizationBackupOperation.Success

        assertThat(recovered.value.itemsUpdated).isEqualTo(1)
        assertThat(dao.entityById(id)!!.isKept).isTrue()
        assertThat(manager.recoverPendingRestore()).isNull()
    }

    @Test
    fun `restore leaves exact duplicate destination matches ambiguous`() = runTest {
        val dao = database.screenshotDao()
        val dataStore = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { File(temporaryFolder.root, "ambiguous.preferences_pb") },
        )
        val manager = OrganizationBackupManager(
            context = context,
            dao = dao,
            ruleStore = UserRuleStore(dataStore),
            digestService = ContentDigestService { _, _ ->
                ContentDigestResult.Complete("cd".repeat(32), bytesRead = 10)
            },
            ruleMutationCoordinator = RuleMutationCoordinator(),
        )
        dao.insertDiscovered(
            ScreenshotEntity(
                mediaStoreId = 1,
                uri = "content://duplicate/1",
                displayName = "one.png",
                relativePath = "",
                dateAdded = 1,
                sizeBytes = 10,
                width = 10,
                height = 20,
                isKept = true,
            ),
        )
        val file = File(temporaryFolder.root, "ambiguous.json")
        assertThat(manager.backupTo(Uri.fromFile(file)))
            .isInstanceOf(OrganizationBackupOperation.Success::class.java)
        dao.insertDiscovered(
            ScreenshotEntity(
                mediaStoreId = 2,
                uri = "content://duplicate/2",
                displayName = "two.png",
                relativePath = "",
                dateAdded = 2,
                sizeBytes = 999,
                width = 0,
                height = 0,
            ),
        )

        val preview = manager.previewRestore(Uri.fromFile(file))
            as OrganizationBackupOperation.Success

        assertThat(preview.value.summary.matched).isEqualTo(0)
        assertThat(preview.value.summary.ambiguous).isEqualTo(1)
        assertThat(preview.value.mutations).isEmpty()
    }

    @Test
    fun `backup excludes sensitive data and restore merges organization`() = runTest {
        val dao = database.screenshotDao()
        val dataStore = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { File(temporaryFolder.root, "backup.preferences_pb") },
        )
        val supporterKey = booleanPreferencesKey("supporter_unlocked")
        dataStore.edit { it[supporterKey] = true }
        val ruleStore = UserRuleStore(dataStore)
        val rule = checkNotNull(ruleStore.add("Zerodha", ScreenshotCategory.PAYMENTS))
        val receiptsId = dao.insertFolder(
            FolderEntity(name = "Receipts", nameKey = "receipts", icon = "MONEY"),
        )
        dao.insertFolder(FolderEntity(name = "Empty", nameKey = "empty", icon = "STAR"))
        val screenshotId = dao.insertDiscovered(
            ScreenshotEntity(
                mediaStoreId = 77,
                uri = "content://private/account-statement",
                displayName = "secret-bank-name.png",
                relativePath = "Pictures/Screenshots/",
                dateAdded = 100,
                sizeBytes = 10,
                width = 1080,
                height = 2400,
                category = ScreenshotCategory.DOCUMENTS,
                categorySource = CategorySource.MANUAL,
                primaryValue = "OTP-948201",
                folderId = receiptsId,
                userNote = "Submit before Friday",
                isKept = true,
            ),
        )
        dao.putText(ScreenshotTextEntity(screenshotId, "private recognised bank text"))
        val digest = "ab".repeat(32)
        val manager = OrganizationBackupManager(
            context = context,
            dao = dao,
            ruleStore = ruleStore,
            digestService = ContentDigestService { _, _ ->
                ContentDigestResult.Complete(digest, bytesRead = 10)
            },
            ruleMutationCoordinator = RuleMutationCoordinator(),
        )
        val backupFile = File(temporaryFolder.root, "organization.json")

        val backup = manager.backupTo(Uri.fromFile(backupFile))

        assertThat(backup).isInstanceOf(OrganizationBackupOperation.Success::class.java)
        val backupResult = (backup as OrganizationBackupOperation.Success).value
        assertThat(backupResult).isEqualTo(OrganizationBackupResult(2, 1, 1, 0))
        val json = backupFile.readText()
        listOf(
            "content://private/account-statement",
            "secret-bank-name.png",
            "private recognised bank text",
            "OTP-948201",
            "supporter_unlocked",
            "reminderAt",
            "openCount",
        ).forEach { sensitive -> assertThat(json).doesNotContain(sensitive) }

        database.openHelper.writableDatabase.execSQL("DELETE FROM folders")
        database.openHelper.writableDatabase.execSQL(
            """
            UPDATE screenshots
            SET folder_id = NULL,
                user_note = NULL,
                is_kept = 0,
                category = 'NOT_SORTED',
                category_source = 'UNSORTED'
            WHERE id = $screenshotId
            """.trimIndent(),
        )
        ruleStore.remove(rule.id)

        val preview = manager.previewRestore(Uri.fromFile(backupFile))
        assertThat(preview).isInstanceOf(OrganizationBackupOperation.Success::class.java)
        val plan = (preview as OrganizationBackupOperation.Success).value
        assertThat(plan.summary).isEqualTo(
            OrganizationRestorePreview(1, 0, 0, folders = 2, rules = 1),
        )

        val restore = manager.applyRestore(plan)
        assertThat(restore).isInstanceOf(OrganizationBackupOperation.Success::class.java)
        val restored = (restore as OrganizationBackupOperation.Success).value
        assertThat(restored.itemsUpdated).isEqualTo(1)
        assertThat(restored.foldersCreated).isEqualTo(2)
        assertThat(restored.rulesCreated).isEqualTo(1)
        val row = dao.entityById(screenshotId)!!
        assertThat(row.userNote).isEqualTo("Submit before Friday")
        assertThat(row.isKept).isTrue()
        assertThat(row.category).isEqualTo(ScreenshotCategory.DOCUMENTS)
        assertThat(row.categorySource).isEqualTo(CategorySource.MANUAL)
        assertThat(row.folderId).isEqualTo(dao.folderByNameKey("receipts")!!.id)
        assertThat(dao.folderByNameKey("empty")).isNotNull()
        assertThat(ruleStore.current().single().keyword).isEqualTo("Zerodha")
        assertThat(dataStore.data.first()[supporterKey]).isTrue()

        val repeated = manager.applyRestore(plan) as OrganizationBackupOperation.Success
        assertThat(repeated.value.itemsUpdated).isEqualTo(0)
        assertThat(repeated.value.foldersCreated).isEqualTo(0)
        assertThat(repeated.value.rulesCreated).isEqualTo(0)
    }
}
