package com.shelfie.feature.cleanup

import android.content.Context
import android.content.IntentSender
import android.net.Uri
import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.database.ShelfieDatabase
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.media.CleanupAnalyzer
import com.shelfie.core.media.ContentDigestService
import com.shelfie.core.media.MediaMutationCoordinator
import com.shelfie.core.media.MediaStoreRequestFactory
import com.shelfie.core.media.PickerFileDeletionBoundary
import com.shelfie.core.media.PickerFileDeletionResult
import com.shelfie.core.media.ScreenshotDeleter
import com.shelfie.core.model.IndexState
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
    private lateinit var viewModel: CleanupViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        val context: Context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, ShelfieDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val dao = database.screenshotDao()
        runBlocking {
            insert(mediaStoreId = 1, blurScore = 300f)
            insert(mediaStoreId = 2, blurScore = 200f)
            insert(mediaStoreId = 3, blurScore = 100f)
        }

        val deleter = ScreenshotDeleter(
            dao = dao,
            requestFactory = UnusedRequestFactory,
            pickerFiles = PickerFileDeletionBoundary { PickerFileDeletionResult.DELETED },
            mediaMutationCoordinator = MediaMutationCoordinator(),
        )
        viewModel = CleanupViewModel(
            analyzer = CleanupAnalyzer(
                dao = dao,
                contentDigestService = ContentDigestService { location -> "digest-$location" },
            ),
            deleter = deleter,
        )
    }

    @After
    fun tearDown() {
        database.close()
        Dispatchers.resetMain()
    }

    @Test
    fun `near groups start empty and keeper changes preserve selection invariants`() =
        runTest(dispatcher) {
            var attempts = 0
            while (viewModel.state.value.report.duplicateGroups.isEmpty() && attempts++ < 100) {
                advanceUntilIdle()
                Thread.sleep(10)
            }
            val original = viewModel.state.value.report.duplicateGroups.single()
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
            attempts = 0
            while (viewModel.state.value.isLoading && attempts++ < 100) {
                advanceUntilIdle()
                Thread.sleep(10)
            }
            val refreshed = viewModel.state.value.report.duplicateGroups.single()
            assertThat(viewModel.state.value.selectedIds).doesNotContain(refreshed.keep.id)
            assertThat(viewModel.state.value.selectedIds).containsExactly(stillRemovable.id)
        }

    private suspend fun insert(mediaStoreId: Long, blurScore: Float) {
        database.screenshotDao().insertDiscovered(
            ScreenshotEntity(
                mediaStoreId = mediaStoreId,
                uri = "content://media/$mediaStoreId",
                displayName = "Screenshot_$mediaStoreId.png",
                relativePath = "Pictures/Screenshots/",
                dateAdded = mediaStoreId * 100,
                sizeBytes = 1_000,
                width = 1080,
                height = 2400,
                indexState = IndexState.INDEXED,
                perceptualHash = "0123456789abcdef",
                blurScore = blurScore,
            ),
        )
    }

    private object UnusedRequestFactory : MediaStoreRequestFactory {
        override fun createPermanentDeleteRequest(uris: List<Uri>): IntentSender =
            error("Deletion is not part of this test")

        override fun createTrashRequest(uris: List<Uri>, trash: Boolean): IntentSender =
            error("Deletion is not part of this test")
    }
}
