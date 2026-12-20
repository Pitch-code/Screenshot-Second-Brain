package com.shelfie.feature.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import com.shelfie.core.designsystem.component.ShelfChip
import com.shelfie.core.designsystem.component.UiMessage
import com.shelfie.core.media.FolderPermanentDeletionResult
import com.shelfie.core.media.PermanentDeletionOutcome
import com.shelfie.core.media.PermanentDeletionPreparation
import com.shelfie.core.media.ScreenshotDeleter
import com.shelfie.core.media.ScreenshotImageSharer
import com.shelfie.core.media.ScreenshotRepository
import com.shelfie.core.media.ScreenshotSelection
import com.shelfie.core.model.Folder
import com.shelfie.core.model.FolderIcon
import com.shelfie.core.model.Screenshot
import com.shelfie.core.model.SearchDateRange
import com.shelfie.core.model.SearchQuery
import com.shelfie.core.model.SearchSpec
import com.shelfie.core.model.ShelfFilter
import com.shelfie.core.model.ShelfSortOrder
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import android.content.IntentSender
import javax.inject.Inject

/**
 * Backs the Find tab: browse by folder or category, and search inside text.
 *
 * Folders and categories live here rather than on the shelf because they answer the
 * same question the search box does — "where is that thing I remember?" — whereas
 * the shelf answers "what have I got, most recent first". Putting them together
 * means one place to look for something, instead of a filter row on one tab and a
 * search box on another.
 */
@HiltViewModel
class SearchViewModel @Inject constructor(
    private val repository: ScreenshotRepository,
    private val deleter: ScreenshotDeleter,
    private val imageSharer: ScreenshotImageSharer,
) : ViewModel() {

    /**
     * The same multi-select as the shelf, from the same controller.
     *
     * Selecting inside a folder used to be impossible: all of this lived in the shelf
     * and nowhere else, so the Find tab could show a folder's contents but not act on
     * them. Sharing the controller rather than copying it means a fix to delete or
     * move behaviour applies to both screens by construction.
     */
    val selection = ScreenshotSelection(repository, deleter, imageSharer, viewModelScope)

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query

    private val selectedFilter = MutableStateFlow<ShelfFilter?>(null)
    val scope: StateFlow<ShelfFilter?> = selectedFilter

    private val _searchFilters = MutableStateFlow(SearchFilterState())
    val searchFilters: StateFlow<SearchFilterState> = _searchFilters

    /**
     * The one routing decision for Find content.
     *
     * Both paging streams consume this shared state, so a scope alone starts only
     * the browse pager, while searchable text or a structured filter starts only
     * the search pager. Switching modes cancels the old pager before the replacement
     * is created.
     */
    internal val contentMode: StateFlow<FindContentMode> = combine(
        _query,
        selectedFilter,
        _searchFilters,
        ::findContentMode,
    )
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = FindContentMode.Overview,
        )

    /** Ranked results, active only for searchable text or structured filters. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val results: Flow<PagingData<Screenshot>> = contentMode
        .flatMapLatest { mode ->
            if (mode is FindContentMode.Search) {
                flow {
                    // Delay creation, rather than the mode itself. This cancels the
                    // previous pager immediately while preserving as-you-type debounce.
                    delay(DEBOUNCE_MILLIS)
                    emitAll(checkNotNull(repository.search(mode.spec)))
                }
            } else {
                flowOf(PagingData.empty())
            }
        }
        .cachedIn(viewModelScope)

    /** Contents of the selected scope, active only when no search criteria exist. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val browseItems: Flow<PagingData<Screenshot>> = contentMode
        .flatMapLatest { mode ->
            if (mode is FindContentMode.ScopedBrowse) {
                // Newest first regardless of the shelf's sort preference: inside a
                // folder the user is looking for something specific, and recency is
                // the most useful default. The shelf's ordering is its own concern.
                repository.pagedShelf(mode.scope, ShelfSortOrder.NEWEST_FIRST)
            } else {
                flowOf(PagingData.empty())
            }
        }
        .cachedIn(viewModelScope)

    val uiState: StateFlow<FindUiState> = combine(
        repository.observeFolderCounts(),
        repository.observeCategoryCounts(),
        selectedFilter,
        _searchFilters,
    ) { folders, categories, filter, searchFilters ->
        FindUiState(
            folders = folders.map { entry ->
                ShelfChip(
                    filter = ShelfFilter.InFolder(entry.folder.id),
                    count = entry.count,
                    folder = entry.folder,
                )
            },
            // "Not sorted" is shown here too, as a browsable group, so everything
            // the classifier could not place is reachable in one tap from Find
            // rather than only by scrolling the whole shelf. It sorts by count like
            // any other group.
            categories = categories
                .map { entry ->
                    ShelfChip(
                        filter = ShelfFilter.Category(entry.category),
                        count = entry.count,
                        category = entry.category,
                    )
                },
            selectedFilter = filter,
            searchFilters = searchFilters,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = FindUiState(),
    )

    /** Folders, for resolving a browsed folder's name in the header. */
    val folders: StateFlow<List<Folder>> = repository.observeFolders()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList(),
        )

    fun onQueryChange(value: String) {
        _query.value = value
    }

    /** Clears only typed text; scope and structured filters remain intentional. */
    fun onClear() {
        _query.value = ""
    }

    fun onFilterSelected(filter: ShelfFilter?) {
        selectedFilter.value = filter
    }

    fun onDateRangeSelected(range: SearchDateRange) {
        _searchFilters.update { current ->
            current.copy(
                dateRange = if (current.dateRange == range) SearchDateRange.ANY else range,
            )
        }
    }

    fun onHasLinkChanged(selected: Boolean) {
        _searchFilters.update { it.copy(hasLink = selected) }
    }

    fun onHasAmountChanged(selected: Boolean) {
        _searchFilters.update { it.copy(hasAmount = selected) }
    }

    fun onHasCodeChanged(selected: Boolean) {
        _searchFilters.update { it.copy(hasCode = selected) }
    }

    /** Clears date/entity filters but keeps text and scope. */
    fun onClearFilters() {
        _searchFilters.value = SearchFilterState()
    }

    /** Explicitly returns Find to its unscoped, unfiltered browse state. */
    fun onClearAll() {
        _query.value = ""
        selectedFilter.value = null
        _searchFilters.value = SearchFilterState()
    }

    // ---- Folder selection -------------------------------------------------------
    //
    // Folders used to carry a permanent ✕, which put an irreversible action one
    // stray tap away from the row you tap to open the folder — and it fired with no
    // confirmation at all. Deleting is now something you have to enter a mode to do,
    // matching how selecting screenshots already works on this screen.

    private val selectedFolderIds = MutableStateFlow<Set<Long>>(emptySet())
    val folderSelection: StateFlow<Set<Long>> = selectedFolderIds

    /**
     * The pending folder-delete confirmation, or null when none is open.
     *
     * Both counts travel together in one object, and the dialog exists only when this
     * does. That is the fix for a wrong number in the prompt: the count used to be a
     * separate flow that the screen read as soon as the dialog opened, so the dialog
     * could render before the query finished — showing zero, or worse, the count from
     * a previous selection. The title's folder count came straight from the live
     * selection meanwhile, so the two halves of the sentence could describe different
     * things.
     *
     * Counting first and opening afterwards makes that unrepresentable. A dialog about
     * permanently deleting someone's pictures is the last place to state a figure the
     * app has not actually established.
     */
    private val _folderDeletePrompt = MutableStateFlow<FolderDeletePrompt?>(null)
    val folderDeletePrompt: StateFlow<FolderDeletePrompt?> = _folderDeletePrompt

    /** Localized destructive-folder feedback consumed by Find's existing SnackbarHost. */
    private val _folderDeletionFeedback = MutableStateFlow<UiMessage?>(null)
    val folderDeletionFeedback: StateFlow<UiMessage?> = _folderDeletionFeedback

    private data class PendingFolderDeletion(
        val folderIds: List<Long>,
        val screenshotIds: List<Long>,
        val prompt: FolderDeletePrompt,
        val systemMediaDeletionConfirmed: Boolean,
        val restorationPending: Boolean = false,
    )

    /** Preserved across partial finalization so the exact hidden ids remain retryable. */
    private var pendingPermanentDelete: PendingFolderDeletion? = null

    fun onFolderLongPress(folderId: Long) {
        selectedFolderIds.update { it + folderId }
    }

    fun onFolderToggle(folderId: Long) {
        selectedFolderIds.update { if (folderId in it) it - folderId else it + folderId }
    }

    fun clearFolderSelection() {
        selectedFolderIds.value = emptySet()
        // A prompt describing a selection that no longer exists must not survive it.
        _folderDeletePrompt.value = null
    }

    /** A folder deletion awaiting confirmation, with what it would affect. */
    data class FolderDeletePrompt(val folderCount: Int, val screenshotCount: Int)

    /**
     * Counts what is at stake, before asking.
     *
     * Called when the confirmation opens rather than kept continuously up to date,
     * because it is only ever read at that one moment and a live count would mean a
     * query on every tap of a folder row.
     */
    fun onDeleteFoldersRequested() {
        val folderIds = selectedFolderIds.value.toList()
        if (folderIds.isEmpty()) return

        viewModelScope.launch {
            // Deliberately opens nothing if the count cannot be read. Asking someone
            // to confirm a permanent deletion without being able to say what it covers
            // is worse than appearing not to respond, and this is a local indexed
            // read — if it fails, the folder list on screen is not trustworthy either.
            val affected = try {
                repository.screenshotIdsInFolders(folderIds)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                _folderDeletionFeedback.value =
                    UiMessage.Text(R.string.find_folder_read_failed)
                return@launch
            }

            _folderDeletePrompt.value = FolderDeletePrompt(
                // Snapshotted alongside the count so the title and the body can never
                // describe different selections.
                folderCount = folderIds.size,
                screenshotCount = affected.size,
            )
        }
    }

    fun onFolderDeleteDismissed() {
        _folderDeletePrompt.value = null
    }

    /**
     * Deletes the folders and keeps every screenshot.
     *
     * The screenshots return to their automatic category, which is what the app has
     * always done on folder deletion. Offered alongside the destructive option
     * because "I no longer want this grouping" and "I no longer want these pictures"
     * are completely different intentions, and a single confirm button would force
     * the second on anyone who meant the first.
     */
    fun onDeleteFoldersOnly() {
        val ids = selectedFolderIds.value.toList()
        _folderDeletePrompt.value = null
        if (ids.isEmpty()) return

        pendingPermanentDelete?.takeIf { pending ->
            pending.folderIds.any { it in ids }
        }?.let { pending ->
            // A partial destructive operation may already have removed files. Do not
            // discard its exact retry ids by switching to folder-only deletion.
            _folderDeletePrompt.value = pending.prompt
            _folderDeletionFeedback.value =
                UiMessage.Text(R.string.find_folder_retry_required)
            return
        }

        viewModelScope.launch {
            runCatching { repository.deleteFolders(ids) }
            leaveDeletedFolders(ids)
            selectedFolderIds.value = emptySet()
        }
    }

    /**
     * Deletes the folders and permanently deletes everything inside them.
     *
     * Uses the permanent request rather than the bin used elsewhere, because the
     * stated intent is that these pictures stop existing, and binning them would
     * leave them in the gallery's recently-deleted for a month.
     *
     * The folder rows are removed only *after* the system confirms. Deleting them
     * first would mean a cancelled dialog had still destroyed the folders, leaving
     * their screenshots scattered back into categories with no way to tell what had
     * been grouped — a cancel that changed things.
     *
     * @param launch shows the system's own confirmation, which Android requires for
     *   deleting media this app did not create. Two prompts is unavoidable; ours
     *   exists because the system's cannot mention folders.
     */
    fun onDeleteFoldersAndScreenshots(launch: (IntentSender) -> Unit) {
        val folderIds = selectedFolderIds.value.toList()
        val requestedPrompt = _folderDeletePrompt.value
        _folderDeletePrompt.value = null
        if (folderIds.isEmpty()) return

        // A previous partial result retains the exact ids, including hidden rows.
        // Retrying it must not ask Android to delete already-deleted media again.
        val retry = pendingPermanentDelete
        if (retry != null && retry.folderIds.toSet() == folderIds.toSet()) {
            if (retry.restorationPending) {
                retryPendingFolderRestore()
            } else {
                finalizePendingFolderDeletion()
            }
            return
        }

        viewModelScope.launch {
            val screenshotIds = try {
                repository.screenshotIdsInFolders(folderIds)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                _folderDeletePrompt.value = requestedPrompt ?: FolderDeletePrompt(
                    folderCount = folderIds.size,
                    screenshotCount = 0,
                )
                _folderDeletionFeedback.value =
                    UiMessage.Text(R.string.find_folder_delete_failed)
                return@launch
            }
            val prompt = FolderDeletePrompt(
                folderCount = folderIds.size,
                screenshotCount = screenshotIds.size,
            )

            if (screenshotIds.isEmpty()) {
                try {
                    repository.deleteFolders(folderIds)
                    leaveDeletedFolders(folderIds)
                    selectedFolderIds.value = emptySet()
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Throwable) {
                    _folderDeletePrompt.value = prompt
                    _folderDeletionFeedback.value =
                        UiMessage.Text(R.string.find_folder_remove_failed)
                }
                return@launch
            }

            // Stage every row atomically before Android can remove a file. A cancel
            // restores this ordinary hidden state; a confirmation finalizes it.
            when (val preparation = deleter.stagePermanentDeletion(screenshotIds)) {
                is PermanentDeletionPreparation.ConfirmationRequired -> {
                    pendingPermanentDelete = PendingFolderDeletion(
                        folderIds = folderIds,
                        screenshotIds = preparation.rowIds,
                        prompt = prompt,
                        systemMediaDeletionConfirmed = false,
                    )
                    launch(preparation.intentSender)
                }

                is PermanentDeletionPreparation.NoConfirmationRequired -> {
                    pendingPermanentDelete = PendingFolderDeletion(
                        folderIds = folderIds,
                        screenshotIds = preparation.rowIds,
                        prompt = prompt,
                        systemMediaDeletionConfirmed = false,
                    )
                    finalizePendingFolderDeletion()
                }

                is PermanentDeletionPreparation.Unavailable -> {
                    if (preparation.reconciliationPending) {
                        try {
                            repository.reconcile()
                        } catch (error: CancellationException) {
                            throw error
                        } catch (_: Throwable) {
                            // Keep the unknown rows staged and hidden. A later retry
                            // or scheduled reconcile can resolve them safely.
                        }
                        pendingPermanentDelete = null
                        _folderDeletePrompt.value = prompt
                        _folderDeletionFeedback.value =
                            UiMessage.Text(R.string.find_folder_reconciliation_pending)
                    } else {
                        pendingPermanentDelete = if (preparation.restorationPending) {
                            PendingFolderDeletion(
                                folderIds = folderIds,
                                screenshotIds = preparation.rowIds,
                                prompt = prompt,
                                systemMediaDeletionConfirmed = false,
                                restorationPending = true,
                            )
                        } else {
                            null
                        }
                        _folderDeletePrompt.value = prompt
                        _folderDeletionFeedback.value = UiMessage.Text(
                            if (preparation.restorationPending) {
                                R.string.find_folder_restore_failed
                            } else {
                                R.string.find_folder_confirmation_unavailable
                            },
                        )
                    }
                }

                PermanentDeletionPreparation.NothingToDelete -> {
                    try {
                        repository.deleteFolders(folderIds)
                        leaveDeletedFolders(folderIds)
                        selectedFolderIds.value = emptySet()
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Throwable) {
                        _folderDeletePrompt.value = prompt
                        _folderDeletionFeedback.value =
                            UiMessage.Text(R.string.find_folder_remove_failed)
                    }
                }
            }
        }
    }

    fun onPermanentDeleteConfirmed() {
        val pending = pendingPermanentDelete ?: return
        pendingPermanentDelete = pending.copy(
            systemMediaDeletionConfirmed = true,
            restorationPending = false,
        )
        finalizePendingFolderDeletion()
    }

    private fun finalizePendingFolderDeletion() {
        val pending = pendingPermanentDelete ?: return
        _folderDeletePrompt.value = null

        viewModelScope.launch {
            when (
                val result = repository.finalizeFolderDeletion(
                    folderIds = pending.folderIds,
                    screenshotIds = pending.screenshotIds,
                )
            ) {
                is FolderPermanentDeletionResult.Completed -> {
                    pendingPermanentDelete = null
                    leaveDeletedFolders(pending.folderIds)
                    selectedFolderIds.value = emptySet()
                }

                is FolderPermanentDeletionResult.FinalizationFailed -> {
                    // Keep the folders, selection, and exact original ids. Hidden
                    // DB-after-file failures therefore remain directly retryable.
                    pendingPermanentDelete = pending
                    _folderDeletePrompt.value = pending.prompt
                    _folderDeletionFeedback.value = folderFinalizationFailureMessage(
                        outcome = result.outcome,
                        confirmedMediaDeletion = pending.systemMediaDeletionConfirmed,
                    )
                }

                is FolderPermanentDeletionResult.FolderRemovalFailed -> {
                    pendingPermanentDelete = pending
                    _folderDeletePrompt.value = pending.prompt
                    _folderDeletionFeedback.value =
                        UiMessage.Text(R.string.find_folder_remove_failed)
                }
            }
        }
    }

    internal fun folderFinalizationFailureMessage(
        outcome: PermanentDeletionOutcome,
        confirmedMediaDeletion: Boolean,
    ): UiMessage = when {
        confirmedMediaDeletion && outcome.hiddenForRetryCount > 0 ->
            UiMessage.Text(R.string.find_folder_index_finalize_failed)

        outcome.indexOnlyRemovedCount > 0 && outcome.permanentlyDeletedCount > 0 ->
            UiMessage.Plural(
                R.plurals.find_folder_partial_mixed_delete_failed,
                outcome.failedCount,
                listOf(
                    outcome.permanentlyDeletedCount,
                    outcome.indexOnlyRemovedCount,
                    outcome.failedCount,
                ),
            )

        outcome.indexOnlyRemovedCount > 0 -> UiMessage.Plural(
            R.plurals.find_folder_partial_remove_failed,
            outcome.failedCount,
            listOf(outcome.indexOnlyRemovedCount, outcome.failedCount),
        )

        outcome.permanentlyDeletedCount > 0 -> UiMessage.Plural(
            R.plurals.find_folder_partial_delete_failed,
            outcome.failedCount,
            listOf(outcome.permanentlyDeletedCount, outcome.failedCount),
        )

        else -> UiMessage.Text(R.string.find_folder_delete_failed)
    }

    fun onPermanentDeleteCancelled() {
        val pending = pendingPermanentDelete ?: return
        val restoration = pending.copy(restorationPending = true)
        pendingPermanentDelete = restoration
        restorePendingFolderDeletion(restoration, reopenAfterSuccess = false)
    }

    private fun retryPendingFolderRestore() {
        val pending = pendingPermanentDelete?.takeIf { it.restorationPending } ?: return
        restorePendingFolderDeletion(pending, reopenAfterSuccess = true)
    }

    private fun restorePendingFolderDeletion(
        pending: PendingFolderDeletion,
        reopenAfterSuccess: Boolean,
    ) {
        viewModelScope.launch {
            try {
                val restored = deleter.restoreCancelledConfirmation(pending.screenshotIds)
                if (restored == pending.screenshotIds.distinct().size) {
                    pendingPermanentDelete = null
                    _folderDeletePrompt.value = pending.prompt.takeIf { reopenAfterSuccess }
                    _folderDeletionFeedback.value = null
                } else {
                    pendingPermanentDelete = pending.copy(restorationPending = true)
                    _folderDeletePrompt.value = pending.prompt
                    _folderDeletionFeedback.value =
                        UiMessage.Text(R.string.find_folder_restore_failed)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                pendingPermanentDelete = pending.copy(restorationPending = true)
                _folderDeletePrompt.value = pending.prompt
                _folderDeletionFeedback.value =
                    UiMessage.Text(R.string.find_folder_restore_failed)
            }
        }
    }

    fun onFolderDeletionFeedbackShown() {
        _folderDeletionFeedback.value = null
    }

    /** Stops browsing a folder that has just ceased to exist. */
    private fun leaveDeletedFolders(deleted: List<Long>) {
        val current = selectedFilter.value
        if (current is ShelfFilter.InFolder && current.folderId in deleted) {
            selectedFilter.value = null
        }
    }

    /**
     * Creates an empty folder, with nothing to put in it yet.
     *
     * Folders could previously only be created while moving a screenshot, which meant
     * the only way to set up a filing scheme was to file something first. Someone who
     * knows they want "Bills" and "Warranties" before they start sorting had no way to
     * say so.
     */
    fun onCreateEmptyFolder(name: String, icon: FolderIcon) {
        viewModelScope.launch { runCatching { repository.createFolder(name, icon) } }
    }

    /**
     * A few screenshots to show on a browse card.
     *
     * A plain suspend function rather than another flow in the ui state: there is one
     * call per card that scrolls into view, and folding twenty of these into the state
     * would query every category on every count change whether visible or not.
     */
    suspend fun previewsFor(filter: ShelfFilter): List<Screenshot> =
        runCatching { repository.previews(filter, PREVIEW_COUNT) }.getOrDefault(emptyList())

    /** Recognised text for a result, used for the snippet and copy actions. */
    suspend fun textFor(id: Long): String? = repository.textFor(id)

    private companion object {
        const val DEBOUNCE_MILLIS = 200L

        /**
         * Previews per browse card.
         *
         * Enough to fill the strip past the edge of the screen, so it reads as "and
         * more" rather than as the complete contents of the folder.
         */
        const val PREVIEW_COUNT = 8
    }
}

internal sealed interface FindContentMode {
    data object Overview : FindContentMode

    data class ScopedBrowse(val scope: ShelfFilter) : FindContentMode

    data class Search(val spec: SearchSpec) : FindContentMode
}

/**
 * Chooses exactly one Find data source.
 *
 * A folder/category narrows either browsing or an actual search; it does not turn
 * browsing into a hidden structured search by itself. Punctuation-only input has no
 * searchable tokens and therefore behaves like blank input.
 */
internal fun findContentMode(
    rawText: String,
    scope: ShelfFilter?,
    filters: SearchFilterState,
): FindContentMode {
    val searchActive = SearchQuery.tokenize(rawText).isNotEmpty() || filters.isActive
    if (searchActive) {
        return FindContentMode.Search(
            SearchSpec(
                rawText = rawText,
                scope = scope,
                dateRange = filters.dateRange,
                hasLink = filters.hasLink,
                hasAmount = filters.hasAmount,
                hasCode = filters.hasCode,
            ),
        )
    }

    return if (scope == null) {
        FindContentMode.Overview
    } else {
        FindContentMode.ScopedBrowse(scope)
    }
}

data class SearchFilterState(
    val dateRange: SearchDateRange = SearchDateRange.ANY,
    val hasLink: Boolean = false,
    val hasAmount: Boolean = false,
    val hasCode: Boolean = false,
) {
    val activeCount: Int
        get() = listOf(
            dateRange != SearchDateRange.ANY,
            hasLink,
            hasAmount,
            hasCode,
        ).count { it }

    val isActive: Boolean
        get() = activeCount > 0
}

data class FindUiState(
    val folders: List<ShelfChip> = emptyList(),
    val categories: List<ShelfChip> = emptyList(),
    val selectedFilter: ShelfFilter? = null,
    val searchFilters: SearchFilterState = SearchFilterState(),
)
