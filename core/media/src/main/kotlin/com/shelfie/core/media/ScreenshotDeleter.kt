package com.shelfie.core.media

import android.content.IntentSender
import android.os.Build
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.core.net.toUri
import com.shelfie.core.database.dao.CONFIRMATION_STAGED_AT
import com.shelfie.core.database.dao.LEGACY_MEDIA_TOMBSTONE_DELETED_AT
import com.shelfie.core.database.dao.PERMANENT_DELETION_PENDING_AT
import com.shelfie.core.database.dao.SQL_ID_CHUNK
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.model.ScreenshotSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Owns deletion policy across Room, MediaStore, and picker-owned local files.
 *
 * Shelf and Find deletion stays reversible: rows are hidden, MediaStore files are
 * moved to the system bin, and the snackbar can restore both. Permanent operations
 * first move rows into a non-restorable pending state. That durable boundary is what
 * prevents a picker row becoming visible after its private file has already gone.
 */
@Singleton
class ScreenshotDeleter @Inject constructor(
    private val dao: ScreenshotDao,
    private val requestFactory: MediaStoreRequestFactory,
    private val pickerFiles: PickerFileDeletionBoundary,
    private val mediaMutationCoordinator: MediaMutationCoordinator,
    private val reminderScheduler: ReminderScheduler,
    private val reminderStateCoordinator: ReminderStateCoordinator,
) {

    /** Hides rows for the shelf/Find undo flow and permanently cancels reminders. */
    suspend fun moveToRecentlyDeleted(ids: List<Long>) = withContext(Dispatchers.IO) {
        mediaMutationCoordinator.withMutationLock {
            val hidden = reminderStateCoordinator.withLock {
                reminderScheduler.cancelVisibleNotificationsBeforeStateChange(ids)
                dao.softDelete(ids, System.currentTimeMillis() / 1000)
            }
            cancelReminderWork(ids)
            hidden
        }
    }

    /** Restores ordinary undo-retention rows, never permanent tombstones or pending rows. */
    suspend fun restore(ids: List<Long>): Int = withContext(Dispatchers.IO) {
        mediaMutationCoordinator.withMutationLock {
            val requested = ids.distinct()
            dao.restore(requested)
            val remainingHidden = rowsByIds(requested).count { it.isDeleted }
            requested.size - remainingHidden
        }
    }

    /**
     * Restores confirmation staging only after the caller observed a definite cancel
     * or request-creation failure. Unknown process-loss state must go through
     * MediaStore-aware reconciliation instead.
     */
    suspend fun restoreCancelledConfirmation(ids: List<Long>): Int =
        withContext(Dispatchers.IO) {
            mediaMutationCoordinator.withMutationLock {
                val requested = ids.distinct()
                dao.restoreConfirmationStaged(requested)
                val remainingHidden = rowsByIds(requested).count { it.isDeleted }
                requested.size - remainingHidden
            }
        }

    /**
     * Removes MediaStore rows whose files disappeared outside Shelfie, while also
     * retracting any delayed work or already-visible reminder owned by those rows.
     */
    suspend fun removeMissingMediaRows(mediaStoreIds: List<Long>): Int =
        withContext(Dispatchers.IO) {
            mediaMutationCoordinator.withMutationLock {
                val requestedMediaIds = mediaStoreIds.distinct()
                val rowIds = requestedMediaIds
                    .chunked(SQL_ID_CHUNK)
                    .flatMap { dao.idsForMediaStoreIds(it) }
                val removed = reminderStateCoordinator.withLock {
                    reminderScheduler.cancelVisibleNotificationsBeforeStateChange(rowIds)
                    dao.removeByMediaStoreIds(requestedMediaIds)
                }
                cancelReminderWork(rowIds)
                removed
            }
        }

    /**
     * Starts Cleanup's permanent deletion policy.
     *
     * The complete selection is hidden in one DAO transaction before Android's
     * dialog opens. Picker files are finalized independently. On Android 10 and
     * below, MediaStore rows become durable tombstones whose unique media id blocks
     * rediscovery while the underlying file remains on the device.
     */
    suspend fun beginCleanup(ids: List<Long>): CleanupDeletionStart =
        withContext(Dispatchers.IO) {
            mediaMutationCoordinator.withMutationLock {
                val rows = try {
                    rowsByIds(ids)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    return@withMutationLock CleanupDeletionStart.Failed(
                        outcome = PermanentDeletionOutcome(failedCount = ids.distinct().size),
                        reason = error.message,
                    )
                }
                if (rows.isEmpty()) return@withMutationLock CleanupDeletionStart.NothingToDelete

                val rowIds = rows.map { it.id }
                try {
                    // Set the durable marker inside NonCancellable. If cancellation
                    // arrives as the transaction returns, the catch below still knows
                    // exactly what must be restored.
                    withContext(NonCancellable) {
                        reminderStateCoordinator.withLock {
                            reminderScheduler.cancelVisibleNotificationsBeforeStateChange(rowIds)
                            dao.stagePermanentConfirmation(rowIds)
                        }
                        reminderScheduler.cancelWorkForDeletedScreenshots(rowIds)
                    }
                    currentCoroutineContext().ensureActive()
                } catch (error: CancellationException) {
                    compensateConfirmationStaging(rowIds)
                    throw error
                } catch (error: Throwable) {
                    return@withMutationLock CleanupDeletionStart.Failed(
                        outcome = PermanentDeletionOutcome(failedCount = rows.size),
                        reason = error.message,
                    )
                }

                val preparation = try {
                    preparePermanentDeletion(rows)
                } catch (error: CancellationException) {
                    compensateConfirmationStaging(rowIds)
                    throw error
                }
                when (preparation) {
                    is PermanentDeletionPreparation.ConfirmationRequired ->
                        CleanupDeletionStart.ConfirmationRequired(
                            intentSender = preparation.intentSender,
                            rowIds = preparation.rowIds,
                        )

                    is PermanentDeletionPreparation.NoConfirmationRequired ->
                        CleanupDeletionStart.Completed(
                            finalizeRows(rows, restoreKnownSafeFailures = true),
                        )

                    is PermanentDeletionPreparation.Unavailable -> {
                        val restored = restoreConfirmationRows(rowIds)
                        if (restored == rowIds.size) {
                            CleanupDeletionStart.ConfirmationUnavailable
                        } else {
                            CleanupDeletionStart.RestorationPending(
                                rowIds = rowIds,
                                reason = preparation.reason,
                            )
                        }
                    }

                    PermanentDeletionPreparation.NothingToDelete -> {
                        val restored = restoreConfirmationRows(rowIds)
                        if (restored == rowIds.size) {
                            CleanupDeletionStart.NothingToDelete
                        } else {
                            CleanupDeletionStart.RestorationPending(
                                rowIds = rowIds,
                                reason = null,
                            )
                        }
                    }
                }
            }
        }

    /**
     * Atomically stages a destructive folder selection before any system request.
     * The durable marker is excluded from expiry and maintenance restores it if the
     * caller loses its recovery ids through cancellation or process death.
     */
    suspend fun stagePermanentDeletion(ids: List<Long>): PermanentDeletionPreparation =
        withContext(Dispatchers.IO) {
            mediaMutationCoordinator.withMutationLock {
                val rows = try {
                    rowsByIds(ids)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    return@withMutationLock PermanentDeletionPreparation.Unavailable(
                        rowIds = ids.distinct(),
                        reason = error.message,
                    )
                }
                if (rows.isEmpty()) {
                    return@withMutationLock PermanentDeletionPreparation.NothingToDelete
                }

                val interruptedIds = rows.filter {
                    it.deletedAt == CONFIRMATION_STAGED_AT
                }.map { it.id }
                if (interruptedIds.isNotEmpty()) {
                    return@withMutationLock PermanentDeletionPreparation.Unavailable(
                        rowIds = interruptedIds,
                        reconciliationPending = true,
                    )
                }

                val rowIds = rows.map { it.id }
                try {
                    withContext(NonCancellable) {
                        reminderStateCoordinator.withLock {
                            reminderScheduler.cancelVisibleNotificationsBeforeStateChange(rowIds)
                            dao.stagePermanentConfirmation(rowIds)
                        }
                        reminderScheduler.cancelWorkForDeletedScreenshots(rowIds)
                    }
                    currentCoroutineContext().ensureActive()
                } catch (error: CancellationException) {
                    compensateConfirmationStaging(rowIds)
                    throw error
                } catch (error: Throwable) {
                    return@withMutationLock PermanentDeletionPreparation.Unavailable(
                        rowIds = rowIds,
                        reason = error.message,
                    )
                }

                val preparation = try {
                    preparePermanentDeletion(rows)
                } catch (error: CancellationException) {
                    compensateConfirmationStaging(rowIds)
                    throw error
                }
                when (preparation) {
                    is PermanentDeletionPreparation.Unavailable -> {
                        val restored = restoreConfirmationRows(rowIds)
                        preparation.copy(restorationPending = restored != rowIds.size)
                    }

                    PermanentDeletionPreparation.NothingToDelete -> {
                        val restored = restoreConfirmationRows(rowIds)
                        if (restored == rowIds.size) {
                            preparation
                        } else {
                            PermanentDeletionPreparation.Unavailable(
                                rowIds = rowIds,
                                restorationPending = true,
                            )
                        }
                    }

                    else -> preparation
                }
            }
        }

    /** Describes whether a permanent operation needs Android's confirmation. */
    suspend fun preparePermanentDeletion(ids: List<Long>): PermanentDeletionPreparation =
        withContext(Dispatchers.IO) {
            mediaMutationCoordinator.withMutationLock {
                try {
                    preparePermanentDeletion(rowsByIds(ids))
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    PermanentDeletionPreparation.Unavailable(
                        rowIds = ids.distinct(),
                        reason = error.message,
                    )
                }
            }
        }

    private fun preparePermanentDeletion(
        rows: List<ScreenshotEntity>,
    ): PermanentDeletionPreparation {
        if (rows.isEmpty()) return PermanentDeletionPreparation.NothingToDelete

        val mediaRows = rows.filter { it.source == ScreenshotSource.MEDIA_STORE }
        val mediaRowsNeedingConfirmation = mediaRows.filterNot {
            it.deletedAt == PERMANENT_DELETION_PENDING_AT
        }
        val pickerIds = rows.filter { it.source == ScreenshotSource.PICKER }.map { it.id }
        val mediaIds = mediaRows.map { it.id }

        if (
            Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
            mediaRowsNeedingConfirmation.isEmpty()
        ) {
            return PermanentDeletionPreparation.NoConfirmationRequired(
                pickerRowIds = pickerIds,
                mediaStoreRowIds = mediaIds,
            )
        }

        return try {
            val sender = requestFactory.createPermanentDeleteRequest(
                mediaRowsNeedingConfirmation.map { it.uri.toUri() },
            )
            PermanentDeletionPreparation.ConfirmationRequired(
                intentSender = sender,
                rowIds = rows.map { it.id },
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            PermanentDeletionPreparation.Unavailable(
                rowIds = rows.map { it.id },
                reason = error.message,
            )
        }
    }

    /** Builds a MediaStore trash or restore request for reversible shelf/Find deletion. */
    suspend fun buildTrashRequest(ids: List<Long>, trash: Boolean): IntentSender? =
        withContext(Dispatchers.IO) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return@withContext null

            val uris = rowsByIds(ids)
                .filter { it.source == ScreenshotSource.MEDIA_STORE }
                .map { it.uri.toUri() }
            if (uris.isEmpty()) return@withContext null

            runCatching { requestFactory.createTrashRequest(uris, trash) }.getOrNull()
        }

    /**
     * Permanently finalizes each requested row and reports partial outcomes.
     *
     * Picker files are handled one at a time. A known-retained file permits its row
     * to be restored. Once a file is deleted, the row is either removed with its FTS
     * or left in the non-restorable pending state for maintenance to retry.
     */
    suspend fun finalizeDeletion(ids: List<Long>): PermanentDeletionOutcome =
        withContext(Dispatchers.IO) {
            mediaMutationCoordinator.withMutationLock {
                val rows = try {
                    rowsByIds(ids)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    return@withMutationLock PermanentDeletionOutcome(
                        failedCount = ids.distinct().size,
                        hiddenForRetryCount = ids.distinct().size,
                        infrastructureFailure = error.message ?: error::class.simpleName,
                    )
                }
                if (rows.isEmpty()) return@withMutationLock PermanentDeletionOutcome()
                finalizeRows(rows, restoreKnownSafeFailures = true)
            }
        }

    /**
     * Expires hidden rows without letting one private-file failure abort the pass.
     *
     * Failed picker rows stay hidden and eligible on every later pass. Other picker
     * rows, MediaStore rows, and their FTS are still finalized independently.
     * Legacy MediaStore rows become non-expiring tombstones instead of being
     * rediscovered from files Shelfie cannot remove.
     */
    suspend fun purgeExpired(threshold: Long): PermanentDeletionOutcome =
        withContext(Dispatchers.IO) {
            mediaMutationCoordinator.withMutationLock {
                val restoration = restoreAbandonedConfirmationRows()
                val expired = try {
                    dao.deletedBefore(threshold)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    return@withMutationLock restoration + PermanentDeletionOutcome(
                        infrastructureFailure = error.message ?: error::class.simpleName,
                    )
                }

                restoration + finalizeRows(expired, restoreKnownSafeFailures = false)
            }
        }

    private suspend fun finalizeRows(
        rows: List<ScreenshotEntity>,
        restoreKnownSafeFailures: Boolean,
    ): PermanentDeletionOutcome {
        val actionableRows = rows.filterNot { row ->
            row.deletedAt == LEGACY_MEDIA_TOMBSTONE_DELETED_AT
        }
        if (actionableRows.isEmpty()) return PermanentDeletionOutcome()

        val transition = transitionToPermanentPending(
            rows = actionableRows,
            restoreKnownSafeFailures = restoreKnownSafeFailures,
        )
        var outcome = transition.failureOutcome
        transition.readyRows.filter { it.source == ScreenshotSource.PICKER }.forEach { row ->
            outcome += finalizePickerRow(row, restoreKnownSafeFailures)
        }

        val mediaRows = transition.readyRows.filter {
            it.source == ScreenshotSource.MEDIA_STORE
        }
        if (mediaRows.isNotEmpty()) {
            outcome += if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                finalizeLegacyMediaRows(mediaRows, restoreKnownSafeFailures)
            } else {
                hardDeleteHiddenRows(mediaRows)
            }
        }
        return outcome
    }

    private data class PendingTransition(
        val readyRows: List<ScreenshotEntity>,
        val failureOutcome: PermanentDeletionOutcome,
    )

    private suspend fun transitionToPermanentPending(
        rows: List<ScreenshotEntity>,
        restoreKnownSafeFailures: Boolean,
    ): PendingTransition {
        val batchCompleted = try {
            markPermanentDeletionPendingAndCancel(rows.map { it.id }) == rows.size
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            false
        }
        if (batchCompleted) return PendingTransition(rows, PermanentDeletionOutcome())

        // The batch either rolled back or skipped a row. Isolate the transition so
        // one malformed/locked row cannot stop unrelated expiry candidates before
        // any picker file is touched.
        val ready = mutableListOf<ScreenshotEntity>()
        var failures = PermanentDeletionOutcome()
        rows.forEach { row ->
            var transitionError: String? = null
            val transitioned = try {
                markPermanentDeletionPendingAndCancel(listOf(row.id)) == 1
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                transitionError = error.message ?: error::class.simpleName
                false
            }

            if (transitioned) {
                ready += row
            } else {
                failures += pendingTransitionFailure(
                    row = row,
                    restoreKnownSafeFailure = restoreKnownSafeFailures,
                    reason = transitionError,
                )
            }
        }
        return PendingTransition(ready, failures)
    }

    private suspend fun pendingTransitionFailure(
        row: ScreenshotEntity,
        restoreKnownSafeFailure: Boolean,
        reason: String?,
    ): PermanentDeletionOutcome {
        val canRestore = restoreKnownSafeFailure &&
            row.deletedAt != PERMANENT_DELETION_PENDING_AT &&
            (row.source == ScreenshotSource.PICKER ||
                Build.VERSION.SDK_INT < Build.VERSION_CODES.R)
        val restored = when {
            !canRestore -> 0
            row.deletedAt == CONFIRMATION_STAGED_AT ->
                restoreConfirmationRows(listOf(row.id))
            else -> restoreOrdinaryRows(listOf(row.id))
        }
        return PermanentDeletionOutcome(
            failedCount = 1,
            hiddenForRetryCount = if (restored == 1) 0 else 1,
            restoredRowIds = if (restored == 1) setOf(row.id) else emptySet(),
            infrastructureFailure = reason,
        )
    }

    private suspend fun finalizePickerRow(
        row: ScreenshotEntity,
        restoreKnownSafeFailure: Boolean,
    ): PermanentDeletionOutcome {
        val fileResult = try {
            pickerFiles.delete(row.mediaStoreId, row.uri)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            return PermanentDeletionOutcome(
                failedCount = 1,
                hiddenForRetryCount = 1,
                infrastructureFailure = error.message ?: error::class.simpleName,
            )
        }

        if (fileResult == PickerFileDeletionResult.RETAINED) {
            if (!restoreKnownSafeFailure) {
                return PermanentDeletionOutcome(failedCount = 1, hiddenForRetryCount = 1)
            }

            val restored = restorePendingRows(listOf(row.id))
            return PermanentDeletionOutcome(
                failedCount = 1,
                hiddenForRetryCount = if (restored == 1) 0 else 1,
                restoredRowIds = if (restored == 1) setOf(row.id) else emptySet(),
            )
        }

        return hardDeleteHiddenRows(listOf(row))
    }

    private suspend fun finalizeLegacyMediaRows(
        rows: List<ScreenshotEntity>,
        restoreKnownSafeFailures: Boolean,
    ): PermanentDeletionOutcome {
        val ids = rows.map { it.id }
        return try {
            val tombstoned = dao.markLegacyMediaTombstones(ids)
            PermanentDeletionOutcome(
                removedCount = tombstoned,
                failedCount = (rows.size - tombstoned).coerceAtLeast(0),
                hiddenForRetryCount = (rows.size - tombstoned).coerceAtLeast(0),
                indexOnlyRemovedCount = tombstoned,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            // The batch transaction rolled back. Retry one row at a time so one bad
            // Room row cannot retain every otherwise-safe legacy expiry candidate.
            var isolated = PermanentDeletionOutcome()
            rows.forEach { row ->
                isolated += try {
                    val tombstoned = dao.markLegacyMediaTombstones(listOf(row.id))
                    if (tombstoned == 1) {
                        PermanentDeletionOutcome(
                            removedCount = 1,
                            indexOnlyRemovedCount = 1,
                        )
                    } else {
                        failedLegacyRow(row.id, restoreKnownSafeFailures, null)
                    }
                } catch (rowError: CancellationException) {
                    throw rowError
                } catch (rowError: Throwable) {
                    failedLegacyRow(
                        row.id,
                        restoreKnownSafeFailures,
                        rowError.message ?: rowError::class.simpleName,
                    )
                }
            }
            isolated
        }
    }

    private suspend fun failedLegacyRow(
        id: Long,
        restoreKnownSafeFailure: Boolean,
        reason: String?,
    ): PermanentDeletionOutcome {
        val restored = if (restoreKnownSafeFailure) restorePendingRows(listOf(id)) else 0
        return PermanentDeletionOutcome(
            failedCount = 1,
            hiddenForRetryCount = 1 - restored,
            restoredRowIds = if (restored == 1) setOf(id) else emptySet(),
            infrastructureFailure = reason,
        )
    }

    private suspend fun hardDeleteHiddenRows(
        rows: List<ScreenshotEntity>,
    ): PermanentDeletionOutcome {
        if (rows.isEmpty()) return PermanentDeletionOutcome()
        return try {
            val removed = dao.hardDelete(rows.map { it.id })
            val failed = (rows.size - removed).coerceAtLeast(0)
            PermanentDeletionOutcome(
                removedCount = removed,
                failedCount = failed,
                hiddenForRetryCount = failed,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            // hardDelete is transactional, so the failed batch removed nothing. An
            // isolated retry lets every unaffected media row or picker row finish.
            var isolated = PermanentDeletionOutcome()
            rows.forEach { row ->
                isolated += try {
                    val removed = dao.hardDelete(listOf(row.id))
                    PermanentDeletionOutcome(
                        removedCount = removed,
                        failedCount = 1 - removed.coerceAtMost(1),
                        hiddenForRetryCount = 1 - removed.coerceAtMost(1),
                    )
                } catch (rowError: CancellationException) {
                    throw rowError
                } catch (rowError: Throwable) {
                    PermanentDeletionOutcome(
                        failedCount = 1,
                        hiddenForRetryCount = 1,
                        infrastructureFailure =
                            rowError.message ?: rowError::class.simpleName,
                    )
                }
            }
            isolated
        }
    }

    private suspend fun restoreAbandonedConfirmationRows(): PermanentDeletionOutcome {
        val stagedRows = try {
            dao.confirmationStagedRows().filter { row ->
                row.source == ScreenshotSource.PICKER
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            return PermanentDeletionOutcome(
                infrastructureFailure = error.message ?: error::class.simpleName,
            )
        }
        if (stagedRows.isEmpty()) return PermanentDeletionOutcome()

        var rowsToRetry = stagedRows
        var restoredBeforeRetry: Set<Long> = emptySet()
        try {
            if (dao.restoreConfirmationStaged(stagedRows.map { it.id }) == stagedRows.size) {
                return PermanentDeletionOutcome(
                    restoredRowIds = stagedRows.mapTo(linkedSetOf()) { it.id },
                )
            }
            val requested = stagedRows.mapTo(hashSetOf()) { it.id }
            rowsToRetry = dao.confirmationStagedRows().filter { it.id in requested }
            restoredBeforeRetry = requested - rowsToRetry.mapTo(hashSetOf()) { it.id }
            if (rowsToRetry.isEmpty()) {
                return PermanentDeletionOutcome(restoredRowIds = restoredBeforeRetry)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            // The transaction rolled back. Isolate retries below.
        }

        var outcome = PermanentDeletionOutcome(restoredRowIds = restoredBeforeRetry)
        rowsToRetry.forEach { row ->
            val restored = try {
                dao.restoreConfirmationStaged(listOf(row.id))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                outcome += PermanentDeletionOutcome(
                    failedCount = 1,
                    hiddenForRetryCount = 1,
                    infrastructureFailure = error.message ?: error::class.simpleName,
                )
                return@forEach
            }
            if (restored == 1) {
                outcome += PermanentDeletionOutcome(restoredRowIds = setOf(row.id))
            } else {
                outcome += PermanentDeletionOutcome(
                    failedCount = 1,
                    hiddenForRetryCount = 1,
                )
            }
        }
        return outcome
    }

    private suspend fun compensateConfirmationStaging(ids: List<Long>) {
        restoreConfirmationRows(ids)
    }

    private suspend fun restoreConfirmationRows(ids: List<Long>): Int {
        if (ids.isEmpty()) return 0
        return withContext(NonCancellable) {
            try {
                dao.restoreConfirmationStaged(ids)
            } catch (_: Throwable) {
                0
            }
        }
    }

    private suspend fun restoreOrdinaryRows(ids: List<Long>): Int {
        if (ids.isEmpty()) return 0
        return try {
            dao.restore(ids)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            0
        }
    }

    private suspend fun restorePendingRows(ids: List<Long>): Int {
        if (ids.isEmpty()) return 0
        return try {
            dao.restorePermanentDeletionPending(ids)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            0
        }
    }

    private suspend fun markPermanentDeletionPendingAndCancel(ids: List<Long>): Int {
        val requested = ids.distinct()
        val transitioned = reminderStateCoordinator.withLock {
            reminderScheduler.cancelVisibleNotificationsBeforeStateChange(requested)
            dao.markPermanentDeletionPending(requested)
        }
        if (transitioned == requested.size) cancelReminderWork(requested)
        return transitioned
    }

    private suspend fun cancelReminderWork(ids: List<Long>) {
        if (ids.isEmpty()) return
        withContext(NonCancellable) {
            reminderScheduler.cancelWorkForDeletedScreenshots(ids)
        }
    }

    private suspend fun rowsByIds(ids: List<Long>): List<ScreenshotEntity> =
        ids.distinct()
            .chunked(SQL_ID_CHUNK)
            .flatMap { chunk -> dao.byIds(chunk) }

    /** True when Android can permanently delete MediaStore files after confirmation. */
    @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.R)
    fun canDeleteFiles(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    companion object {
        const val RECOVERY_WINDOW_DAYS = 30
    }
}

/** Structured result for cross-store finalization and expiry. */
data class PermanentDeletionOutcome(
    /** Rows hard-deleted, plus durable legacy index-only tombstones created. */
    val removedCount: Int = 0,
    /** Rows that could not be finalized during this pass. */
    val failedCount: Int = 0,
    /** Failed rows deliberately kept invisible because their file may be gone. */
    val hiddenForRetryCount: Int = 0,
    /** Successful removals whose MediaStore file remains on Android 10 and below. */
    val indexOnlyRemovedCount: Int = 0,
    /** Rows safely restored because their external file is known to remain usable. */
    val restoredRowIds: Set<Long> = emptySet(),
    /** Non-row failure detail for diagnostics; UI uses localized messages instead. */
    val infrastructureFailure: String? = null,
) {
    val isComplete: Boolean get() = failedCount == 0 && infrastructureFailure == null
    val permanentlyDeletedCount: Int get() = removedCount - indexOnlyRemovedCount

    operator fun plus(other: PermanentDeletionOutcome): PermanentDeletionOutcome =
        PermanentDeletionOutcome(
            removedCount = removedCount + other.removedCount,
            failedCount = failedCount + other.failedCount,
            hiddenForRetryCount = hiddenForRetryCount + other.hiddenForRetryCount,
            indexOnlyRemovedCount = indexOnlyRemovedCount + other.indexOnlyRemovedCount,
            restoredRowIds = restoredRowIds + other.restoredRowIds,
            infrastructureFailure = infrastructureFailure ?: other.infrastructureFailure,
        )
}

sealed interface CleanupDeletionStart {
    data class ConfirmationRequired(
        val intentSender: IntentSender,
        val rowIds: List<Long>,
    ) : CleanupDeletionStart

    data class Completed(val outcome: PermanentDeletionOutcome) : CleanupDeletionStart

    data class Failed(
        val outcome: PermanentDeletionOutcome,
        val reason: String?,
    ) : CleanupDeletionStart

    data class RestorationPending(
        val rowIds: List<Long>,
        val reason: String?,
    ) : CleanupDeletionStart

    data object ConfirmationUnavailable : CleanupDeletionStart
    data object NothingToDelete : CleanupDeletionStart
}

sealed interface PermanentDeletionPreparation {
    data class ConfirmationRequired(
        val intentSender: IntentSender,
        /** Includes picker rows deferred until the MediaStore confirmation succeeds. */
        val rowIds: List<Long>,
    ) : PermanentDeletionPreparation

    data class NoConfirmationRequired(
        val pickerRowIds: List<Long>,
        val mediaStoreRowIds: List<Long>,
    ) : PermanentDeletionPreparation {
        val rowIds: List<Long> get() = pickerRowIds + mediaStoreRowIds
    }

    data class Unavailable(
        val rowIds: List<Long>,
        val restorationPending: Boolean = false,
        val reconciliationPending: Boolean = false,
        val reason: String? = null,
    ) : PermanentDeletionPreparation
    data object NothingToDelete : PermanentDeletionPreparation
}
