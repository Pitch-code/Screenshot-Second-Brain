package com.shelfie.core.media.work

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.shelfie.core.media.IndexOutcome
import com.shelfie.core.media.IndexScheduler
import com.shelfie.core.media.IndexTierPolicy
import com.shelfie.core.media.IndexingQuota
import com.shelfie.core.media.ReconcileReport
import com.shelfie.core.media.ScreenshotIndexer
import com.shelfie.core.media.ScreenshotRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

/**
 * Tier 2 — indexes the recent past shortly after launch.
 *
 * Ordinary background work, not expedited: see [IndexScheduler.scheduleRecent] for why
 * — on API 30 and below expedited work is backed by a foreground service, which drags
 * in a Play declaration for no user benefit, because Tier 1 already covers immediacy.
 * Prompt is enough here; instant is not required.
 *
 * Cancellable and bounded to [IndexTierPolicy.RECENT_BATCH] items per run.
 */
@HiltWorker
class RecentIndexWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val repository: ScreenshotRepository,
    private val indexer: ScreenshotIndexer,
    private val quota: IndexingQuota,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        // Recover rows a previous run left IN_PROGRESS when the process was killed
        // mid-item. The work queue ignores IN_PROGRESS, so without this they are
        // orphaned until the next manual app open and hold the progress banner open.
        runCatching { repository.requeueStaleWork() }
        repository.discoverAll()
        return when (
            indexBatch(
                repository = repository,
                indexer = indexer,
                quota = quota,
                batchSize = IndexTierPolicy.RECENT_BATCH,
                reportProgress = { done, total -> setProgress(indexProgressData(done, total)) },
            )
        ) {
            BatchOutcome.Completed, BatchOutcome.AccessLost -> Result.success()
            BatchOutcome.Retry -> Result.retry()
        }
    }
}

/**
 * Tier 3 — the backlog.
 *
 * Runs only when the battery is not low (see [IndexScheduler.scheduleBacklog] for
 * why idle+charging was dropped). It stays unobtrusive by being chunked and
 * battery-aware rather than by waiting for a device state that aggressive OEM phones
 * may never grant in the background.
 *
 * Chunked and checkpointed: it indexes in [IndexTierPolicy.BACKLOG_CHUNK] chunks,
 * persisting each to the database, and keeps draining chunks within one run until
 * either the backlog is empty or [IndexTierPolicy.BACKLOG_RUN_BUDGET_MILLIS] is
 * spent — then hands back to WorkManager. Progress lives in the database, never in
 * memory, so process death costs at most one chunk.
 *
 * Draining several chunks per run, rather than one chunk then an immediate retry,
 * matters: `Result.retry()` carries WorkManager's exponential backoff, so a worker
 * that returned after every 50 items slowed to minutes-then-hours between chunks and
 * a large backlog could take days. Looping within a bounded time budget keeps the
 * common case to a single run while still yielding the device periodically.
 */
@HiltWorker
class BacklogIndexWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val repository: ScreenshotRepository,
    private val indexer: ScreenshotIndexer,
    private val quota: IndexingQuota,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        // Recover rows orphaned IN_PROGRESS by a killed run before draining, or they
        // stay stuck forever (the queue only looks at PENDING/FAILED).
        runCatching { repository.requeueStaleWork() }
        repository.discoverAll()

        val deadline = System.currentTimeMillis() + IndexTierPolicy.BACKLOG_RUN_BUDGET_MILLIS
        while (true) {
            val outcome = indexBatch(
                repository = repository,
                indexer = indexer,
                quota = quota,
                batchSize = IndexTierPolicy.BACKLOG_CHUNK,
                reportProgress = { done, total -> setProgress(indexProgressData(done, total)) },
            )
            if (outcome == BatchOutcome.Retry) return Result.retry()

            // Access revoked mid-run: stop rather than spin on a backlog we can no
            // longer read. The remaining rows wait for access to return.
            if (outcome == BatchOutcome.AccessLost) return Result.success()

            // Drained: nothing left to do.
            if (repository.nextPending(1).isEmpty()) return Result.success()

            // Work remains. Keep going in this run until the budget is spent, then
            // yield to WorkManager so we never hold the device for long stretches.
            if (System.currentTimeMillis() >= deadline) return Result.retry()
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
        return runCatching { repository.reconcile() }
            .fold(
                onSuccess = { report ->
                    // Reconcile only *discovers*; it never indexes. Without this
                    // hand-off, a screenshot taken while the app was in the
                    // background was inserted as PENDING and then sat there until
                    // the user happened to reopen the shelf, because nothing else
                    // re-enqueued the indexing tiers.
                    if (report is ReconcileReport.Completed && report.discovered > 0) {
                        scheduler.scheduleAll()
                    }
                    Result.success()
                },
                onFailure = { Result.retry() },
            )
    }
}

/**
 * Result of a batch, kept separate from androidx.work's restricted Result API.
 *
 * [AccessLost] is distinct from [Completed] so a caller draining many chunks in a
 * loop can stop immediately rather than spinning on a backlog it can no longer read.
 */
private enum class BatchOutcome { Completed, Retry, AccessLost }

/**
 * Shared batch loop.
 *
 * Returns a plain enum rather than a `ListenableWorker.Result`: those factory
 * methods are library-group restricted and must only be constructed inside a
 * Worker. Each worker maps the outcome itself.
 *
 * Stops immediately on [IndexOutcome.AccessLost] — once permission is gone there
 * is no point burning a retry attempt on every remaining row.
 */
private suspend fun indexBatch(
    repository: ScreenshotRepository,
    indexer: ScreenshotIndexer,
    quota: IndexingQuota,
    batchSize: Int,
    reportProgress: suspend (done: Int, total: Int) -> Unit,
): BatchOutcome {
    val pending = repository.nextPending(batchSize)
    if (pending.isEmpty()) return BatchOutcome.Completed

    // Read user rules once for the whole batch.
    val rules = runCatching { repository.currentRules() }.getOrDefault(emptyList())

    var processed = 0
    for (entity in pending) {
        // Same gate as the foreground path: recognising a screenshot that is already
        // outside the free window only to hold it back is wasted battery, and on a
        // large library it is hours of it.
        if (runCatching { quota.shouldSkipUnrecognised(entity.dateAdded) }.getOrDefault(false)) {
            runCatching { quota.holdWithoutIndexing(entity.id) }
            processed++
            continue
        }

        val outcome = runCatching { indexer.index(entity, rules) }
            .getOrElse { return BatchOutcome.Retry }

        if (outcome == IndexOutcome.AccessLost) {
            // Not a failure: the user revoked access, which is their right.
            return BatchOutcome.AccessLost
        }

        processed++
        reportProgress(processed, pending.size)
    }

    // Keep the free tier to its newest-N window.
    runCatching { quota.enforce() }

    return BatchOutcome.Completed
}

internal fun indexProgressData(done: Int, total: Int) = androidx.work.workDataOf(
    KEY_PROGRESS_DONE to done,
    KEY_PROGRESS_TOTAL to total,
)

const val KEY_PROGRESS_DONE = "progress_done"
const val KEY_PROGRESS_TOTAL = "progress_total"
