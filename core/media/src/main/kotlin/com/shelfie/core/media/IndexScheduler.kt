package com.shelfie.core.media

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.await
import com.shelfie.core.media.work.IndexWorker
import com.shelfie.core.media.work.ReconcileWorker
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** Enqueues the single indexing chain and the periodic reconciliation safety net. */
@Singleton
class IndexScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    private val workManager: WorkManager get() = WorkManager.getInstance(context)

    /**
     * Starts indexing if the unique chain has no unfinished request.
     *
     * The worker is ordinary, non-expedited work. Expedited work can require a
     * foreground service on older Android versions, while the visible fast path
     * already handles immediacy.
     */
    suspend fun scheduleIndex() {
        workManager.enqueueUniqueWork(
            WORK_INDEX,
            ExistingWorkPolicy.KEEP,
            indexRequest(),
        ).await()
    }

    /**
     * Appends a fresh page to the currently running unique chain.
     *
     * [ExistingWorkPolicy.KEEP] cannot be used from the running worker because it
     * would discard its own continuation. APPEND_OR_REPLACE keeps the requests
     * serial and also recovers if an older chain ended in failure or cancellation.
     */
    internal suspend fun scheduleContinuation() {
        workManager.enqueueUniqueWork(
            WORK_INDEX,
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            indexRequest(),
        ).await()
    }

    private fun indexRequest() = OneTimeWorkRequestBuilder<IndexWorker>()
        .setConstraints(
            Constraints.Builder()
                .setRequiresBatteryNotLow(true)
                .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
                .build(),
        )
        .build()

    /**
     * Reconciles periodically so screenshots missed while the process was dead are
     * eventually discovered.
     */
    suspend fun schedulePeriodicReconcile() {
        val request = PeriodicWorkRequestBuilder<ReconcileWorker>(
            IndexTierPolicy.RECONCILE_INTERVAL_HOURS,
            TimeUnit.HOURS,
        )
            .setConstraints(
                Constraints.Builder()
                    .setRequiresBatteryNotLow(true)
                    .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
                    .build(),
            )
            .build()

        workManager.enqueueUniquePeriodicWork(
            WORK_RECONCILE,
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        ).await()
    }

    /** Called once media access is granted, and on every cold start. */
    suspend fun scheduleAll() {
        scheduleIndex()
        schedulePeriodicReconcile()
    }

    fun cancelAll() {
        workManager.cancelUniqueWork(WORK_INDEX)
        // Requests persisted by versions that used two indexing tiers retain
        // these names until WorkManager runs or cancels them.
        workManager.cancelUniqueWork(WORK_RECENT_LEGACY)
        workManager.cancelUniqueWork(WORK_BACKLOG_LEGACY)
        workManager.cancelUniqueWork(WORK_RECONCILE)
    }

    private companion object {
        const val WORK_INDEX = "shelfie_index"
        const val WORK_RECENT_LEGACY = "shelfie_index_recent"
        const val WORK_BACKLOG_LEGACY = "shelfie_index_backlog"
        const val WORK_RECONCILE = "shelfie_reconcile"
    }
}
