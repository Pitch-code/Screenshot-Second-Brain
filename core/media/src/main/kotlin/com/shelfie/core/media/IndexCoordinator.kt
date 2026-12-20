package com.shelfie.core.media

import com.shelfie.core.media.backup.OrganizationRestoreRecovery
import com.shelfie.core.database.entity.ScreenshotEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Owns queue draining for every foreground and background entry point.
 *
 * The process-wide [mutex] ensures that the foreground fast path, WorkManager,
 * MediaStore callbacks, and picker imports never run overlapping OCR batches.
 * [ScreenshotIndexer]'s database claim remains the final correctness boundary,
 * including for a stale entity passed directly by a caller.
 */
@Singleton
class IndexCoordinator @Inject constructor(
    private val repository: ScreenshotRepository,
    private val indexer: ScreenshotIndexer,
    private val quota: IndexingQuota,
    private val organizationRestoreRecovery: OrganizationRestoreRecovery,
) {
    private val mutex = Mutex()

    /** Selects and processes up to [limit] eligible queue rows. */
    suspend fun drain(limit: Int): IndexBatchResult {
        require(limit > 0) { "limit must be positive" }

        return mutex.withLock {
            val candidates = try {
                // Complete the durable DataStore-to-Room hand-off before selection,
                // so rows requeued by recovery are eligible in this same pass.
                organizationRestoreRecovery.recoverPendingRestoreOrThrow()
                repository.recoverPendingRuleMutation()
                repository.nextPending(limit)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                recordGlobalFailure("Queue preparation failed", error)
                return@withLock IndexBatchResult(
                    candidatesExisted = false,
                    workMayRemain = true,
                    unexpectedFailure = true,
                )
            }

            processLocked(candidates)
        }
    }

    /**
     * Runs candidate preparation and processing under the same exclusive lock.
     *
     * Picker imports use this because replacing a durable local image and resetting
     * its database row must not race an older owner still reading the previous
     * bytes. Preparation finishes first, then the resulting candidates are claimed
     * and processed before another queue consumer can enter.
     */
    suspend fun prepareAndIndexCandidates(
        prepare: suspend () -> List<ScreenshotEntity>,
    ): IndexBatchResult = mutex.withLock {
        organizationRestoreRecovery.recoverPendingRestoreOrThrow()
        repository.recoverPendingRuleMutation()
        processLocked(prepare())
    }

    /** The caller must hold [mutex]. */
    private suspend fun processLocked(
        candidates: List<ScreenshotEntity>,
    ): IndexBatchResult {
        if (candidates.isEmpty()) {
            return finishLocked(
                candidatesExisted = false,
                accessLost = false,
                unexpectedFailure = false,
            )
        }

        var unexpectedFailure = false
        var accessLost = false

        val ruleSnapshot = try {
            // Rules and generation are captured under the mutation lock after this
            // coordinator's preparation recovery has completed.
            repository.currentRuleSnapshot()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            recordGlobalFailure("Loading indexing rules failed", error)
            unexpectedFailure = true
            RuleSnapshot(emptyList(), generation = 0L)
        }

        if (!unexpectedFailure) {
            for (entity in candidates) {
                try {
                    // A failed quota check must stop the batch rather than default
                    // to OCR, which could read beyond the free window.
                    if (quota.shouldSkipUnrecognised(entity.dateAdded)) {
                        quota.holdWithoutIndexing(entity.id)
                    } else {
                        // Once a row is claimed, finish that one item even if the
                        // caller is cancelled. This prevents an ordinary lifecycle
                        // cancellation from leaving an active process claim behind.
                        val outcome = withContext(NonCancellable) {
                            indexer.index(
                                entity = entity,
                                rules = ruleSnapshot.rules,
                                ruleGeneration = ruleSnapshot.generation,
                            )
                        }
                        if (outcome == IndexOutcome.AccessLost) {
                            accessLost = true
                            break
                        }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    recordItemFailure(entity.id, error)
                    unexpectedFailure = true
                    break
                }
            }
        }

        return finishLocked(
            candidatesExisted = true,
            accessLost = accessLost,
            unexpectedFailure = unexpectedFailure,
        )
    }

    /** Applies post-batch quota state and determines whether another pass is useful. */
    private suspend fun finishLocked(
        candidatesExisted: Boolean,
        accessLost: Boolean,
        unexpectedFailure: Boolean,
    ): IndexBatchResult {
        var failed = unexpectedFailure

        // Enforce even after an empty selection. Enforcement can release a held
        // row when the rolling free window has gained room, creating new work.
        try {
            quota.enforce()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            recordGlobalFailure("Quota enforcement failed", error)
            failed = true
        }

        var workMayRemain = accessLost || failed
        if (!workMayRemain) {
            workMayRemain = try {
                repository.nextPending(1).isNotEmpty()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                recordGlobalFailure("Queue completion check failed", error)
                failed = true
                true
            }
        }

        return IndexBatchResult(
            candidatesExisted = candidatesExisted,
            workMayRemain = workMayRemain,
            accessLost = accessLost,
            unexpectedFailure = failed,
        )
    }

    private suspend fun recordItemFailure(id: Long, error: Throwable) {
        runCatching {
            repository.recordError(
                id,
                "Indexing failed with ${error.javaClass.simpleName}: ${error.message}",
            )
        }
    }

    private suspend fun recordGlobalFailure(prefix: String, error: Throwable) {
        runCatching {
            repository.recordGlobalError(
                "$prefix: ${error.javaClass.simpleName}: ${error.message}",
            )
        }
    }
}

/** Summary of one coordinator pass. */
data class IndexBatchResult(
    val candidatesExisted: Boolean,
    val workMayRemain: Boolean,
    val accessLost: Boolean = false,
    val unexpectedFailure: Boolean = false,
)
