package com.shelfie.core.database

import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.database.entity.FolderEntity
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.model.CategorySource
import com.shelfie.core.model.ScreenshotCategory
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OrganizationBackupDaoTest {

    private lateinit var database: ShelfieDatabase
    private val dao get() = database.screenshotDao()

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            ShelfieDatabase::class.java,
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun `restore merges organization non-destructively and is idempotent`() = runTest {
        val existingFolderId = dao.insertFolder(
            FolderEntity(name = "Existing", nameKey = "existing", icon = "WORK"),
        )
        val empty = insert(mediaStoreId = 1)
        val destinationOwned = insert(
            mediaStoreId = 2,
            note = "Destination note",
            folderId = existingFolderId,
            category = ScreenshotCategory.PAYMENTS,
            source = CategorySource.MANUAL,
        )
        val folders = listOf(
            FolderEntity(name = "Existing", nameKey = "existing", icon = "STAR"),
            FolderEntity(name = "Receipts", nameKey = "receipts", icon = "MONEY"),
        )
        val mutations = listOf(
            OrganizationRestoreMutation(
                screenshotId = empty,
                note = "Imported note",
                keep = true,
                folderNameKey = "receipts",
                manualCategory = ScreenshotCategory.DOCUMENTS,
            ),
            OrganizationRestoreMutation(
                screenshotId = destinationOwned,
                note = "Different imported note",
                keep = true,
                folderNameKey = "receipts",
                manualCategory = ScreenshotCategory.DOCUMENTS,
            ),
        )

        val first = dao.applyOrganizationRestore(folders, mutations)

        assertThat(first.foldersCreated).isEqualTo(1)
        assertThat(first.itemsUpdated).isEqualTo(2)
        assertThat(first.conflicts).isEqualTo(4)
        val restored = dao.entityById(empty)!!
        assertThat(restored.userNote).isEqualTo("Imported note")
        assertThat(restored.isKept).isTrue()
        assertThat(restored.category).isEqualTo(ScreenshotCategory.DOCUMENTS)
        assertThat(restored.categorySource).isEqualTo(CategorySource.MANUAL)
        assertThat(restored.folderId).isEqualTo(dao.folderByNameKey("receipts")!!.id)

        val preserved = dao.entityById(destinationOwned)!!
        assertThat(preserved.userNote).isEqualTo("Destination note")
        assertThat(preserved.folderId).isEqualTo(existingFolderId)
        assertThat(preserved.category).isEqualTo(ScreenshotCategory.PAYMENTS)
        assertThat(preserved.isKept).isTrue()
        assertThat(dao.folderByNameKey("existing")!!.icon).isEqualTo("WORK")

        val second = dao.applyOrganizationRestore(folders, mutations)
        assertThat(second.foldersCreated).isEqualTo(0)
        assertThat(second.itemsUpdated).isEqualTo(0)
        assertThat(second.conflicts).isEqualTo(4)
    }

    @Test
    fun `backup rows exclude unorganized deleted and automatic-only screenshots`() = runTest {
        insert(mediaStoreId = 1)
        val kept = insert(mediaStoreId = 2, kept = true)
        val noted = insert(mediaStoreId = 3, note = "note")
        insert(mediaStoreId = 4, kept = true, deleted = true)

        assertThat(dao.rowsForOrganizationBackup().map { it.id })
            .containsExactly(kept, noted)
            .inOrder()
    }

    private suspend fun insert(
        mediaStoreId: Long,
        note: String? = null,
        kept: Boolean = false,
        folderId: Long? = null,
        category: ScreenshotCategory = ScreenshotCategory.NOT_SORTED,
        source: CategorySource = CategorySource.UNSORTED,
        deleted: Boolean = false,
    ): Long = dao.insertDiscovered(
        ScreenshotEntity(
            mediaStoreId = mediaStoreId,
            uri = "content://organization/$mediaStoreId",
            displayName = "$mediaStoreId.png",
            relativePath = "Pictures/Screenshots/",
            dateAdded = mediaStoreId,
            sizeBytes = 100,
            width = 10,
            height = 20,
            category = category,
            categorySource = source,
            userNote = note,
            isKept = kept,
            folderId = folderId,
            isDeleted = deleted,
        ),
    )
}
