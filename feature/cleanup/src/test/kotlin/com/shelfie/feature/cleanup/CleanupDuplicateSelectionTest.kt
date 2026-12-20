package com.shelfie.feature.cleanup

import android.content.Context
import android.content.IntentSender
import android.net.Uri
import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.database.ShelfieDatabase
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.database.entity.ScreenshotTextEntity
import com.shelfie.core.media.CleanupAnalyzer
import com.shelfie.core.media.ContentDigestResult
import com.shelfie.core.media.ContentDigestService
import com.shelfie.core.media.MediaMutationCoordinator
import com.shelfie.core.media.MediaStoreRequestFactory
import com.shelfie.core.media.PickerFileDeletionBoundary
import com.shelfie.core.media.PickerFileDeletionResult
import com.shelfie.core.media.ReminderScheduleSpec
import com.shelfie.core.media.ReminderScheduler
import com.shelfie.core.media.ReminderStateCoordinator
import com.shelfie.core.media.ReminderWorkOperations
import com.shelfie.core.media.ScreenshotDeleter
import com.shelfie.core.model.IndexState
import com.shelfie.core.model.ScreenshotSource
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CleanupDuplicateSelectionTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var database: ShelfieDatabase
    private lateinit var dao: ScreenshotDao
    private lateinit var viewModel: CleanupViewModel
    private lateinit var pickerDirectory: File
    private lateinit var insertedRows: Map<Long, ScreenshotEntity>
    private val deletedPickerMediaIds = mutableListOf<Long>()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        val context: Context = RuntimeEnvironment.getApplication()
        pickerDirectory = File(context.cacheDir, "cleanup-duplicate-selection").apply {
            deleteRecursively()
            mkdirs()
        }
        database = Room.inMemoryDatabaseBuilder(context, ShelfieDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = database.screenshotDao()
        insertedRows = runBlocking {
            listOf(
                insert(label = 1, blurScore = 300f),
                insert(label = 2, blurScore = 200f),
                insert(label = 3, blurScore = 100f),
            ).associateBy(ScreenshotEntity::id)
        }

        val reminderStateCoordinator = ReminderStateCoordinator()
        val reminderScheduler = ReminderScheduler(
            dao,
            NoOpReminderWorkOperations,
            reminderStateCoordinator,
        )
        val deleter = ScreenshotDeleter(
            dao = dao,
            requestFactory = UnusedRequestFactory,
            pickerFiles = PickerFileDeletionBoundary { mediaStoreId, _ ->
                deletedPickerMediaIds += mediaStoreId
                val row = insertedRows.values.single { it.mediaStoreId == mediaStoreId }
                val file = File(checkNotNull(row.localThumbnailPath))
                if (!file.exists() || file.delete()) {
                    PickerFileDeletionResult.DELETED
                } else {
                    PickerFileDeletionResult.RETAINED
                }
            },
            mediaMutationCoordinator = MediaMutationCoordinator(),
            reminderScheduler = reminderScheduler,
            reminderStateCoordinator = reminderStateCoordinator,
        )
        viewModel = CleanupViewModel(
            analyzer = CleanupAnalyzer(
                dao = dao,
                contentDigestService = ContentDigestService { location, _ ->
                    // Different complete bytes keep this group labelled Similar,
                    // while all members remain known-readable for keeper ranking.
                    ContentDigestResult.Complete("digest-$location", bytesRead = 1)
                },
            ),
            deleter = deleter,
        )
    }

    @After
    fun tearDown() {
        database.close()
        pickerDirectory.deleteRecursively()
        Dispatchers.resetMain()
    }

    @Test
    fun `near groups start empty and keeper changes preserve selection invariants`() =
        runTest(dispatcher) {
            val original = awaitDuplicateGroup()
            assertThat(original.keep.id).isEqualTo(original.allMembers.first().id)

            viewModel.onCategoryOpened(CleanupGroup.DUPLICATES)
            assertThat(viewModel.state.value.selectedIds).isEmpty()

            // A keeper and an unrelated id are never selectable through this review.
            viewModel.onToggleSelected(original.keep.id)
            viewModel.onToggleSelected(Long.MAX_VALUE)
            assertThat(viewModel.state.value.selectedIds).isEmpty()

            viewModel.onSelectAll()
            assertThat(viewModel.state.value.selectedIds)
                .containsExactlyElementsIn(original.removable.map { it.id })

            val newKeeper = original.removable.first()
            val stillRemovable = original.removable.last()
            viewModel.onDuplicateKeeperChanged(original.id, newKeeper.id)

            val updated = viewModel.state.value.report.duplicateGroups.single()
            assertThat(updated.keep.id).isEqualTo(newKeeper.id)
            assertThat(viewModel.state.value.selectedIds).doesNotContain(newKeeper.id)
            assertThat(viewModel.state.value.selectedIds).doesNotContain(original.keep.id)
            assertThat(viewModel.state.value.selectedIds).contains(stillRemovable.id)

            // A later explicit Select all may select the old keeper now that it is removable.
            viewModel.onSelectAll()
            assertThat(viewModel.state.value.selectedIds)
                .containsExactlyElementsIn(updated.removable.map { it.id })
            assertThat(viewModel.state.value.selectedIds).doesNotContain(updated.keep.id)

            // Re-analysis may restore the recommendation, but it cannot leave that
            // newly kept member selected from the previous review state.
            viewModel.refresh()
            var attempts = 0
            while (viewModel.state.value.isLoading && attempts++ < 100) {
                advanceUntilIdle()
                Thread.sleep(10)
            }
            val refreshed = viewModel.state.value.report.duplicateGroups.single()
            assertThat(viewModel.state.value.selectedIds).doesNotContain(refreshed.keep.id)
            assertThat(viewModel.state.value.selectedIds).containsExactly(stillRemovable.id)
        }

    @Test
    fun `picker cleanup deletes only explicitly selected duplicate row file and FTS`() =
        runTest(dispatcher) {
            val group = awaitDuplicateGroup()
            val keeper = group.keep
            val selected = group.removable.first()
            val leftUnselected = group.removable.last()

            viewModel.onCategoryOpened(CleanupGroup.DUPLICATES)
            viewModel.onSelectAll()
            viewModel.onToggleSelected(leftUnselected.id)
            assertThat(viewModel.state.value.selectedIds).containsExactly(selected.id)
            assertThat(viewModel.state.value.selectedIds).doesNotContain(keeper.id)

            var confirmationRequested = false
            viewModel.onDeleteSelected { confirmationRequested = true }
            var attempts = 0
            while (dao.entityById(selected.id) != null && attempts++ < 100) {
                advanceUntilIdle()
                Thread.sleep(10)
            }

            assertThat(confirmationRequested).isFalse()
            assertThat(dao.entityById(selected.id)).isNull()
            assertThat(dao.textFor(selected.id)).isNull()
            assertThat(fileFor(selected.id).exists()).isFalse()
            assertThat(deletedPickerMediaIds)
                .containsExactly(checkNotNull(insertedRows[selected.id]).mediaStoreId)

            listOf(keeper.id, leftUnselected.id).forEach { retainedId ->
                assertThat(dao.entityById(retainedId)).isNotNull()
                assertThat(dao.textFor(retainedId)).isEqualTo("OCR text $retainedId")
                assertThat(fileFor(retainedId).exists()).isTrue()
            }
        }

    private suspend fun kotlinx.coroutines.test.TestScope.awaitDuplicateGroup():
        com.shelfie.core.media.DuplicateGroup {
        var attempts = 0
        while (viewModel.state.value.report.duplicateGroups.isEmpty() && attempts++ < 100) {
            advanceUntilIdle()
            Thread.sleep(10)
        }
        return viewModel.state.value.report.duplicateGroups.single()
    }

    private suspend fun insert(label: Long, blurScore: Float): ScreenshotEntity {
        val mediaStoreId = -label
        val file = File(pickerDirectory, "$mediaStoreId.jpg").apply {
            writeText("private bytes $label")
        }
        val row = ScreenshotEntity(
            mediaStoreId = mediaStoreId,
            uri = file.absolutePath,
            displayName = "Screenshot_$label.png",
            relativePath = "",
            dateAdded = label * 100,
            sizeBytes = file.length(),
            width = 1080,
            height = 2400,
            indexState = IndexState.INDEXED,
            perceptualHash = "0123456789abcdef",
            blurScore = blurScore,
            source = ScreenshotSource.PICKER,
            localThumbnailPath = file.absolutePath,
        )
        val id = dao.insertDiscovered(row)
        dao.putText(ScreenshotTextEntity(id, "OCR text $id"))
        return row.copy(id = id)
    }

    private fun fileFor(rowId: Long): File =
        File(checkNotNull(insertedRows[rowId]?.localThumbnailPath))

    private object NoOpReminderWorkOperations : ReminderWorkOperations {
        override suspend fun enqueue(spec: ReminderScheduleSpec) = Unit
        override suspend fun cancelGeneration(screenshotId: Long, targetEpochSeconds: Long) = Unit
        override suspend fun cancelNotification(screenshotId: Long) = Unit
        override suspend fun cancelAll(screenshotId: Long) = Unit
    }

    private object UnusedRequestFactory : MediaStoreRequestFactory {
        override fun createPermanentDeleteRequest(uris: List<Uri>): IntentSender =
            error("Picker-only cleanup must not request system confirmation")

        override fun createTrashRequest(uris: List<Uri>, trash: Boolean): IntentSender =
            error("Trash requests are not part of Cleanup")
    }
}
