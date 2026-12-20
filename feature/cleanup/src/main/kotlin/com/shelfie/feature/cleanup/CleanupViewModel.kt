package com.shelfie.feature.cleanup

import android.content.IntentSender
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.shelfie.core.media.CleanupAnalyzer
import com.shelfie.core.media.CleanupDeletionStart
import com.shelfie.core.media.CleanupReport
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

    init {
        refresh()
    }

    fun refresh() {
        _state.update { it.copy(isLoading = true) }
        viewModelScope.launch {
            val report = analyzer.analyze()
            _state.update { it.copy(report = report, isLoading = false) }
        }
    }

    fun onCategoryOpened(group: CleanupGroup) {
        _state.update { it.copy(openGroup = group) }
    }

    fun onCategoryClosed() {
        _state.update { it.copy(openGroup = null, selectedIds = emptySet()) }
    }

    fun onToggleSelected(id: Long) {
        _state.update { current ->
            val selected = current.selectedIds.toMutableSet()
            if (!selected.add(id)) selected.remove(id)
            current.copy(selectedIds = selected)
        }
    }

    fun onSelectAll(ids: List<Long>) {
        _state.update { it.copy(selectedIds = ids.toSet()) }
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
        val ids = _state.value.selectedIds.toList()
        if (ids.isEmpty()) return

        viewModelScope.launch {
            val start = try {
                deleter.beginCleanup(ids)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                runCatching { deleter.restore(ids) }
                CleanupDeletionStart.Failed(error.message)
            }

            when (start) {
                is CleanupDeletionStart.ConfirmationRequired -> {
                    pendingIds = start.rowIds
                    onConfirmationRequired(start.intentSender)
                }

                is CleanupDeletionStart.Completed -> {
                    _state.update {
                        it.copy(
                            selectedIds = emptySet(),
                            openGroup = null,
                            lastMessage = completedWithoutConfirmationMessage(start),
                        )
                    }
                    refresh()
                }

                is CleanupDeletionStart.Failed -> {
                    pendingIds = emptyList()
                    _state.update {
                        it.copy(lastMessage = UiMessage.Text(R.string.cleanup_delete_failed))
                    }
                    refresh()
                }

                CleanupDeletionStart.ConfirmationUnavailable -> {
                    // beginCleanup already restored every row. Keep the selection so
                    // the user can retry rather than making it look deleted.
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
        result: CleanupDeletionStart.Completed,
    ): UiMessage? = when {
        result.pickerDeleted > 0 && result.indexOnlyRemoved > 0 -> UiMessage.Plural(
            resId = R.plurals.cleanup_picker_deleted_media_removed,
            quantity = result.pickerDeleted,
            args = listOf(result.pickerDeleted, result.indexOnlyRemoved),
        )

        result.pickerDeleted > 0 -> UiMessage.Plural(
            resId = R.plurals.cleanup_picker_deleted,
            quantity = result.pickerDeleted,
            args = listOf(result.pickerDeleted),
        )

        result.indexOnlyRemoved > 0 -> UiMessage.Plural(
            resId = R.plurals.cleanup_removed_index_only,
            quantity = result.indexOnlyRemoved,
            args = listOf(result.indexOnlyRemoved),
        )

        else -> null
    }

    /** The user accepted the system delete dialog. */
    fun onDeletionConfirmed() {
        val ids = pendingIds
        if (ids.isEmpty()) return

        viewModelScope.launch {
            try {
                val removed = deleter.finalizeDeletion(ids)
                pendingIds = emptyList()
                _state.update {
                    it.copy(
                        selectedIds = emptySet(),
                        openGroup = null,
                        lastMessage = UiMessage.Plural(
                            R.plurals.cleanup_deleted,
                            removed,
                            listOf(removed),
                        ),
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                pendingIds = emptyList()
                _state.update {
                    it.copy(
                        selectedIds = emptySet(),
                        openGroup = null,
                        lastMessage = UiMessage.Text(R.string.cleanup_finalize_failed),
                    )
                }
            }
            refresh()
        }
    }

    /** The user declined the system delete dialog, so restore the soft delete. */
    fun onDeletionCancelled() {
        val ids = pendingIds
        pendingIds = emptyList()

        viewModelScope.launch {
            deleter.restore(ids)
            _state.update { it.copy(selectedIds = emptySet(), lastMessage = null) }
            refresh()
        }
    }

    fun onMessageShown() {
        _state.update { it.copy(lastMessage = null) }
    }
}

enum class CleanupGroup { DUPLICATES, BLURRY, OLD }

data class CleanupUiState(
    val report: CleanupReport = CleanupReport(),
    val isLoading: Boolean = true,
    val openGroup: CleanupGroup? = null,
    val selectedIds: Set<Long> = emptySet(),
    val canDeleteFiles: Boolean = true,
    val lastMessage: UiMessage? = null,
) {
    /** Items in the currently open group, excluding any marked to keep. */
    fun itemsFor(group: CleanupGroup): List<Screenshot> = when (group) {
        CleanupGroup.DUPLICATES -> report.duplicateGroups.flatMap { it.removable }
        CleanupGroup.BLURRY -> report.blurry
        CleanupGroup.OLD -> report.oldAndUnopened
    }
}
