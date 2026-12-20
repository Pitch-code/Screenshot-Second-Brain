package com.shelfie.core.media.work

import android.content.Context
import android.os.SystemClock
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.shelfie.core.media.ClassificationRefresher
import com.shelfie.core.media.IndexBatchResult
import com.shelfie.core.media.IndexCoordinator
import com.shelfie.core.media.IndexScheduler
import com.shelfie.core.media.IndexTierPolicy
import com.shelfie.core.media.ReconcileReport
import com.shelfie.core.media.ScreenshotRepository
import com.shelfie.core.media.backup.OrganizationBackupManager
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException

/**
 * The single scheduled indexing worker.
 *
 * It discovers the library once, then drains coordinator-owned chunks until the
 * queue is empty, access is lost, or the four-minute budget expires. Pagination
 * never returns `Result.retry()` just to paginate. When work remains at the
 * deadline, a request is appended to the same unique chain and this page succeeds.
 * WorkManager backoff is therefore reserved for actual failures.
 */
@HiltWorker
class IndexWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val repository: ScreenshotRepository,
    private val coordinator: IndexCoordinator,
    private val classificationRefresher: ClassificationRefresher,
    private val scheduler: IndexScheduler,
    private val organizationBackupManager: OrganizationBackupManager,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val deadline = SystemClock.elapsedRealtime() + IndexTierPolicy.INDEX_RUN_BUDGET_MILLIS

        try {
            // Heal a DataStore edit interrupted before/after its Room repair before
            // either stored-text refresh or OCR can commit new ownership.
            organizationBackupManager.recoverPendingRestoreOrThrow()
            repository.recoverPendingRuleMutation()
            repository.discoverAll()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            return Result.retry()
        }

        var indexingAccessLost = false
        while (true) {
            val refresh = try {
                classificationRefresher.refreshBatch(
                    IndexTierPolicy.CLASSIFICATION_REFRESH_CHUNK,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                runCatching {
                    repository.recordGlobalError(
                        "Classification refresh failed: ${error.message}",
                    )
                }
                return Result.retry()
            }

            val indexingBatch = if (indexingAccessLost) {
                // Stored-text refresh does not need media access. Keep draining it
                // after an OCR row reports access loss, without retrying that same
                // inaccessible image on every loop.
                IndexBatchResult(
                    candidatesExisted = false,
                    workMayRemain = false,
                    accessLost = true,
                )
            } else {
                coordinator.drain(limit = IndexTierPolicy.INDEX_CHUNK).also { batch ->
                    if (batch.accessLost) indexingAccessLost = true
                }
            }

            val combined = indexingBatch.copy(
                candidatesExisted = indexingBatch.candidatesExisted ||
                    refresh.refreshedRows > 0 || refresh.normalizedVisualRows > 0,
                workMayRemain = refresh.workMayRemain ||
                    (!indexingAccessLost && indexingBatch.workMayRemain),
                // Access loss ends the worker only after stored-text refresh has
                // caught up; it is unrelated to Room/DataStore classification.
                accessLost = indexingAccessLost && !refresh.workMayRemain,
            )

            when (
                nextIndexRunAction(
                    result = combined,
                    deadlineReached = SystemClock.elapsedRealtime() >= deadline,
                )
            ) {
                IndexRunAction.Continue -> Unit
                IndexRunAction.Complete -> return Result.success()
                IndexRunAction.Retry -> return Result.retry()
                IndexRunAction.EnqueueContinuation -> {
                    return try {
                        scheduler.scheduleContinuation()
                        Result.success()
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Throwable) {
                        // Enqueueing failed, rather than ordinary pagination. A
                        // retry is appropriate because no continuation now exists.
                        Result.retry()
                    }
                }
            }
        }
    }
}

/**
 * Compatibility wrapper for requests persisted under the old recent-work class.
 * It performs one coordinator pass, hands remaining work to [IndexWorker], and
 * always finishes instead of preserving a second retry loop.
 */
@HiltWorker
class RecentIndexWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val repository: ScreenshotRepository,
    private val coordinator: IndexCoordinator,
    private val scheduler: IndexScheduler,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val scheduleNewWorker = runLegacyPass(repository, coordinator)
        if (!scheduleNewWorker) return Result.success()
        return try {
            scheduler.scheduleIndex()
            Result.success()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            Result.retry()
        }
    }
}

/**
 * Compatibility wrapper for requests persisted under the old backlog-work class.
 * It shares the coordinator lock, performs no independent loop, and never grows a
 * legacy retry backoff chain.
 */
@HiltWorker
class BacklogIndexWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val repository: ScreenshotRepository,
    private val coordinator: IndexCoordinator,
    private val scheduler: IndexScheduler,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val scheduleNewWorker = runLegacyPass(repository, coordinator)
        if (!scheduleNewWorker) return Result.success()
        return try {
            scheduler.scheduleIndex()
            Result.success()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            Result.retry()
        }
    }
}

/** Periodic safety net: reconciles MediaStore against the index. */
@HiltWorker
class ReconcileWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val repository: ScreenshotRepository,
    private val scheduler: IndexScheduler,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        return try {
            val report = repository.reconcile()
            // Reconcile discovers rows but does not OCR them. Hand genuine new rows
            // to the single unique indexing chain and await the durable enqueue.
            if (report is ReconcileReport.Completed && report.discovered > 0) {
                scheduler.scheduleAll()
            }
            Result.success()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            Result.retry()
        }
    }
}

/** One bounded pass for an old persisted worker request. */
private suspend fun runLegacyPass(
    repository: ScreenshotRepository,
    coordinator: IndexCoordinator,
): Boolean {
    try {
        repository.discoverAll()
    } catch (error: CancellationException) {
        throw error
    } catch (_: Throwable) {
        return true
    }

    val result = coordinator.drain(IndexTierPolicy.INDEX_CHUNK)
    return result.unexpectedFailure || (!result.accessLost && result.workMayRemain)
}

/** Decision kept pure so deadline and failure semantics can be unit-tested. */
internal fun nextIndexRunAction(
    result: IndexBatchResult,
    deadlineReached: Boolean,
): IndexRunAction = when {
    result.unexpectedFailure -> IndexRunAction.Retry
    result.accessLost -> IndexRunAction.Complete
    !result.workMayRemain -> IndexRunAction.Complete
    deadlineReached -> IndexRunAction.EnqueueContinuation
    else -> IndexRunAction.Continue
}

internal enum class IndexRunAction {
    Continue,
    Complete,
    EnqueueContinuation,
    Retry,
}
