package com.shelfie.feature.cleanup

import android.content.IntentSender
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.shelfie.core.media.CleanupAnalyzer
import com.shelfie.core.media.CleanupDeletionStart
import com.shelfie.core.media.CleanupReport
import com.shelfie.core.media.PermanentDeletionOutcome
import com.shelfie.core.media.ScreenshotDeleter
import com.shelfie.core.model.Screenshot
import dagger.hilt.android.lifecycle.HiltViewModel
import com.shelfie.core.designsystem.component.UiMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class CleanupViewModel @Inject constructor(
    private val analyzer: CleanupAnalyzer,
    private val deleter: ScreenshotDeleter,
) : ViewModel() {

    private val _state = MutableStateFlow(
        CleanupUiState(canDeleteFiles = deleter.canDeleteFiles()),
    )
    val state = _state.asStateFlow()

    /** Ids awaiting the system delete confirmation. */
    private var pendingIds: List<Long> = emptyList()

    /** Confirmation staging whose safe restoration has not committed yet. */
    private var pendingRestoreIds: List<Long> = emptyList()

    init {
        refresh()
    }

    fun refresh() {
        _state.update { it.copy(isLoading = true) }
        viewModelScope.launch {
            val report = analyzer.analyze()
            _state.update { current ->
                val updated = current.copy(report = report, isLoading = false)
                val selectableIds = updated.openGroup
                    ?.let(updated::itemsFor)
                    .orEmpty()
                    .mapTo(mutableSetOf(), Screenshot::id)
                updated.copy(selectedIds = updated.selectedIds.intersect(selectableIds))
            }
        }
    }

    fun onCategoryOpened(group: CleanupGroup) {
        // Duplicate recommendations are never deletion instructions. Starting every
        // review empty guarantees that near duplicates are not preselected and that
        // exact copies still require an explicit user choice before confirmation.
        _state.update { it.copy(openGroup = group, selectedIds = emptySet()) }
    }

    fun onCategoryClosed() {
        _state.update { it.copy(openGroup = null, selectedIds = emptySet()) }
    }

    fun onToggleSelected(id: Long) {
        _state.update { current ->
            val selectableIds = current.openGroup
                ?.let(current::itemsFor)
                .orEmpty()
                .mapTo(mutableSetOf(), Screenshot::id)
            if (id !in selectableIds) return@update current

            val selected = current.selectedIds.toMutableSet()
            if (!selected.add(id)) selected.remove(id)
            current.copy(selectedIds = selected)
        }
    }

    /** Selects only the current category's deletable members, never a keeper. */
    fun onSelectAll() {
        _state.update { current ->
            val selected = current.openGroup
                ?.let(current::itemsFor)
                .orEmpty()
                .mapTo(mutableSetOf(), Screenshot::id)
            current.copy(selectedIds = selected)
        }
    }

    /**
     * Changes the retained member without turning the previous keeper into an
     * implicit deletion. Both keepers are removed from the current selection.
     */
    fun onDuplicateKeeperChanged(groupId: Long, memberId: Long) {
        _state.update { current ->
            if (current.openGroup != CleanupGroup.DUPLICATES) return@update current
            val group = current.report.duplicateGroups.firstOrNull { it.id == groupId }
                ?: return@update current
            if (group.allMembers.none { it.id == memberId } || group.keep.id == memberId) {
                return@update current
            }

            val updatedReport = current.report.keeping(groupId, memberId)
            val removableIds = updatedReport.duplicateGroups
                .flatMap { it.removable }
                .mapTo(mutableSetOf(), Screenshot::id)
            current.copy(
                report = updatedReport,
                selectedIds = current.selectedIds
                    .minus(memberId)
                    .minus(group.keep.id)
                    .intersect(removableIds),
            )
        }
    }

    fun onClearSelection() {
        _state.update { it.copy(selectedIds = emptySet()) }
    }

    /**
     * Starts Cleanup's irreversible deletion flow.
     *
     * MediaStore rows on Android 11+ stay soft-deleted until the system confirms.
     * Picker-only selections need no system dialog and are permanently removed at
     * once. On older Android releases, picker copies are removed while MediaStore
     * files remain on disk and only their Shelfie rows are hidden.
     */
    fun onDeleteSelected(onConfirmationRequired: (IntentSender) -> Unit) {
        val current = _state.value
        val selectableIds = current.openGroup
            ?.let(current::itemsFor)
            .orEmpty()
            .mapTo(mutableSetOf(), Screenshot::id)
        val ids = current.selectedIds.filter { it in selectableIds }
        if (ids.isEmpty()) return

        viewModelScope.launch {
            val start = try {
                deleter.beginCleanup(ids)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                CleanupDeletionStart.Failed(
                    outcome = PermanentDeletionOutcome(failedCount = ids.size),
                    reason = error.message,
                )
            }

            when (start) {
                is CleanupDeletionStart.ConfirmationRequired -> {
                    pendingIds = start.rowIds
                    onConfirmationRequired(start.intentSender)
                }

                is CleanupDeletionStart.Completed -> {
                    applyFinalizationOutcome(
                        outcome = start.outcome,
                        confirmedMediaDeletion = false,
                    )
                    refresh()
                }

                is CleanupDeletionStart.Failed -> {
                    pendingIds = emptyList()
                    _state.update { current ->
                        current.copy(
                            selectedIds = when {
                                start.outcome.restoredRowIds.isNotEmpty() ->
                                    start.outcome.restoredRowIds
                                start.outcome.hiddenForRetryCount == 0 -> current.selectedIds
                                else -> emptySet()
                            },
                            lastMessage = failureMessage(
                                outcome = start.outcome,
                                confirmedMediaDeletion = false,
                            ),
                        )
                    }
                    refresh()
                }

                is CleanupDeletionStart.RestorationPending -> {
                    pendingIds = emptyList()
                    pendingRestoreIds = start.rowIds
                    _state.update {
                        it.copy(
                            selectedIds = emptySet(),
                            restoreRetryAvailable = true,
                            lastMessage = UiMessage.Text(R.string.cleanup_restore_failed),
                        )
                    }
                    refresh()
                }

                CleanupDeletionStart.ConfirmationUnavailable -> {
                    // beginCleanup restored every row. Keep the selection so the
                    // user can retry rather than making it look deleted.
                    pendingIds = emptyList()
                    _state.update {
                        it.copy(
                            lastMessage = UiMessage.Text(
                                R.string.cleanup_confirmation_unavailable,
                            ),
                        )
                    }
                }

                CleanupDeletionStart.NothingToDelete -> {
                    pendingIds = emptyList()
                    _state.update {
                        it.copy(selectedIds = emptySet(), openGroup = null, lastMessage = null)
                    }
                    refresh()
                }
            }
        }
    }

    private fun completedWithoutConfirmationMessage(
        outcome: PermanentDeletionOutcome,
    ): UiMessage? {
        val permanentlyDeleted = outcome.permanentlyDeletedCount
        val indexOnlyRemoved = outcome.indexOnlyRemovedCount
        return when {
            permanentlyDeleted > 0 && indexOnlyRemoved > 0 -> UiMessage.Plural(
                resId = R.plurals.cleanup_picker_deleted_media_removed,
                quantity = permanentlyDeleted,
                args = listOf(permanentlyDeleted, indexOnlyRemoved),
            )

            permanentlyDeleted > 0 -> UiMessage.Plural(
                resId = R.plurals.cleanup_picker_deleted,
                quantity = permanentlyDeleted,
                args = listOf(permanentlyDeleted),
            )

            indexOnlyRemoved > 0 -> UiMessage.Plural(
                resId = R.plurals.cleanup_removed_index_only,
                quantity = indexOnlyRemoved,
                args = listOf(indexOnlyRemoved),
            )

            else -> null
        }
    }

    private fun applyFinalizationOutcome(
        outcome: PermanentDeletionOutcome,
        confirmedMediaDeletion: Boolean,
    ) {
        pendingIds = emptyList()
        pendingRestoreIds = emptyList()
        _state.update {
            it.copy(
                selectedIds = outcome.restoredRowIds,
                restoreRetryAvailable = false,
                openGroup = it.openGroup.takeIf { outcome.restoredRowIds.isNotEmpty() },
                lastMessage = if (outcome.isComplete) {
                    if (confirmedMediaDeletion) {
                        UiMessage.Plural(
                            R.plurals.cleanup_deleted,
                            outcome.removedCount,
                            listOf(outcome.removedCount),
                        )
                    } else {
                        completedWithoutConfirmationMessage(outcome)
                    }
                } else {
                    failureMessage(outcome, confirmedMediaDeletion)
                },
            )
        }
    }

    private fun failureMessage(
        outcome: PermanentDeletionOutcome,
        confirmedMediaDeletion: Boolean,
    ): UiMessage = when {
        outcome.removedCount > 0 -> UiMessage.Plural(
            R.plurals.cleanup_partial_failure,
            outcome.failedCount,
            listOf(
                outcome.removedCount,
                outcome.failedCount,
                outcome.hiddenForRetryCount,
            ),
        )

        confirmedMediaDeletion && outcome.hiddenForRetryCount > 0 ->
            UiMessage.Text(R.string.cleanup_finalize_failed)

        outcome.hiddenForRetryCount > 0 -> UiMessage.Plural(
            R.plurals.cleanup_hidden_retry,
            outcome.failedCount,
            listOf(outcome.failedCount),
        )

        else -> UiMessage.Text(R.string.cleanup_delete_failed)
    }

    /** The user accepted the system delete dialog. */
    fun onDeletionConfirmed() {
        val ids = pendingIds
        if (ids.isEmpty()) return

        viewModelScope.launch {
            val outcome = try {
                deleter.finalizeDeletion(ids)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                PermanentDeletionOutcome(
                    failedCount = ids.size,
                    hiddenForRetryCount = ids.size,
                    infrastructureFailure = error.message,
                )
            }
            applyFinalizationOutcome(outcome, confirmedMediaDeletion = true)
            refresh()
        }
    }

    /** The user declined the system delete dialog, so restore the staged rows. */
    fun onDeletionCancelled() {
        val ids = pendingIds
        if (ids.isEmpty()) return

        viewModelScope.launch {
            try {
                val restored = deleter.restoreCancelledConfirmation(ids)
                pendingIds = emptyList()
                if (restored == ids.distinct().size) {
                    pendingRestoreIds = emptyList()
                    _state.update {
                        it.copy(
                            selectedIds = emptySet(),
                            restoreRetryAvailable = false,
                            lastMessage = null,
                        )
                    }
                } else {
                    pendingRestoreIds = ids
                    _state.update {
                        it.copy(
                            restoreRetryAvailable = true,
                            lastMessage = UiMessage.Text(R.string.cleanup_restore_failed),
                        )
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                pendingIds = emptyList()
                pendingRestoreIds = ids
                _state.update {
                    it.copy(
                        restoreRetryAvailable = true,
                        lastMessage = UiMessage.Text(R.string.cleanup_restore_failed),
                    )
                }
            }
            refresh()
        }
    }

    fun retryPendingRestore() {
        val ids = pendingRestoreIds
        if (ids.isEmpty()) return

        viewModelScope.launch {
            try {
                val restored = deleter.restoreCancelledConfirmation(ids)
                if (restored == ids.distinct().size) {
                    pendingRestoreIds = emptyList()
                    _state.update {
                        it.copy(restoreRetryAvailable = false, lastMessage = null)
                    }
                } else {
                    _state.update {
                        it.copy(lastMessage = UiMessage.Text(R.string.cleanup_restore_failed))
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                _state.update {
                    it.copy(lastMessage = UiMessage.Text(R.string.cleanup_restore_failed))
                }
            }
            refresh()
        }
    }

    fun onMessageShown() {
        _state.update { it.copy(lastMessage = null) }
    }
}

enum class CleanupGroup { DUPLICATES, BLURRY, OLDER }

data class CleanupUiState(
    val report: CleanupReport = CleanupReport(),
    val isLoading: Boolean = true,
    val openGroup: CleanupGroup? = null,
    val selectedIds: Set<Long> = emptySet(),
    val canDeleteFiles: Boolean = true,
    val restoreRetryAvailable: Boolean = false,
    val lastMessage: UiMessage? = null,
) {
    /** Items in the currently open group, excluding duplicate members marked to keep. */
    fun itemsFor(group: CleanupGroup): List<Screenshot> = when (group) {
        CleanupGroup.DUPLICATES -> report.duplicateGroups.flatMap { it.removable }
        CleanupGroup.BLURRY -> report.blurry
        CleanupGroup.OLDER -> report.olderScreenshots
    }
}
