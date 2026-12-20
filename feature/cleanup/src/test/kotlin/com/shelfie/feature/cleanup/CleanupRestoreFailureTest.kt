package com.shelfie.feature.cleanup

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.net.Uri
import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.database.ShelfieDatabase
import com.shelfie.core.database.dao.CONFIRMATION_STAGED_AT
import com.shelfie.core.database.entity.ScreenshotEntity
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
import com.shelfie.core.model.ScreenshotSource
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

/** Cleanup must retain and retry confirmation restoration instead of expiring it. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CleanupRestoreFailureTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var context: Context
    private lateinit var database: ShelfieDatabase
    private lateinit var viewModel: CleanupViewModel
    private var screenshotId: Long = 0

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, ShelfieDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val dao = database.screenshotDao()
        runBlocking {
            screenshotId = dao.insertDiscovered(
                ScreenshotEntity(
                    mediaStoreId = 700L,
                    uri = "content://media/external/images/media/700",
                    displayName = "Screenshot_700.jpg",
                    relativePath = "Pictures/Screenshots/",
                    dateAdded = 1,
                    sizeBytes = 100,
                    width = 10,
                    height = 10,
                    source = ScreenshotSource.MEDIA_STORE,
                ),
            )
        }

        val reminderStateCoordinator = ReminderStateCoordinator()
        val reminderScheduler = ReminderScheduler(
            dao,
            NoOpReminderWorkOperations,
            reminderStateCoordinator,
        )
        val deleter = ScreenshotDeleter(
            dao = dao,
            requestFactory = TestRequestFactory(context),
            pickerFiles = PickerFileDeletionBoundary { _, _ -> PickerFileDeletionResult.DELETED },
            mediaMutationCoordinator = MediaMutationCoordinator(),
            reminderScheduler = reminderScheduler,
            reminderStateCoordinator = reminderStateCoordinator,
        )
        viewModel = CleanupViewModel(
            CleanupAnalyzer(
                dao,
                ContentDigestService { _, _ -> ContentDigestResult.Unavailable() },
            ),
            deleter,
        )
    }

    @After
    fun tearDown() {
        database.close()
        Dispatchers.resetMain()
    }

    @Test
    fun `cancel restore failure keeps retry state until atomic restore succeeds`() =
        runTest(dispatcher) {
            var attempts = 0
            while (
                viewModel.state.value.report.olderScreenshots.none { it.id == screenshotId } &&
                attempts++ < 100
            ) {
                advanceUntilIdle()
                Thread.sleep(10)
            }
            viewModel.onCategoryOpened(CleanupGroup.OLDER)
            viewModel.onToggleSelected(screenshotId)
            assertThat(viewModel.state.value.selectedIds).containsExactly(screenshotId)

            var confirmationLaunched = false
            viewModel.onDeleteSelected { confirmationLaunched = true }
            attempts = 0
            while (!confirmationLaunched && attempts++ < 100) {
                advanceUntilIdle()
                Thread.sleep(10)
            }
            assertThat(confirmationLaunched).isTrue()
            assertThat(database.screenshotDao().entityById(screenshotId)?.deletedAt)
                .isEqualTo(CONFIRMATION_STAGED_AT)

            database.openHelper.writableDatabase.execSQL(
                """
                CREATE TRIGGER fail_cleanup_restore
                BEFORE UPDATE OF is_deleted ON screenshots
                WHEN OLD.id = $screenshotId AND NEW.is_deleted = 0
                BEGIN
                    SELECT RAISE(ABORT, 'forced cleanup restore failure');
                END
                """.trimIndent(),
            )
            viewModel.onDeletionCancelled()
            attempts = 0
            while (!viewModel.state.value.restoreRetryAvailable && attempts++ < 100) {
                advanceUntilIdle()
                Thread.sleep(10)
            }

            assertThat(viewModel.state.value.restoreRetryAvailable).isTrue()
            assertThat(database.screenshotDao().entityById(screenshotId)?.deletedAt)
                .isEqualTo(CONFIRMATION_STAGED_AT)

            database.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_cleanup_restore")
            viewModel.retryPendingRestore()
            attempts = 0
            while (viewModel.state.value.restoreRetryAvailable && attempts++ < 100) {
                advanceUntilIdle()
                Thread.sleep(10)
            }

            assertThat(viewModel.state.value.restoreRetryAvailable).isFalse()
            assertThat(database.screenshotDao().entityById(screenshotId)?.isDeleted).isFalse()
        }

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
            Intent("com.shelfie.test.CONFIRM_CLEANUP_DELETE"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        ).intentSender

        override fun createPermanentDeleteRequest(uris: List<Uri>): IntentSender = sender

        override fun createTrashRequest(uris: List<Uri>, trash: Boolean): IntentSender = sender
    }
}
