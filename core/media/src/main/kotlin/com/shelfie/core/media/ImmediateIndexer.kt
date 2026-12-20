package com.shelfie.core.media

import com.shelfie.core.media.backup.OrganizationBackupManager
import com.shelfie.core.datastore.ShelfiePreferences
import com.shelfie.core.model.MediaAccess
import com.shelfie.core.ocr.TEXT_PIPELINE_VERSION
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Foreground fast path that makes the newest screenshots searchable promptly.
 *
 * Discovery stays here because it is tied to screen entry. Queue selection,
 * quota checks, and indexing all run through [IndexCoordinator], so this path
 * cannot overlap OCR with a worker, observer callback, or picker import.
 */
@Singleton
class ImmediateIndexer @Inject constructor(
    private val repository: ScreenshotRepository,
    private val coordinator: IndexCoordinator,
    private val classificationRefresher: ClassificationRefresher,
    private val scheduler: IndexScheduler,
    private val preferences: ShelfiePreferences,
    private val organizationBackupManager: OrganizationBackupManager,
) {

    /** Serialises discovery/migration work from init and lifecycle resume callbacks. */
    private val warmUpMutex = Mutex()

    private val hasRunThisProcess = AtomicBoolean(false)

    /** The running foreground drain, if any. See [ensureDraining]. */
    @Volatile
    private var drainJob: Job? = null

    /**
     * Seeds the newest screenshots on first entry and performs a catch-up scan on
     * later entries in the same process.
     */
    fun warmUp(scope: CoroutineScope): Job = scope.launch {
        var refreshWorkMayRemain = false

        warmUpMutex.withLock {
            try {
                // Rules commit in DataStore before their Room owners are repaired.
                // Finish any process-death hand-off before stored-text refresh or OCR.
                organizationBackupManager.recoverPendingRestoreOrThrow()
                repository.recoverPendingRuleMutation()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                refreshWorkMayRemain = true
                runCatching {
                    repository.recordGlobalError(
                        "Rule mutation recovery failed: ${error.message}",
                    )
                }
                return@withLock
            }

            val refresh = try {
                withContext(Dispatchers.Default) {
                    classificationRefresher.refreshBatch(
                        IndexTierPolicy.CLASSIFICATION_REFRESH_FOREGROUND_BATCH,
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                runCatching {
                    repository.recordGlobalError(
                        "Classification refresh failed: ${error.message}",
                    )
                }
                // Ensure the unified worker gets a chance to retry even when
                // media access is currently denied.
                ClassificationRefreshResult(
                    refreshedRows = 0,
                    normalizedVisualRows = 0,
                    workMayRemain = true,
                )
            }
            refreshWorkMayRemain = refresh.workMayRemain

            if (repository.currentAccess() == MediaAccess.DENIED) return@withLock

            // Before indexing, so rows requeued by a pipeline migration are eligible
            // for this same foreground pass. Classifier refresh above is separate: it
            // reads stored text and never changes TEXT_PIPELINE_VERSION or queue state.
            migrateTextPipelineIfNeeded()

            if (hasRunThisProcess.compareAndSet(false, true)) {
                runImmediatePass()
            } else {
                runCatchUp()
            }
        }

        val accessDenied = repository.currentAccess() == MediaAccess.DENIED
        if (!accessDenied || refreshWorkMayRemain) {
            // One unique worker owns OCR and the remaining classification pages.
            scheduleAllSafely("Scheduling indexing failed")
        }

        if (!accessDenied) {
            // Keep making progress while the app is visible. This uses the same
            // coordinator lock as WorkManager rather than a second OCR queue loop.
            ensureDraining(scope)
        }
    }

    /** Drains foreground chunks until the queue is empty or cannot progress. */
    fun ensureDraining(scope: CoroutineScope) {
        val existing = drainJob
        if (existing != null && existing.isActive) return

        drainJob = scope.launch {
            if (repository.currentAccess() == MediaAccess.DENIED) return@launch

            withContext(Dispatchers.Default) {
                while (currentCoroutineContext().isActive) {
                    val result = coordinator.drain(IndexTierPolicy.CATCH_UP_BATCH)
                    if (result.accessLost ||
                        result.unexpectedFailure ||
                        !result.workMayRemain
                    ) {
                        break
                    }
                }
            }
        }
    }

    /** Explicit user-triggered retry, ignoring the once-per-process guard. */
    fun retry(scope: CoroutineScope): Job = scope.launch {
        if (repository.currentAccess() == MediaAccess.DENIED) return@launch

        warmUpMutex.withLock { runImmediatePass() }
        scheduleAllSafely("Scheduling retry failed")
        ensureDraining(scope)
    }

    /**
     * Forces a full rescan and processes a bounded foreground chunk. Remaining
     * work is handed to the unique background worker.
     */
    suspend fun refreshNow(): RescanResult = warmUpMutex.withLock {
        val result = repository.forceRescan()

        if (result is RescanResult.Completed) {
            coordinator.drain(IndexTierPolicy.CATCH_UP_BATCH)
        }
        scheduleAllSafely("Scheduling refresh failed")
        result
    }

    private suspend fun scheduleAllSafely(failurePrefix: String) {
        try {
            scheduler.scheduleAll()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            runCatching {
                repository.recordGlobalError("$failurePrefix: ${error.message}")
            }
        }
    }

    /**
     * Requeues indexed screenshots once when the extraction pipeline changes.
     * The version is persisted only after the database update succeeds.
     */
    private suspend fun migrateTextPipelineIfNeeded() {
        // Defaults to the current version on read failure, so an unreadable
        // preference store cannot requeue the whole library on every launch.
        val stored = runCatching { preferences.textPipelineVersion.first() }
            .getOrDefault(TEXT_PIPELINE_VERSION)
        if (stored >= TEXT_PIPELINE_VERSION) return

        runCatching {
            repository.requeueAllIndexed()
            preferences.setTextPipelineVersion(TEXT_PIPELINE_VERSION)
        }
    }

    private suspend fun runCatchUp() {
        withContext(NonCancellable + Dispatchers.Default) {
            val found = runCatching { repository.discoverNew() }
                .onFailure { error ->
                    // Cancellation means the caller left; other failures belong in
                    // the on-device diagnostics because the app has no telemetry.
                    if (error !is CancellationException) {
                        runCatching {
                            repository.recordGlobalError("Discovery failed: ${error.message}")
                        }
                    }
                }
                .getOrDefault(0)

            // A watermark scan only looks forward. A full cursor scan repairs any
            // row an earlier hint or watermark pass missed.
            if (found == 0) {
                runCatching { repository.discoverAll() }
            }

            coordinator.drain(IndexTierPolicy.CATCH_UP_BATCH)
        }
    }

    private suspend fun runImmediatePass() {
        // NonCancellable keeps a screen navigation from interrupting one of the
        // initial items. Default keeps image work off the main dispatcher.
        withContext(NonCancellable + Dispatchers.Default) {
            repository.discoverNewest(IndexTierPolicy.IMMEDIATE_BATCH)

            // The coordinator applies the free-tier gate before OCR, including
            // this initial batch.
            coordinator.drain(IndexTierPolicy.IMMEDIATE_BATCH)

            // Seed the rest of the queue for foreground draining and WorkManager.
            runCatching { repository.discoverAll() }
        }
    }
}
