package com.shelfie.feature.shelf

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.insertSeparators
import androidx.paging.map
import com.shelfie.core.database.dao.IndexStateCount
import com.shelfie.core.datastore.ShelfiePreferences
import com.shelfie.core.media.ImmediateIndexer
import com.shelfie.core.media.PickerImporter
import android.app.Activity
import com.shelfie.core.billing.BillingState
import com.shelfie.core.billing.PurchaseResult
import com.shelfie.core.billing.ShelfieBilling
import com.shelfie.core.media.IndexingQuota
import com.shelfie.core.media.QuotaState
import com.shelfie.core.media.RescanResult
import com.shelfie.core.media.ScreenshotDeleter
import com.shelfie.core.media.ScreenshotImageSharer
import com.shelfie.core.media.ScreenshotRepository
import com.shelfie.core.media.ScreenshotSelection
import com.shelfie.core.model.Folder
import kotlinx.coroutines.FlowPreview
import com.shelfie.core.model.IndexProgress
import com.shelfie.core.model.IndexState
import com.shelfie.core.model.MediaAccess
import com.shelfie.core.model.Screenshot
import com.shelfie.core.model.ShelfFilter
import com.shelfie.core.model.ShelfSortOrder
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Progress is sampled, not debounced, before it reaches the UI.
 *
 * The three counts behind a progress update land independently, so feeding them
 * straight through made the "Reading…" strip flap and jump the layout. Debounce
 * fixed the flap but introduced a worse bug: while indexing churned the counts faster
 * than the debounce window, the debounced flow never emitted, so the whole combined
 * UI state stayed stuck on its initial value — which rendered the Limited Mode banner
 * and the empty state — for as long as indexing stayed busy. Sampling emits the
 * latest value at a steady cadence regardless of how fast the counts change, so the
 * strip is smooth and the state never stalls.
 */
private const val PROGRESS_SAMPLE_MS = 400L

@HiltViewModel
class ShelfViewModel @Inject constructor(
    private val repository: ScreenshotRepository,
    private val pickerImporter: PickerImporter,
    private val immediateIndexer: ImmediateIndexer,
    private val preferences: ShelfiePreferences,
    private val quota: IndexingQuota,
    private val billing: ShelfieBilling,
    private val deleter: ScreenshotDeleter,
    private val imageSharer: ScreenshotImageSharer,
) : ViewModel() {

    private val statusDismissed = MutableStateFlow(false)
    private val isImporting = MutableStateFlow(false)
    private val isRefreshing = MutableStateFlow(false)
    private val refreshResult = MutableStateFlow<RescanResult?>(null)

    /**
     * Access is re-read on every refresh rather than cached.
     *
     * Permissions can be revoked while the app is running, and a stale "granted"
     * value turns straight into a SecurityException.
     */
    private val accessRefresh = MutableStateFlow(0)

    /**
     * Sort order comes from disk, not from memory.
     *
     * `stateIn` with an eager default matters here: `items` reads this inside
     * `flatMapLatest`, and DataStore's first emission is asynchronous, so without a
     * synchronous starting value the grid would briefly have no paging source at
     * all and render as empty on every cold start.
     */
    private val sortOrder: StateFlow<ShelfSortOrder> = preferences.shelfSortOrder
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = ShelfSortOrder.Default,
        )

    /**
     * Folders, kept as a map so a tile can resolve its folder without a SQL join.
     *
     * There are only ever a handful, so this is cheaper than widening the paging
     * query and changing the row type.
     */
    private val foldersById: StateFlow<Map<Long, Folder>> = repository.observeFolders()
        .map { folders -> folders.associateBy { it.id } }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = emptyMap(),
        )

    /**
     * Media access, resolved eagerly and kept correct.
     *
     * Its own flow rather than a value read inside the main combine: when the combine
     * was stalled (see [PROGRESS_SAMPLE_MS]) the access it carried was stuck at the
     * initial default of DENIED, which flashed the Limited Mode banner on a
     * full-access user. The initial value is the real, synchronous access, so it is
     * correct from the very first frame, and it re-reads whenever [accessRefresh]
     * bumps on resume.
     */
    private val access: StateFlow<MediaAccess> = accessRefresh
        .map { repository.currentAccess() }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = repository.currentAccess(),
        )

    /** Progress plus whether it has loaded at least once, so the empty state is not
     *  shown off the pre-load default of "nothing". */
    private data class ProgressSnapshot(val progress: IndexProgress, val loaded: Boolean)

    @OptIn(FlowPreview::class)
    private val progressState: StateFlow<ProgressSnapshot> =
        repository.observeProgress()
            .sample(PROGRESS_SAMPLE_MS)
            .map { ProgressSnapshot(it, loaded = true) }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000),
                initialValue = ProgressSnapshot(IndexProgress.Complete, loaded = false),
            )

    private data class FlagsSnapshot(
        val dismissed: Boolean,
        val importing: Boolean,
        val refreshing: Boolean,
        val refreshResult: RescanResult?,
        val pickedCount: Int,
    )

    private data class DiagnosticsSnapshot(
        val stateCounts: List<IndexStateCount>,
        val lastError: String?,
        val sortOrder: ShelfSortOrder,
    )

    val uiState: StateFlow<ShelfUiState> = combine(
        progressState,
        access,
        combine(
            statusDismissed,
            isImporting,
            isRefreshing,
            refreshResult,
            repository.observePickedCount(),
        ) { dismissed, importing, refreshing, result, picked ->
            FlagsSnapshot(dismissed, importing, refreshing, result, picked)
        },
        combine(
            repository.observeStateCounts(),
            repository.observeLastError(),
            sortOrder,
        ) { counts, error, sort -> DiagnosticsSnapshot(counts, error, sort) },
    ) { progress, mediaAccess, flags, diagnostics ->
        ShelfUiState(
            progress = progress.progress,
            progressLoaded = progress.loaded,
            sortOrder = diagnostics.sortOrder,
            statusDismissed = flags.dismissed,
            isImporting = flags.importing,
            isRefreshing = flags.refreshing,
            refreshResult = flags.refreshResult,
            pickedCount = flags.pickedCount,
            access = mediaAccess,
            stateCounts = diagnostics.stateCounts,
            lastError = diagnostics.lastError,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        // Seed with the real access so the very first frame never flashes Limited
        // Mode, and progressLoaded=false so it never flashes the empty state.
        initialValue = ShelfUiState(access = repository.currentAccess()),
    )

    /**
     * The paged feed, with date headers inserted.
     *
     * `insertSeparators` runs over the paged stream, so grouping never requires
     * loading the whole library. `cachedIn` keeps the list alive across
     * configuration changes so rotating does not restart paging.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val items: Flow<PagingData<ShelfListItem>> =
        sortOrder
            .flatMapLatest { sort ->
                // Always everything. Filtering by folder or category is the Find
                // tab's job now, so the shelf stays a single honest chronology.
                repository.pagedShelf(ShelfFilter.All, sort)
                    .map { paging -> paging.map<Screenshot, ShelfListItem> { ShelfListItem.Item(it) } }
                    .map { paging ->
                        // Date headers only make sense in date order. Under a size
                        // sort the list crosses days constantly, which would put a
                        // header above almost every tile — and repeat a day's
                        // header, producing duplicate Paging keys and a crash.
                        if (!sort.groupsByDate) {
                            paging
                        } else {
                            paging.insertSeparators { before, after ->
                                val beforeDate = (before as? ShelfListItem.Item)?.screenshot?.dateAdded
                                val afterDate = (after as? ShelfListItem.Item)?.screenshot?.dateAdded

                                if (ShelfDateFormatter.needsHeaderBetween(beforeDate, afterDate)) {
                                    ShelfListItem.DateHeader(ShelfDateFormatter.label(afterDate!!))
                                } else {
                                    null
                                }
                            }
                        }
                    }
            }
            .cachedIn(viewModelScope)

    init {
        // Seed the foreground fast path now; later resumes run a bounded catch-up.
        viewModelScope.launch {
            immediateIndexer.warmUp(viewModelScope).join()
        }
    }

    /** Called when the screen resumes, to pick up permission changes made in Settings. */
    fun onResumed() {
        accessRefresh.update { it + 1 }
        immediateIndexer.warmUp(viewModelScope)
    }

    /** Requeues everything that failed and kicks the pipeline again. */
    fun onRetryIndexing() {
        viewModelScope.launch {
            runCatching { repository.requeueFailed() }
            immediateIndexer.retry(viewModelScope)
        }
    }

    fun onSortSelected(order: ShelfSortOrder) {
        viewModelScope.launch { preferences.setShelfSortOrder(order) }
    }

    /**
     * Manual rescan.
     *
     * Reports the outcome rather than just spinning, because "I pressed refresh and
     * nothing visibly happened" is indistinguishable from "refresh is broken" — and
     * that ambiguity is what made the missing-screenshots bug so hard to pin down.
     */
    fun onRefresh() {
        if (isRefreshing.value) return

        isRefreshing.value = true
        viewModelScope.launch {
            val result = immediateIndexer.refreshNow()
            isRefreshing.value = false
            refreshResult.value = result
        }
    }

    fun onRefreshMessageShown() {
        refreshResult.value = null
    }

    /**
     * Starts the purchase. Requires an Activity because Play's billing flow does.
     *
     * On success the held-back screenshots are released and re-indexed, so they
     * become searchable straight away.
     */
    fun onUnlockRequested(activity: Activity) {
        viewModelScope.launch {
            val result = runCatching { billing.purchase(activity) }.getOrNull()

            if (result is PurchaseResult.Success || result is PurchaseResult.AlreadyOwned) {
                runCatching { quota.releaseAll() }
                immediateIndexer.retry(viewModelScope)
            }
        }
    }

    fun onStatusDismissed() {
        statusDismissed.update { true }
    }

    /** Limited Mode: index newly hand-picked screenshots. */
    fun onImagesPicked(uris: List<Uri>) {
        if (uris.isEmpty()) return

        isImporting.value = true
        viewModelScope.launch {
            pickerImporter.import(uris)
            isImporting.value = false
        }
    }

    // onRecategorise lived here and had no callers. Re-categorising is done from the
    // screenshot itself (the viewer's Move button) or in bulk through [selection], both
    // of which go straight to the repository.

    /**
     * Localised price from Play, or null until it answers.
     *
     * Never hardcoded, so it is correct in every currency and stays correct if the
     * price is ever changed in Play Console without an app update.
     */
    val formattedPrice: StateFlow<String?> = billing.billingState
        .map { (it as? BillingState.Available)?.formattedPrice }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * Free-tier state, driving the persistent upgrade banner on the shelf.
     *
     * Emits whether the user is unlimited and how many screenshots are held back;
     * the banner shows only when there is something concrete to unlock.
     */
    val quotaState: StateFlow<QuotaState> =
        quota.state.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), QuotaState())

    /**
     * Multi-select, move and delete.
     *
     * Delegated to the shared controller so the shelf and the Find tab cannot drift
     * apart — which they had, leaving selection working on one screen and absent on
     * the other.
     */
    val selection = ScreenshotSelection(repository, deleter, imageSharer, viewModelScope)

    /** Resolves the folder badge for a tile, if the screenshot is filed. */
    fun folderFor(screenshot: Screenshot): Folder? =
        screenshot.folderId?.let { foldersById.value[it] }

    /** Values the action layer needs, fetched lazily rather than held per tile. */
    suspend fun actionContext(screenshotId: Long): ActionContext =
        ActionContext(fullText = repository.textFor(screenshotId))
}

data class ActionContext(val fullText: String?)

data class ShelfUiState(
    val progress: IndexProgress = IndexProgress.Complete,
    /** Whether [progress] reflects a real reading rather than the pre-load default.
     *  The empty and Limited-Mode-empty states key off this so they never flash
     *  before the first progress emission arrives. */
    val progressLoaded: Boolean = false,
    val sortOrder: ShelfSortOrder = ShelfSortOrder.Default,
    val statusDismissed: Boolean = false,
    val isImporting: Boolean = false,
    val isRefreshing: Boolean = false,
    val refreshResult: RescanResult? = null,
    val pickedCount: Int = 0,
    val access: MediaAccess = MediaAccess.DENIED,
    val stateCounts: List<IndexStateCount> = emptyList(),
    val lastError: String? = null,
) {
    val isIndexing: Boolean get() = !progress.isComplete

    /**
     * True when screenshots were found but none could be read.
     *
     * The distinction that matters: plenty of rows exist, yet zero reached the
     * indexed state and nothing is still queued as in-progress.
     */
    val hasIndexingProblem: Boolean
        // Only once indexing has actually settled: mid-run, before any row has reached
        // INDEXED, an early FAILED/SKIPPED would otherwise flash "couldn't read your
        // screenshots" and then vanish as the rest came in.
        get() = progress.isComplete &&
            progress.total > 0 &&
            progress.indexed == 0 &&
            stateCounts.any { it.state == IndexState.FAILED || it.state == IndexState.SKIPPED }

    /** Compact, screenshot-friendly state breakdown. */
    val stateSummary: String
        get() = stateCounts.joinToString("  ") { "${it.state.name}=${it.count}" }

    val showStatusStrip: Boolean get() = isIndexing && !statusDismissed

    /**
     * True when the shelf is genuinely empty rather than merely still indexing or
     * not yet loaded.
     *
     * Gated on [progressLoaded]: before the first progress emission the count reads
     * as zero, and without this guard the empty state (or the Limited-Mode "pick a
     * few" state) flashed on every tab switch while the real state was still
     * arriving.
     */
    val isEmpty: Boolean get() = progressLoaded && progress.total == 0 && !isIndexing
}
