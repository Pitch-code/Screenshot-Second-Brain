package com.shelfie.core.media.work

import android.content.Context
import android.os.SystemClock
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.shelfie.core.media.IndexBatchResult
import com.shelfie.core.media.IndexCoordinator
import com.shelfie.core.media.IndexScheduler
import com.shelfie.core.media.IndexTierPolicy
import com.shelfie.core.media.ReconcileReport
import com.shelfie.core.media.ScreenshotRepository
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
    private val scheduler: IndexScheduler,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val deadline = SystemClock.elapsedRealtime() + IndexTierPolicy.INDEX_RUN_BUDGET_MILLIS

        try {
            repository.discoverAll()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            return Result.retry()
        }

        while (true) {
            val batch = coordinator.drain(
                limit = IndexTierPolicy.INDEX_CHUNK,
                reportProgress = { done, total ->
                    setProgress(indexProgressData(done, total))
                },
            )

            when (
                nextIndexRunAction(
                    result = batch,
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
        val scheduleNewWorker = runLegacyPass(repository, coordinator) { done, total ->
            setProgress(indexProgressData(done, total))
        }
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
        val scheduleNewWorker = runLegacyPass(repository, coordinator) { done, total ->
            setProgress(indexProgressData(done, total))
        }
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
    reportProgress: suspend (done: Int, total: Int) -> Unit,
): Boolean {
    try {
        repository.discoverAll()
    } catch (error: CancellationException) {
        throw error
    } catch (_: Throwable) {
        return true
    }

    val result = coordinator.drain(IndexTierPolicy.INDEX_CHUNK, reportProgress)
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

internal fun indexProgressData(done: Int, total: Int) = androidx.work.workDataOf(
    KEY_PROGRESS_DONE to done,
    KEY_PROGRESS_TOTAL to total,
)

const val KEY_PROGRESS_DONE = "progress_done"
const val KEY_PROGRESS_TOTAL = "progress_total"
