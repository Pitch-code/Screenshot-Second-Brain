package com.shelfie.feature.search

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.paging.AsyncPagingDataDiffer
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListUpdateCallback
import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.database.IndexRecoveryBarrier
import com.shelfie.core.database.ShelfieDatabase
import com.shelfie.core.database.entity.FolderEntity
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.database.entity.ScreenshotTextEntity
import com.shelfie.core.datastore.ShelfiePreferences
import com.shelfie.core.datastore.UserRuleStore
import com.shelfie.core.designsystem.component.UiMessage
import com.shelfie.core.media.MediaAccessChecker
import com.shelfie.core.media.MediaMutationCoordinator
import com.shelfie.core.media.MediaStoreRequestFactory
import com.shelfie.core.media.MediaStoreScreenshotSource
import com.shelfie.core.media.PickerFileDeletionBoundary
import com.shelfie.core.media.PickerFileDeletionResult
import com.shelfie.core.media.PickerOriginalStore
import com.shelfie.core.media.PrivateShareUriFactory
import com.shelfie.core.media.PermanentDeletionOutcome
import com.shelfie.core.media.ReminderScheduleSpec
import com.shelfie.core.media.ReminderScheduler
import com.shelfie.core.media.ReminderStateCoordinator
import com.shelfie.core.media.ReminderWorkOperations
import com.shelfie.core.media.RuleMutationCoordinator
import com.shelfie.core.media.ScreenshotDeleter
import com.shelfie.core.media.ScreenshotImageSharer
import com.shelfie.core.media.ScreenshotRepository
import com.shelfie.core.model.SearchDateRange
import com.shelfie.core.model.Screenshot
import com.shelfie.core.model.ScreenshotSource
import com.shelfie.core.model.ShelfFilter
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** ViewModel regression for the destructive-folder partial-failure contract. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FolderDeletionFailureTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()
    private lateinit var context: Context
    private lateinit var database: ShelfieDatabase
    private lateinit var dataStoreScope: CoroutineScope
    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var viewModel: SearchViewModel
    private var pickerDeletionResult = PickerFileDeletionResult.RETAINED
    private var folderId: Long = 0
    private var screenshotId: Long = 0

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, ShelfieDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val dao = database.screenshotDao()
        dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        dataStore = PreferenceDataStoreFactory.create(
            scope = dataStoreScope,
            produceFile = { File(temporaryFolder.root, "folder-failure.preferences_pb") },
        )
        val access = MediaAccessChecker(context)
        val reminderStateCoordinator = ReminderStateCoordinator()
        val reminderScheduler = ReminderScheduler(
            dao,
            NoOpReminderWorkOperations,
            reminderStateCoordinator,
        )
        val deleter = ScreenshotDeleter(
            dao = dao,
            requestFactory = TestRequestFactory(context),
            pickerFiles = PickerFileDeletionBoundary { _, _ -> pickerDeletionResult },
            mediaMutationCoordinator = MediaMutationCoordinator(),
            reminderScheduler = reminderScheduler,
            reminderStateCoordinator = reminderStateCoordinator,
        )
        val repository = ScreenshotRepository(
            dao = dao,
            mediaStore = MediaStoreScreenshotSource(
                context = context,
                contentResolver = context.contentResolver,
                accessChecker = access,
            ),
            preferences = ShelfiePreferences(dataStore),
            ruleStore = UserRuleStore(dataStore),
            accessChecker = access,
            recoveryBarrier = IndexRecoveryBarrier(dao),
            ruleMutationCoordinator = RuleMutationCoordinator(),
            deleter = deleter,
        )
        viewModel = SearchViewModel(
            repository,
            deleter,
            ScreenshotImageSharer(
                context = context,
                dao = dao,
                originalStore = PickerOriginalStore(context, context.contentResolver),
                privateUriFactory = PrivateShareUriFactory { file ->
                    Uri.parse("content://test.share/${file.name}")
                },
            ),
        )

        runBlocking {
            folderId = dao.insertFolder(
                FolderEntity(name = "Keep on failure", nameKey = "keep on failure"),
            )
            screenshotId = dao.insertDiscovered(
                ScreenshotEntity(
                    mediaStoreId = -400L,
                    uri = File(temporaryFolder.root, "retained.jpg").absolutePath,
                    displayName = "retained.jpg",
                    relativePath = "",
                    dateAdded = 1,
                    sizeBytes = 100,
                    width = 10,
                    height = 10,
                    source = ScreenshotSource.PICKER,
                    folderId = folderId,
                ),
            )
        }
    }

    @After
    fun tearDown() {
        dataStoreScope.cancel()
        database.close()
        Dispatchers.resetMain()
    }

    @Test
    fun `typing keeps the selected folder as search scope`() {
        val selectedScope = ShelfFilter.InFolder(folderId)

        viewModel.onFilterSelected(selectedScope)
        viewModel.onQueryChange("invoice")

        assertThat(viewModel.scope.value).isEqualTo(selectedScope)
        assertThat(viewModel.query.value).isEqualTo("invoice")
    }

    @Test
    fun `clear text filters and clear all have distinct state boundaries`() {
        val selectedScope = ShelfFilter.InFolder(folderId)
        viewModel.onFilterSelected(selectedScope)
        viewModel.onQueryChange("invoice")
        viewModel.onDateRangeSelected(SearchDateRange.LAST_30_DAYS)
        viewModel.onHasLinkChanged(true)

        viewModel.onClear()

        assertThat(viewModel.query.value).isEmpty()
        assertThat(viewModel.scope.value).isEqualTo(selectedScope)
        assertThat(viewModel.searchFilters.value.dateRange)
            .isEqualTo(SearchDateRange.LAST_30_DAYS)
        assertThat(viewModel.searchFilters.value.hasLink).isTrue()

        viewModel.onClearFilters()

        assertThat(viewModel.scope.value).isEqualTo(selectedScope)
        assertThat(viewModel.searchFilters.value.isActive).isFalse()

        viewModel.onQueryChange("again")
        viewModel.onHasCodeChanged(true)
        viewModel.onClearAll()

        assertThat(viewModel.query.value).isEmpty()
        assertThat(viewModel.scope.value).isNull()
        assertThat(viewModel.searchFilters.value).isEqualTo(SearchFilterState())
    }

    @Test
    fun `selecting an active date chip returns date range to any`() {
        viewModel.onDateRangeSelected(SearchDateRange.LAST_7_DAYS)
        assertThat(viewModel.searchFilters.value.dateRange)
            .isEqualTo(SearchDateRange.LAST_7_DAYS)

        viewModel.onDateRangeSelected(SearchDateRange.LAST_7_DAYS)
        assertThat(viewModel.searchFilters.value.dateRange).isEqualTo(SearchDateRange.ANY)
    }

    @Test
    fun `ViewModel keeps search and scoped browse pagers mutually exclusive`() =
        runTest(dispatcher) {
            database.screenshotDao().putText(
                ScreenshotTextEntity(
                    screenshotId = screenshotId,
                    text = "Invoice at https://example.com",
                ),
            )
            val searchDiffer = pagingDiffer()
            val browseDiffer = pagingDiffer()
            fun awaitPagerCounts(search: Int, browse: Int) {
                var attempts = 0
                while (
                    (searchDiffer.itemCount != search || browseDiffer.itemCount != browse) &&
                    attempts++ < 100
                ) {
                    testScheduler.runCurrent()
                    advanceUntilIdle()
                    Thread.sleep(10)
                }
                assertThat(searchDiffer.itemCount).isEqualTo(search)
                assertThat(browseDiffer.itemCount).isEqualTo(browse)
            }
            backgroundScope.launch {
                viewModel.results.collectLatest(searchDiffer::submitData)
            }
            backgroundScope.launch {
                viewModel.browseItems.collectLatest(browseDiffer::submitData)
            }

            val selectedScope = ShelfFilter.InFolder(folderId)
            viewModel.onFilterSelected(selectedScope)
            awaitPagerCounts(search = 0, browse = 1)

            assertThat(viewModel.contentMode.value)
                .isEqualTo(FindContentMode.ScopedBrowse(selectedScope))

            viewModel.onQueryChange("example")
            testScheduler.advanceTimeBy(201)
            testScheduler.runCurrent()
            awaitPagerCounts(search = 1, browse = 0)

            assertThat(viewModel.contentMode.value)
                .isInstanceOf(FindContentMode.Search::class.java)

            viewModel.onClear()
            awaitPagerCounts(search = 0, browse = 1)

            assertThat(viewModel.contentMode.value)
                .isEqualTo(FindContentMode.ScopedBrowse(selectedScope))

            viewModel.onHasLinkChanged(true)
            testScheduler.advanceTimeBy(201)
            testScheduler.runCurrent()
            awaitPagerCounts(search = 1, browse = 0)

            assertThat(viewModel.contentMode.value)
                .isInstanceOf(FindContentMode.Search::class.java)

            viewModel.onClearFilters()
            awaitPagerCounts(search = 0, browse = 1)

            assertThat(viewModel.contentMode.value)
                .isEqualTo(FindContentMode.ScopedBrowse(selectedScope))
        }

    @Test
    fun `finalization failure keeps folder selection reopens prompt and reports feedback`() =
        runTest(dispatcher) {
            viewModel.onFolderLongPress(folderId)
            viewModel.onDeleteFoldersRequested()
            var attempts = 0
            while (viewModel.folderDeletePrompt.value == null && attempts++ < 100) {
                advanceUntilIdle()
                Thread.sleep(10)
            }
            assertThat(viewModel.folderDeletePrompt.value).isNotNull()

            viewModel.onDeleteFoldersAndScreenshots {
                throw AssertionError("picker-only deletion must not request system confirmation")
            }
            attempts = 0
            while (viewModel.folderDeletionFeedback.value == null && attempts++ < 100) {
                advanceUntilIdle()
                Thread.sleep(10)
            }

            assertThat(viewModel.folderSelection.value).containsExactly(folderId)
            assertThat(viewModel.folderDeletePrompt.value).isNotNull()
            assertThat(viewModel.folderDeletionFeedback.value).isEqualTo(
                UiMessage.Text(R.string.find_folder_delete_failed),
            )
            assertThat(database.screenshotDao().folderByNameKey("keep on failure")?.id)
                .isEqualTo(folderId)
            assertThat(database.screenshotDao().entityById(screenshotId)?.isDeleted).isFalse()
            assertThat(database.screenshotDao().entityById(screenshotId)?.folderId)
                .isEqualTo(folderId)

            pickerDeletionResult = PickerFileDeletionResult.DELETED
            viewModel.onFolderDeletionFeedbackShown()
            viewModel.onDeleteFoldersAndScreenshots {
                throw AssertionError("retrying a picker row must not request confirmation")
            }
            attempts = 0
            while (viewModel.folderSelection.value.isNotEmpty() && attempts++ < 100) {
                advanceUntilIdle()
                Thread.sleep(10)
            }

            assertThat(viewModel.folderSelection.value).isEmpty()
            assertThat(database.screenshotDao().folderByNameKey("keep on failure")).isNull()
            assertThat(database.screenshotDao().entityById(screenshotId)).isNull()
        }

    @Test
    fun `confirmed media DB failure stays hidden selected and reports index feedback`() =
        runTest(dispatcher) {
            val dao = database.screenshotDao()
            val mediaFolderId = dao.insertFolder(
                FolderEntity(name = "Confirmed failure", nameKey = "confirmed failure"),
            )
            val mediaId = dao.insertDiscovered(
                ScreenshotEntity(
                    mediaStoreId = 500L,
                    uri = "content://media/external/images/media/500",
                    displayName = "Screenshot_500.jpg",
                    relativePath = "Pictures/Screenshots/",
                    dateAdded = 2,
                    sizeBytes = 100,
                    width = 10,
                    height = 10,
                    source = ScreenshotSource.MEDIA_STORE,
                    folderId = mediaFolderId,
                ),
            )
            database.openHelper.writableDatabase.execSQL(
                """
                CREATE TRIGGER fail_confirmed_media_cleanup
                BEFORE DELETE ON screenshots
                WHEN OLD.id = $mediaId
                BEGIN
                    SELECT RAISE(ABORT, 'forced confirmed cleanup failure');
                END
                """.trimIndent(),
            )

            viewModel.onFolderLongPress(mediaFolderId)
            viewModel.onDeleteFoldersRequested()
            advanceUntilIdle()

            var launched = false
            viewModel.onDeleteFoldersAndScreenshots { launched = true }
            var attempts = 0
            while (!launched && attempts++ < 100) {
                advanceUntilIdle()
                Thread.sleep(10)
            }
            assertThat(launched).isTrue()

            // Models RESULT_OK from Android after the media file is already gone.
            viewModel.onPermanentDeleteConfirmed()
            attempts = 0
            while (viewModel.folderDeletionFeedback.value == null && attempts++ < 100) {
                advanceUntilIdle()
                Thread.sleep(10)
            }

            assertThat(viewModel.folderDeletionFeedback.value).isEqualTo(
                UiMessage.Text(R.string.find_folder_index_finalize_failed),
            )
            assertThat(viewModel.folderSelection.value).containsExactly(mediaFolderId)
            assertThat(viewModel.folderDeletePrompt.value).isNotNull()
            assertThat(dao.folderByNameKey("confirmed failure")?.id).isEqualTo(mediaFolderId)
            assertThat(dao.entityById(mediaId)?.isDeleted).isTrue()
            assertThat(dao.entityById(mediaId)?.deletedAt).isEqualTo(
                com.shelfie.core.database.dao.PERMANENT_DELETION_PENDING_AT,
            )
            assertThat(dao.screenshotIdsInFolders(listOf(mediaFolderId)))
                .containsExactly(mediaId)
        }

    @Test
    fun `legacy partial failure says removed from Shelfie because files remain`() {
        val message = viewModel.folderFinalizationFailureMessage(
            outcome = PermanentDeletionOutcome(
                removedCount = 2,
                failedCount = 1,
                indexOnlyRemovedCount = 2,
            ),
            confirmedMediaDeletion = false,
        ) as UiMessage.Plural

        assertThat(message).isEqualTo(
            UiMessage.Plural(
                resId = R.plurals.find_folder_partial_remove_failed,
                quantity = 1,
                args = listOf(2, 1),
            ),
        )
    }

    @Test
    fun `mixed legacy partial failure distinguishes deleted files from retained files`() {
        val message = viewModel.folderFinalizationFailureMessage(
            outcome = PermanentDeletionOutcome(
                removedCount = 3,
                failedCount = 2,
                indexOnlyRemovedCount = 2,
            ),
            confirmedMediaDeletion = false,
        ) as UiMessage.Plural

        assertThat(message).isEqualTo(
            UiMessage.Plural(
                resId = R.plurals.find_folder_partial_mixed_delete_failed,
                quantity = 2,
                args = listOf(1, 2, 2),
            ),
        )
    }

    @Test
    fun `folder read failure keeps selection and reaches snackbar feedback`() =
        runTest(dispatcher) {
            viewModel.onFolderLongPress(folderId)
            database.openHelper.writableDatabase.execSQL("DROP TABLE screenshots")

            viewModel.onDeleteFoldersRequested()
            var attempts = 0
            while (viewModel.folderDeletionFeedback.value == null && attempts++ < 100) {
                advanceUntilIdle()
                Thread.sleep(10)
            }

            assertThat(viewModel.folderSelection.value).containsExactly(folderId)
            assertThat(viewModel.folderDeletionFeedback.value).isEqualTo(
                UiMessage.Text(R.string.find_folder_read_failed),
            )
        }

    private fun pagingDiffer() = AsyncPagingDataDiffer(
        diffCallback = object : DiffUtil.ItemCallback<Screenshot>() {
            override fun areItemsTheSame(oldItem: Screenshot, newItem: Screenshot): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: Screenshot, newItem: Screenshot): Boolean =
                oldItem == newItem
        },
        updateCallback = object : ListUpdateCallback {
            override fun onInserted(position: Int, count: Int) = Unit
            override fun onRemoved(position: Int, count: Int) = Unit
            override fun onMoved(fromPosition: Int, toPosition: Int) = Unit
            override fun onChanged(position: Int, count: Int, payload: Any?) = Unit
        },
        mainDispatcher = dispatcher,
        workerDispatcher = dispatcher,
    )

    private object NoOpReminderWorkOperations : ReminderWorkOperations {
        override suspend fun enqueue(spec: ReminderScheduleSpec) = Unit
        override suspend fun cancelGeneration(screenshotId: Long, targetEpochSeconds: Long) = Unit
        override suspend fun cancelNotification(screenshotId: Long) = Unit
        override suspend fun cancelAll(screenshotId: Long) = Unit
    }

    private class TestRequestFactory(context: Context) : MediaStoreRequestFactory {
        private val sender = PendingIntent.getActivity(
            context,
            0,
            Intent("com.shelfie.test.CONFIRM_FOLDER_DELETE"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        ).intentSender

        override fun createPermanentDeleteRequest(uris: List<Uri>): IntentSender = sender

        override fun createTrashRequest(uris: List<Uri>, trash: Boolean): IntentSender = sender
    }
}
