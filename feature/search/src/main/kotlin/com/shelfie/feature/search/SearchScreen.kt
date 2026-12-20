package com.shelfie.feature.search

import android.content.ActivityNotFoundException
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import com.shelfie.core.designsystem.component.FolderCreateDialog
import com.shelfie.core.designsystem.component.MoveToFolderDialog
import com.shelfie.core.designsystem.component.SelectionBar
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material.icons.outlined.FolderOff
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import coil3.compose.AsyncImage
import com.shelfie.core.designsystem.action.ActionResult
import com.shelfie.core.designsystem.action.ScreenshotActionLauncher
import com.shelfie.core.designsystem.category.icon
import com.shelfie.core.designsystem.category.labelRes
import com.shelfie.core.designsystem.component.EmptyState
import com.shelfie.core.designsystem.component.HighlightedText
import com.shelfie.core.designsystem.component.ScreenshotTile
import com.shelfie.core.designsystem.component.ShelfChip
import com.shelfie.core.designsystem.component.resolve
import com.shelfie.core.media.ImageSharePreparation
import com.shelfie.core.model.IndexState
import com.shelfie.core.model.Screenshot
import com.shelfie.core.model.ScreenshotAction
import com.shelfie.core.model.SearchDateRange
import com.shelfie.core.model.SearchQuery
import com.shelfie.core.model.ShelfFilter
import kotlinx.coroutines.launch

/**
 * The Find tab: folders and categories to browse, plus search.
 *
 * The screen keeps browsing quiet by default. A selected folder/category opens its
 * browse grid, while typed text or date/entity filters switch to ranked results.
 * The selected browse scope remains active when that switch happens.
 */
@Composable
fun SearchScreen(
    onScreenshotClick: (Long) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: SearchViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val committedQuery by viewModel.query.collectAsStateWithLifecycle()
    val results = viewModel.results.collectAsLazyPagingItems()
    val browseItems = viewModel.browseItems.collectAsLazyPagingItems()
    val folders by viewModel.folders.collectAsStateWithLifecycle()

    /*
     * The field's own text is local state, and the ViewModel is told about it
     * rather than owning it.
     *
     * This matters: when a TextField's `value` comes back from a Flow, every
     * keystroke round-trips through the ViewModel and returns a frame later. The
     * IME and the composable then disagree about the buffer, and fast typing shows
     * up as reordered or silently dropped characters. Keeping the text local means
     * the field is always authoritative about what was typed.
     */
    var fieldText by remember { mutableStateOf(committedQuery) }
    var filtersExpanded by rememberSaveable { mutableStateOf(false) }

    val selectedIds by viewModel.selection.selection.collectAsStateWithLifecycle()
    val moveFolders by viewModel.selection.folders.collectAsStateWithLifecycle()
    val undoable by viewModel.selection.undoableDelete.collectAsStateWithLifecycle()
    val movedCount by viewModel.selection.lastMovedCount.collectAsStateWithLifecycle()

    var showMoveDialog by remember { mutableStateOf(false) }
    var showCreateFolder by remember { mutableStateOf(false) }
    var anyFiled by remember { mutableStateOf(false) }

    val selectedFolderIds by viewModel.folderSelection.collectAsStateWithLifecycle()
    val folderDeletePrompt by viewModel.folderDeletePrompt.collectAsStateWithLifecycle()
    val folderDeletionFeedback by
        viewModel.folderDeletionFeedback.collectAsStateWithLifecycle()

    // Separate from showCreateFolder, which creates a folder *and* moves a selection
    // into it. Sharing one flag would file whatever happened to be selected.
    var showCreateEmptyFolder by remember { mutableStateOf(false) }

    if (showCreateEmptyFolder) {
        FolderCreateDialog(
            onDismiss = { showCreateEmptyFolder = false },
            onCreate = { name, icon ->
                viewModel.onCreateEmptyFolder(name, icon)
                showCreateEmptyFolder = false
            },
        )
    }

    val context = LocalContext.current
    val resources = LocalResources.current
    val actionLauncher = remember(context) { ScreenshotActionLauncher(context) }
    val snackbarHostState = remember { SnackbarHostState() }
    val copiedLabel = stringResource(com.shelfie.core.designsystem.R.string.copied)
    val nothingToCopyLabel =
        stringResource(com.shelfie.core.designsystem.R.string.nothing_to_copy)
    val scope = rememberCoroutineScope()

    val resolvedFolderDeletionFeedback = folderDeletionFeedback?.resolve()
    LaunchedEffect(resolvedFolderDeletionFeedback) {
        resolvedFolderDeletionFeedback?.let { message ->
            snackbarHostState.showSnackbar(message)
            viewModel.onFolderDeletionFeedbackShown()
        }
    }

    val deleteLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            viewModel.selection.onDeleteConfirmed()
        } else {
            viewModel.selection.onDeleteCancelled()
        }
    }
    val undoLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult(),
    ) { }

    val folderDeleteLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            viewModel.onPermanentDeleteConfirmed()
        } else {
            viewModel.onPermanentDeleteCancelled()
        }
    }

    BackHandler(enabled = selectedIds.isNotEmpty(), onBack = viewModel.selection::clear)

    BackHandler(
        enabled = selectedFolderIds.isNotEmpty(),
        onBack = viewModel::clearFolderSelection,
    )

    // Both counts come from the same snapshot, taken before this existed, so the
    // sentence can never describe a selection other than the one being deleted.
    folderDeletePrompt?.let { prompt ->
        FolderDeleteDialog(
            folderCount = prompt.folderCount,
            screenshotCount = prompt.screenshotCount,
            onDismiss = viewModel::onFolderDeleteDismissed,
            onDeleteFoldersOnly = viewModel::onDeleteFoldersOnly,
            onDeleteEverything = {
                viewModel.onDeleteFoldersAndScreenshots { sender ->
                    folderDeleteLauncher.launch(IntentSenderRequest.Builder(sender).build())
                }
            },
        )
    }

    // Back leaves the folder you are browsing rather than the whole tab.
    //
    // Browsing into a folder is view-model state, not a navigation destination, so
    // the system back gesture used to fall straight through to the nav stack and
    // land on the shelf — losing the folder, the tab, and any idea of where you
    // were. Registered after the selection handler so that clearing a selection
    // still wins while one is active, since Compose offers the gesture to the most
    // recently registered enabled handler first.
    BackHandler(
        enabled = selectedIds.isEmpty() && state.selectedFilter != null,
        onBack = { viewModel.onFilterSelected(null) },
    )

    LaunchedEffect(showMoveDialog) {
        if (showMoveDialog) anyFiled = viewModel.selection.selectionHasFiledItems()
    }

    val undoLabel = stringResource(com.shelfie.core.designsystem.R.string.selection_undo)
    LaunchedEffect(undoable) {
        if (undoable.isEmpty()) return@LaunchedEffect
        val count = undoable.size
        val result = snackbarHostState.showSnackbar(
            message = resources.getQuantityString(
                com.shelfie.core.designsystem.R.plurals.selection_deleted,
                count,
                count,
            ),
            actionLabel = undoLabel,
            duration = SnackbarDuration.Long,
        )
        if (result == SnackbarResult.ActionPerformed) {
            viewModel.selection.undo { sender ->
                undoLauncher.launch(IntentSenderRequest.Builder(sender).build())
            }
        } else {
            viewModel.selection.onUndoDismissed()
        }
    }

    LaunchedEffect(movedCount) {
        if (movedCount == 0) return@LaunchedEffect
        snackbarHostState.showSnackbar(
            resources.getQuantityString(
                com.shelfie.core.designsystem.R.plurals.selection_moved,
                movedCount,
                movedCount,
            ),
        )
        viewModel.selection.onMoveMessageShown()
    }

    if (showMoveDialog) {
        MoveToFolderDialog(
            selectedCount = selectedIds.size,
            folders = moveFolders,
            showRemoveOption = anyFiled,
            onDismiss = { showMoveDialog = false },
            onMoveTo = { folderId ->
                viewModel.selection.moveTo(folderId)
                showMoveDialog = false
            },
            onMoveToCategory = { category ->
                viewModel.selection.moveToCategory(category)
                showMoveDialog = false
            },
            onCreateNew = {
                showMoveDialog = false
                showCreateFolder = true
            },
        )
    }

    if (showCreateFolder) {
        FolderCreateDialog(
            onDismiss = { showCreateFolder = false },
            onCreate = { name, icon ->
                viewModel.selection.createFolderAndMove(name, icon)
                showCreateFolder = false
            },
        )
    }

    val selected = state.selectedFilter
    val browsingFolder = (selected as? ShelfFilter.InFolder)
        ?.let { f -> folders.firstOrNull { it.id == f.folderId } }
    val browsingCategoryRes = (selected as? ShelfFilter.Category)?.category?.labelRes
    val browsingCategoryLabel = browsingCategoryRes?.let { stringResource(it) }
    val scopeLabel = browsingFolder?.name ?: browsingCategoryLabel

    // Opening a result drops the search field's focus, so the soft keyboard comes
    // down instead of staying up and covering the screenshot in the viewer.
    val focusManager = LocalFocusManager.current
    val openScreenshot: (Long) -> Unit = { id ->
        focusManager.clearFocus()
        onScreenshotClick(id)
    }
    val launchTileAction: (Screenshot, ScreenshotAction) -> Unit = { screenshot, action ->
        scope.launch {
            val result = performFindTileAction(
                screenshot = screenshot,
                action = action,
                loadText = viewModel::textFor,
                launch = { persistedAction, primaryValue, fullText ->
                    actionLauncher.launch(
                        action = persistedAction,
                        primaryValue = primaryValue,
                        fullText = fullText,
                    )
                },
            )
            result.messageOrNull(copiedLabel, nothingToCopyLabel)
                ?.let { snackbarHostState.showSnackbar(it) }
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
    Column(modifier = Modifier.fillMaxSize()) {
        OutlinedTextField(
            value = fieldText,
            onValueChange = { value ->
                fieldText = value
                viewModel.onQueryChange(value)
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            placeholder = { Text(stringResource(R.string.search_placeholder)) },
            leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
            trailingIcon = {
                Row {
                    val activeFilterCount = state.searchFilters.activeCount
                    val filterActionDescription = if (activeFilterCount > 0) {
                        pluralStringResource(
                            if (filtersExpanded) {
                                R.plurals.search_filters_hide_active
                            } else {
                                R.plurals.search_filters_show_active
                            },
                            activeFilterCount,
                            activeFilterCount,
                        )
                    } else {
                        stringResource(
                            if (filtersExpanded) {
                                R.string.search_filters_hide
                            } else {
                                R.string.search_filters_show
                            },
                        )
                    }
                    val filterStateDescription = stringResource(
                        if (filtersExpanded) {
                            R.string.search_filters_state_expanded
                        } else {
                            R.string.search_filters_state_collapsed
                        },
                    )
                    IconToggleButton(
                        checked = filtersExpanded,
                        onCheckedChange = { filtersExpanded = it },
                        modifier = Modifier.semantics {
                            contentDescription = filterActionDescription
                            stateDescription = filterStateDescription
                        },
                    ) {
                        BadgedBox(
                            badge = {
                                if (activeFilterCount > 0) {
                                    Badge { Text(activeFilterCount.toString()) }
                                }
                            },
                        ) {
                            Icon(
                                Icons.Outlined.FilterList,
                                contentDescription = null,
                                tint = if (state.searchFilters.isActive) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                    }
                    if (fieldText.isNotEmpty()) {
                        IconButton(
                            onClick = {
                                fieldText = ""
                                viewModel.onClear()
                            },
                        ) {
                            Icon(
                                Icons.Outlined.Close,
                                contentDescription = stringResource(R.string.search_clear),
                            )
                        }
                    }
                }
            },
            singleLine = true,
            shape = MaterialTheme.shapes.extraLarge,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        )

        if (filtersExpanded || selected != null) {
            SearchFilterBar(
                scopeLabel = if (selected != null) {
                    scopeLabel ?: stringResource(R.string.search_scope)
                } else {
                    null
                },
                filters = state.searchFilters,
                showFilterChoices = filtersExpanded,
                showClearAll = fieldText.isNotBlank() || selected != null ||
                    state.searchFilters.isActive,
                onClearScope = { viewModel.onFilterSelected(null) },
                onDateRangeSelected = viewModel::onDateRangeSelected,
                onHasLinkChanged = viewModel::onHasLinkChanged,
                onHasAmountChanged = viewModel::onHasAmountChanged,
                onHasCodeChanged = viewModel::onHasCodeChanged,
                onClearFilters = viewModel::onClearFilters,
                onClearAll = {
                    fieldText = ""
                    filtersExpanded = false
                    viewModel.onClearAll()
                },
            )
        }

        when (val contentMode = findContentMode(fieldText, selected, state.searchFilters)) {
            is FindContentMode.Search -> SearchResults(
                query = contentMode.spec.rawText,
                results = results,
                loadText = viewModel::textFor,
                onScreenshotClick = openScreenshot,
            )

            is FindContentMode.ScopedBrowse -> Column(modifier = Modifier.fillMaxSize()) {
                if (selectedIds.isNotEmpty()) {
                    // Replaces the folder header while selecting, so the same actions
                    // are available here as on the shelf.
                    SelectionBar(
                        count = selectedIds.size,
                        onClear = viewModel.selection::clear,
                        onShare = {
                            scope.launch {
                                when (val share = viewModel.selection.prepareImageShare()) {
                                    is ImageSharePreparation.Ready -> try {
                                        context.startActivity(share.chooserIntent)
                                        viewModel.selection.retainShareFailures(share.failures)
                                        if (share.failures.isNotEmpty()) {
                                            snackbarHostState.showSnackbar(
                                                resources.getQuantityString(
                                                    R.plurals.find_share_skipped,
                                                    share.failures.size,
                                                    share.failures.size,
                                                ),
                                            )
                                        }
                                    } catch (_: ActivityNotFoundException) {
                                        snackbarHostState.showSnackbar(
                                            resources.getString(R.string.find_share_failed),
                                        )
                                    } catch (_: SecurityException) {
                                        snackbarHostState.showSnackbar(
                                            resources.getString(R.string.find_share_failed),
                                        )
                                    }

                                    is ImageSharePreparation.NothingShareable ->
                                        snackbarHostState.showSnackbar(
                                            resources.getString(R.string.find_share_none),
                                        )
                                }
                            }
                        },
                        onMove = { showMoveDialog = true },
                        onDelete = {
                            viewModel.selection.delete { sender ->
                                deleteLauncher.launch(IntentSenderRequest.Builder(sender).build())
                            }
                        },
                    )
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 4.dp, end = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = { viewModel.onFilterSelected(null) }) {
                            Icon(
                                Icons.AutoMirrored.Outlined.ArrowBack,
                                contentDescription = stringResource(R.string.find_back),
                            )
                        }
                        Text(
                            text = browsingFolder?.name
                                ?: browsingCategoryLabel
                                ?: "",
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                if (browseItems.itemCount == 0) {
                    EmptyState(
                        icon = Icons.Outlined.Search,
                        title = stringResource(R.string.find_folder_empty_title),
                        description = stringResource(R.string.find_folder_empty_body),
                    )
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(FIND_GRID_COLUMNS),
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(
                            count = browseItems.itemCount,
                            key = browseItems.itemKey { it.id },
                        ) { index ->
                            browseItems[index]?.let { screenshot ->
                                ScreenshotTile(
                                    screenshot = screenshot,
                                    onClick = {
                                        if (selectedIds.isEmpty()) {
                                            onScreenshotClick(screenshot.id)
                                        } else {
                                            viewModel.selection.onToggle(screenshot.id)
                                        }
                                    },
                                    onAction = { action ->
                                        launchTileAction(screenshot, action)
                                    },
                                    folder = browsingFolder,
                                    onLongClick = {
                                        viewModel.selection.onLongPress(screenshot.id)
                                    },
                                    selected = screenshot.id in selectedIds,
                                    selectionActive = selectedIds.isNotEmpty(),
                                )
                            }
                        }
                    }
                }
            }

            FindContentMode.Overview -> Column(modifier = Modifier.fillMaxSize()) {
                if (selectedFolderIds.isNotEmpty()) {
                    FolderSelectionBar(
                        count = selectedFolderIds.size,
                        onClear = viewModel::clearFolderSelection,
                        onDelete = viewModel::onDeleteFoldersRequested,
                    )
                } else {
                    TextShortcutRow(
                        onPick = { keyword ->
                            fieldText = keyword
                            viewModel.onQueryChange(keyword)
                        },
                    )
                }
                BrowseList(
                    folders = state.folders,
                    categories = state.categories,
                    selectedFolderIds = selectedFolderIds,
                    loadPreviews = viewModel::previewsFor,
                    onSelect = viewModel::onFilterSelected,
                    onFolderLongPress = viewModel::onFolderLongPress,
                    onFolderToggle = viewModel::onFolderToggle,
                    onScreenshotClick = openScreenshot,
                    onCreateFolder = { showCreateEmptyFolder = true },
                )
            }
        }
    }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

/** Compact controls shown only while searching/scoped or after the filter affordance is used. */
@Composable
private fun SearchFilterBar(
    scopeLabel: String?,
    filters: SearchFilterState,
    showFilterChoices: Boolean,
    showClearAll: Boolean,
    onClearScope: () -> Unit,
    onDateRangeSelected: (SearchDateRange) -> Unit,
    onHasLinkChanged: (Boolean) -> Unit,
    onHasAmountChanged: (Boolean) -> Unit,
    onHasCodeChanged: (Boolean) -> Unit,
    onClearFilters: () -> Unit,
    onClearAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        scopeLabel?.let { label ->
            InputChip(
                selected = true,
                onClick = onClearScope,
                label = { Text(label, maxLines = 1) },
                trailingIcon = {
                    Icon(
                        Icons.Outlined.Close,
                        contentDescription = stringResource(R.string.search_scope_remove),
                        modifier = Modifier.size(18.dp),
                    )
                },
            )
        }

        if (showFilterChoices) {
            listOf(
                SearchDateRange.LAST_7_DAYS to R.string.search_date_7_days,
                SearchDateRange.LAST_30_DAYS to R.string.search_date_30_days,
                SearchDateRange.LAST_YEAR to R.string.search_date_year,
            ).forEach { (range, labelRes) ->
                FilterChip(
                    selected = filters.dateRange == range,
                    onClick = { onDateRangeSelected(range) },
                    label = { Text(stringResource(labelRes)) },
                )
            }

            FilterChip(
                selected = filters.hasLink,
                onClick = { onHasLinkChanged(!filters.hasLink) },
                label = { Text(stringResource(R.string.search_has_link)) },
            )
            FilterChip(
                selected = filters.hasAmount,
                onClick = { onHasAmountChanged(!filters.hasAmount) },
                label = { Text(stringResource(R.string.search_has_amount)) },
            )
            FilterChip(
                selected = filters.hasCode,
                onClick = { onHasCodeChanged(!filters.hasCode) },
                label = { Text(stringResource(R.string.search_has_code)) },
            )

            if (filters.isActive) {
                TextButton(onClick = onClearFilters) {
                    Text(stringResource(R.string.search_clear_filters))
                }
            }
        }
        if (showClearAll) {
            TextButton(onClick = onClearAll) {
                Text(stringResource(R.string.search_clear_all))
            }
        }
    }
}

/**
 * Shortcuts for visible brand names in stored OCR text.
 *
 * These do not claim which app produced a screenshot. Each chip only types the
 * displayed brand keyword into ordinary full-text search.
 */
@Composable
private fun TextShortcutRow(onPick: (String) -> Unit, modifier: Modifier = Modifier) {
    val shortcuts = listOf(
        stringResource(R.string.find_text_shortcut_whatsapp) to "whatsapp",
        stringResource(R.string.find_text_shortcut_instagram) to "instagram",
        stringResource(R.string.find_text_shortcut_facebook) to "facebook",
        stringResource(R.string.find_text_shortcut_reddit) to "reddit",
        stringResource(R.string.find_text_shortcut_telegram) to "telegram",
        stringResource(R.string.find_text_shortcut_snapchat) to "snapchat",
        stringResource(R.string.find_text_shortcut_youtube) to "youtube",
        stringResource(R.string.find_text_shortcut_x_twitter) to "twitter",
    )

    Column(modifier = modifier) {
        SectionLabel(stringResource(R.string.find_section_text_shortcuts))
        Row(
            modifier = Modifier
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            shortcuts.forEach { (label, keyword) ->
                SuggestionChip(
                    onClick = { onPick(keyword) },
                    label = { Text(label) },
                )
            }
        }
    }
}

/** Folders first, then automatic categories. */
@Composable
private fun BrowseList(
    folders: List<ShelfChip>,
    categories: List<ShelfChip>,
    selectedFolderIds: Set<Long>,
    loadPreviews: suspend (ShelfFilter) -> List<Screenshot>,
    onSelect: (ShelfFilter) -> Unit,
    onFolderLongPress: (Long) -> Unit,
    onFolderToggle: (Long) -> Unit,
    onScreenshotClick: (Long) -> Unit,
    onCreateFolder: () -> Unit,
) {

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Header and the create action are outside the isNotEmpty check, so someone
        // with no folders yet can still make their first one — previously the only
        // route to a folder was through moving a screenshot into it.
        item(key = "folders-header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SectionLabel(
                    text = stringResource(R.string.find_section_folders),
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onCreateFolder) {
                    Icon(Icons.Outlined.CreateNewFolder, contentDescription = null)
                    Text("  " + stringResource(R.string.find_new_folder))
                }
            }
        }

        if (folders.isEmpty()) {
            item(key = "folders-empty") {
                Text(
                    text = stringResource(R.string.find_no_folders),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        } else {
            itemsIndexed(items = folders, key = { _, chip -> chip.key }) { index, chip ->
                val folderId = chip.folder?.id
                BrowseCard(
                    chip = chip,
                    tintIndex = index,
                    selected = folderId != null && folderId in selectedFolderIds,
                    loadPreviews = loadPreviews,
                    onClick = {
                        // While a selection is active a tap adjusts it instead of
                        // opening, which is how selection already behaves for
                        // screenshots — opening a folder mid-selection would abandon
                        // the selection with no way to tell it had happened.
                        if (selectedFolderIds.isNotEmpty() && folderId != null) {
                            onFolderToggle(folderId)
                        } else {
                            onSelect(chip.filter)
                        }
                    },
                    onLongClick = folderId?.let { id -> { onFolderLongPress(id) } },
                    onScreenshotClick = onScreenshotClick,
                )
            }
        }

        if (categories.isNotEmpty()) {
            item(key = "categories-header") {
                SectionLabel(stringResource(R.string.find_section_categories))
            }
            itemsIndexed(items = categories, key = { _, chip -> chip.key }) { index, chip ->
                // Automatic categories are not selectable: they are not user-created,
                // there is nothing to delete, and an empty one reappears the moment
                // something is classified into it.
                //
                // The tint index continues past the folders so a folder and the
                // category directly below it are never given the same colour.
                BrowseCard(
                    chip = chip,
                    tintIndex = folders.size + index,
                    selected = false,
                    loadPreviews = loadPreviews,
                    onClick = { onSelect(chip.filter) },
                    onLongClick = null,
                    onScreenshotClick = onScreenshotClick,
                )
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier.padding(start = 4.dp, top = 8.dp),
    )
}

/**
 * A folder or category as a card, with a strip of what is inside it.
 *
 * Replaces a plain list row, which showed a name, an icon and a number and left the
 * user to remember what "Payments" contained. A card that shows its newest few
 * screenshots is recognisable at a glance — the whole point of the app is that people
 * remember what a screenshot *looked* like, not what it was filed under.
 *
 * Each card is tinted, cycling through the theme's accent roles by position. Colour
 * carries no meaning here; it exists so the eye can tell one card from the next while
 * scrolling, which a column of identical grey cards does not allow.
 */
@Composable
private fun BrowseCard(
    chip: ShelfChip,
    tintIndex: Int,
    selected: Boolean,
    loadPreviews: suspend (ShelfFilter) -> List<Screenshot>,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    onScreenshotClick: (Long) -> Unit,
) {
    val label = chip.folder?.name ?: chip.category?.let { stringResource(it.labelRes) } ?: return
    val leading = chip.folder?.icon?.icon ?: chip.category?.icon

    val scheme = MaterialTheme.colorScheme
    val accent = when (tintIndex % 3) {
        0 -> scheme.primary
        1 -> scheme.secondary
        else -> scheme.tertiary
    }

    // Blended towards the surface rather than used raw. The reference designs are
    // pastel on white; the same idea in a dark scheme means a slight wash of colour
    // over the card surface, not a saturated block that the title has to fight.
    val container = if (selected) {
        scheme.primaryContainer
    } else {
        lerp(scheme.surfaceContainer, accent, CARD_TINT_STRENGTH)
    }

    /*
     * Previews are loaded when the card first composes and kept keyed to the filter.
     *
     * produceState rather than a flow on the view model: there is one of these per
     * visible card, the query is a bounded lookup, and tying it to the composition
     * means a card scrolled out of view stops mattering. The count comes from the
     * observed counts flow as before, so it stays live even though the strip does not.
     */
    val previews by produceState(initialValue = emptyList(), chip.key) {
        value = runCatching { loadPreviews(chip.filter) }.getOrDefault(emptyList())
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            // combinedClickable rather than Card(onClick), which has no long-press
            // parameter at all.
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = container),
    ) {
        Column(
            modifier = Modifier.padding(vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                leading?.let {
                    Icon(imageVector = it, contentDescription = null, tint = accent)
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = pluralStringResource(
                            com.shelfie.core.designsystem.R.plurals.folder_item_count,
                            chip.count,
                            chip.count,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (selected) {
                    Icon(
                        imageVector = Icons.Outlined.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }

            // Absent rather than an empty box while loading or when a folder holds
            // nothing: a strip of grey placeholders on every card would be more
            // noticeable than the previews themselves.
            if (previews.isNotEmpty()) {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(items = previews, key = { it.id }) { screenshot ->
                        PreviewThumb(
                            screenshot = screenshot,
                            // Tapping a preview opens that screenshot directly. While
                            // folders are being selected it must not, or a tap aimed
                            // at the card would leave the selection.
                            onClick = if (onLongClick != null && selected) {
                                null
                            } else {
                                { onScreenshotClick(screenshot.id) }
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PreviewThumb(screenshot: Screenshot, onClick: (() -> Unit)?) {
    val shape = MaterialTheme.shapes.medium

    AsyncImage(
        model = screenshot.displayUri,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = Modifier
            .size(width = PREVIEW_WIDTH, height = PREVIEW_HEIGHT)
            .clip(shape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
    )
}

/**
 * Header shown while folders are selected.
 *
 * Mirrors the screenshot [SelectionBar] rather than reusing it: that one offers Move,
 * which is meaningless for a folder, and passing it a disabled action would leave a
 * dead button on screen.
 */
@Composable
private fun FolderSelectionBar(
    count: Int,
    onClear: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 4.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onClear) {
            Icon(
                imageVector = Icons.Outlined.Close,
                contentDescription = stringResource(R.string.find_folder_selection_clear),
            )
        }
        Text(
            text = pluralStringResource(R.plurals.find_folder_selection_count, count, count),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.weight(1f),
        )
        IconButton(onClick = onDelete) {
            Icon(
                imageVector = Icons.Outlined.Delete,
                contentDescription = stringResource(R.string.find_folder_delete),
                tint = MaterialTheme.colorScheme.error,
            )
        }
    }
}

/**
 * Confirmation for deleting folders, with the two intentions separated.
 *
 * "Delete the folder" and "delete the pictures in it" are different decisions, and
 * the old ✕ silently chose the first while looking like it might mean the second.
 * Both are offered explicitly, with the counts stated, and the destructive one is
 * the only one coloured as destructive.
 *
 * Android will show its own confirmation after this one for the permanent option. It
 * has to: the app did not create these files. Ours still earns its place, because the
 * system dialog can only talk about a number of images and cannot mention folders at
 * all.
 */
@Composable
private fun FolderDeleteDialog(
    folderCount: Int,
    screenshotCount: Int,
    onDismiss: () -> Unit,
    onDeleteFoldersOnly: () -> Unit,
    onDeleteEverything: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(pluralStringResource(R.plurals.find_folder_delete_title, folderCount, folderCount))
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    if (screenshotCount == 0) {
                        stringResource(R.string.find_folder_delete_body_empty)
                    } else {
                        pluralStringResource(
                            R.plurals.find_folder_delete_body,
                            screenshotCount,
                            screenshotCount,
                        )
                    },
                )

                Spacer(Modifier.size(8.dp))

                /*
                 * The two choices are rows in the body, not buttons.
                 *
                 * A dialog's button area lays its buttons out in a single row and is
                 * built for one or two short ones. Three actions, one of them a
                 * five-word sentence, overflowed it — the buttons stacked, and Cancel
                 * was pushed outside the dialog's own bounds and clipped.
                 *
                 * Full-width rows also make the choice easier to read: the two
                 * outcomes sit one above the other in the same shape, so they can be
                 * compared, rather than being scattered across a row where position
                 * implies a priority that does not exist.
                 */
                ChoiceRow(
                    icon = Icons.Outlined.Delete,
                    label = if (screenshotCount == 0) {
                        stringResource(R.string.find_folder_delete_confirm_empty)
                    } else {
                        stringResource(R.string.find_folder_delete_confirm_all)
                    },
                    tint = MaterialTheme.colorScheme.error,
                    onClick = onDeleteEverything,
                )

                // Only worth offering when there is something to keep.
                if (screenshotCount > 0) {
                    ChoiceRow(
                        icon = Icons.Outlined.FolderOff,
                        label = stringResource(R.string.find_folder_delete_keep),
                        tint = MaterialTheme.colorScheme.onSurface,
                        onClick = onDeleteFoldersOnly,
                    )
                }
            }
        },
        // Cancel is the only thing left in the button area, so it always fits, and
        // the dialog has exactly one way out that is not destructive.
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.find_folder_delete_cancel))
            }
        },
    )
}

/** One full-width choice inside a dialog body. */
@Composable
private fun ChoiceRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    tint: androidx.compose.ui.graphics.Color,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Icon(imageVector = icon, contentDescription = null, tint = tint)
            Text(text = label, color = tint, style = MaterialTheme.typography.bodyLarge)
        }
    }
}

@Composable
private fun SearchResults(
    query: String,
    results: androidx.paging.compose.LazyPagingItems<Screenshot>,
    loadText: suspend (Long) -> String?,
    onScreenshotClick: (Long) -> Unit,
) {
    if (results.itemCount == 0) {
        EmptyState(
            icon = Icons.Outlined.Search,
            title = if (query.isBlank()) {
                stringResource(R.string.search_filtered_no_results_title)
            } else {
                stringResource(R.string.search_no_results_title, query)
            },
            description = stringResource(R.string.search_no_results_body),
        )
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(
            count = results.itemCount,
            key = results.itemKey { it.id },
        ) { index ->
            results[index]?.let { screenshot ->
                SearchResultRow(
                    screenshot = screenshot,
                    query = query,
                    loadText = { loadText(screenshot.id) },
                    onClick = { onScreenshotClick(screenshot.id) },
                )
            }
        }
    }
}

internal data class SearchResultTextKey(
    val screenshotId: Long,
    val indexedAt: Long?,
    val indexState: IndexState,
)

/** Changes whenever a row can have gained or replaced recognised text. */
internal fun searchResultTextKey(screenshot: Screenshot): SearchResultTextKey =
    SearchResultTextKey(
        screenshotId = screenshot.id,
        indexedAt = screenshot.indexedAt,
        indexState = screenshot.indexState,
    )

@Composable
private fun SearchResultRow(
    screenshot: Screenshot,
    query: String,
    loadText: suspend () -> String?,
    onClick: () -> Unit,
) {
    // Text is fetched per visible row rather than joined into the paged query, so
    // scrolling never drags kilobytes of OCR text per item into memory. The key also
    // carries indexing revision state: a date-only result can remain the same row
    // while Paging invalidation reports that OCR has just finished.
    val textKey = searchResultTextKey(screenshot)
    val text by produceState<String?>(initialValue = null, textKey) {
        value = null
        value = loadText()
    }

    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
        ),
    ) {
        Row(
            modifier = Modifier.padding(10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AsyncImage(
                model = screenshot.displayUri,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(width = 56.dp, height = 84.dp),
            )

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = screenshot.category.icon,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = stringResource(screenshot.category.labelRes),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                screenshot.primaryValue?.let { value ->
                    Text(
                        text = value,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                    )
                }

                // Highlighting the matched words is what proves the index works,
                // rather than leaving the user to guess why this row appeared.
                val snippet = text?.let { SearchQuery.snippet(it, query) }
                if (snippet != null) {
                    HighlightedText(
                        text = snippet,
                        query = query,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

internal suspend fun performFindTileAction(
    screenshot: Screenshot,
    action: ScreenshotAction,
    loadText: suspend (Long) -> String?,
    launch: (ScreenshotAction, String?, String?) -> ActionResult,
): ActionResult = launch(action, screenshot.primaryValue, loadText(screenshot.id))

private fun ActionResult.messageOrNull(
    copiedLabel: String,
    nothingToCopy: String,
): String? = when (this) {
    is ActionResult.Failed -> message
    is ActionResult.Copied -> if (showConfirmation) copiedLabel else null
    ActionResult.NothingToDo -> nothingToCopy
    ActionResult.Launched -> null
}

private const val FIND_GRID_COLUMNS = 2

/**
 * How far each card's tint is pushed from the surface towards its accent.
 *
 * Low on purpose. These are backgrounds for a title and a row of images, and anything
 * stronger stops being a tint and starts competing with the screenshots, which are
 * the content the card exists to show.
 */
private const val CARD_TINT_STRENGTH = 0.14f

/** Preview thumbnail size. Portrait, because phone screenshots are. */
private val PREVIEW_WIDTH = 72.dp
private val PREVIEW_HEIGHT = 104.dp
