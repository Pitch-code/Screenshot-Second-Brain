package com.shelfie.feature.shelf

import android.content.ActivityNotFoundException
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.automirrored.outlined.DriveFileMove
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.shelfie.feature.shelf.R
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import com.shelfie.core.designsystem.action.ActionResult
import com.shelfie.core.designsystem.action.ScreenshotActionLauncher
import com.shelfie.core.designsystem.component.EmptyState
import com.shelfie.core.designsystem.component.FolderCreateDialog
import com.shelfie.core.designsystem.component.MoveToFolderDialog
import com.shelfie.core.designsystem.component.SelectionBar
import com.shelfie.core.designsystem.component.IndexProblemCard
import com.shelfie.core.designsystem.component.IndexStatusStrip
import com.shelfie.core.designsystem.component.LimitedModeBanner
import com.shelfie.core.designsystem.component.ScreenshotTile
import com.shelfie.core.designsystem.component.SortMenuButton
import com.shelfie.core.media.ImageSharePreparation
import com.shelfie.core.media.RescanResult
import com.shelfie.core.model.Folder
import com.shelfie.core.model.Screenshot
import com.shelfie.core.model.ScreenshotAction
import com.shelfie.core.model.ShelfSortOrder
import kotlinx.coroutines.launch

@Composable
fun ShelfScreen(
    onScreenshotClick: (Long) -> Unit,
    onOpenSearch: () -> Unit = {},
    modifier: Modifier = Modifier,
    viewModel: ShelfViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val items = viewModel.items.collectAsLazyPagingItems()

    // Re-check access on resume, so granting or revoking it in system Settings is
    // reflected without needing a restart.
    LifecycleResumeEffect(Unit) {
        viewModel.onResumed()
        onPauseOrDispose { }
    }

    val context = LocalContext.current
    val launcher = remember(context) { ScreenshotActionLauncher(context) }
    val snackbarHostState = remember { SnackbarHostState() }
    val copiedLabel = stringResource(com.shelfie.core.designsystem.R.string.copied)
    val nothingToCopyLabel =
        stringResource(com.shelfie.core.designsystem.R.string.nothing_to_copy)
    val shareFailedMessage = stringResource(R.string.shelf_share_failed)
    val shareNoneMessage = stringResource(R.string.shelf_share_none)
    val scope = rememberCoroutineScope()

    val pickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(MAX_PICK),
    ) { uris -> viewModel.onImagesPicked(uris) }

    // A refresh that reports nothing is indistinguishable from a broken one, so
    // the outcome is always announced — including "no new screenshots".
    val rescanFoundNone = stringResource(R.string.shelf_refresh_none)
    val rescanNoAccess = stringResource(R.string.shelf_refresh_no_access)
    val refreshResult = state.refreshResult
    LaunchedEffect(refreshResult) {
        val message = when (refreshResult) {
            null -> null
            is RescanResult.NoAccess -> rescanNoAccess
            is RescanResult.Failed -> refreshResult.reason
            is RescanResult.Completed -> {
                // Removals are reported as prominently as additions. A user who has
                // just deleted screenshots from their gallery and pressed refresh is
                // asking about removals specifically, and "no new screenshots" would
                // read as a failure.
                val added = refreshResult.added
                val removed = refreshResult.removed
                val parts = buildList {
                    if (added > 0) {
                        add(
                            context.resources.getQuantityString(
                                R.plurals.shelf_refresh_found,
                                added,
                                added,
                            ),
                        )
                    }
                    if (removed > 0) {
                        add(
                            context.resources.getQuantityString(
                                R.plurals.shelf_refresh_removed,
                                removed,
                                removed,
                            ),
                        )
                    }
                }
                if (parts.isEmpty()) rescanFoundNone else parts.joinToString(" · ")
            }
        }
        if (message != null) {
            snackbarHostState.showSnackbar(message)
            viewModel.onRefreshMessageShown()
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { viewModel.onResumed() }

    val openPicker = {
        pickerLauncher.launch(
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
        )
    }

    val selection by viewModel.selection.selection.collectAsStateWithLifecycle()
    val indexOnlyMessage = stringResource(com.shelfie.core.designsystem.R.string.selection_delete_index_only)

    // System delete confirmation. Declining restores the soft-deleted rows, so
    // cancelling genuinely cancels.
    val deleteLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            viewModel.selection.onDeleteConfirmed()
        } else {
            viewModel.selection.onDeleteCancelled()
        }
    }

    // Leaving selection with the system back gesture, which is what people try first.
    BackHandler(enabled = selection.isNotEmpty(), onBack = viewModel.selection::clear)

    // Untrash confirmation for undo. Taking files back out of the bin is as much a
    // media change as putting them in, so it needs its own consent on Android 11+.
    val undoLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult(),
    ) { }

    val undoable by viewModel.selection.undoableDelete.collectAsStateWithLifecycle()
    val undoLabel = stringResource(com.shelfie.core.designsystem.R.string.selection_undo)
    LaunchedEffect(undoable) {
        if (undoable.isEmpty()) return@LaunchedEffect

        val count = undoable.size
        val result = snackbarHostState.showSnackbar(
            message = context.resources.getQuantityString(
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

    val movedCount by viewModel.selection.lastMovedCount.collectAsStateWithLifecycle()
    LaunchedEffect(movedCount) {
        if (movedCount == 0) return@LaunchedEffect
        snackbarHostState.showSnackbar(
            context.resources.getQuantityString(
                com.shelfie.core.designsystem.R.plurals.selection_moved,
                movedCount,
                movedCount,
            ),
        )
        viewModel.selection.onMoveMessageShown()
    }

    val folders by viewModel.selection.folders.collectAsStateWithLifecycle()
    var showMoveDialog by remember { mutableStateOf(false) }
    var showCreateFolder by remember { mutableStateOf(false) }

    // Resolved when the dialog opens, so "Remove from folder" is only offered when it
    // would actually do something.
    var anyFiled by remember { mutableStateOf(false) }
    LaunchedEffect(showMoveDialog) {
        if (showMoveDialog) anyFiled = viewModel.selection.selectionHasFiledItems()
    }

    if (showMoveDialog) {
        MoveToFolderDialog(
            selectedCount = selection.size,
            folders = folders,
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
                // Swapped rather than stacked: two dialogs at once leaves the lower
                // one visible behind the scrim.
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

    val price by viewModel.formattedPrice.collectAsStateWithLifecycle()
    val quota by viewModel.quotaState.collectAsStateWithLifecycle()

    Box(modifier = modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {

            // A read-only entry point to the Find tab. The shelf's job is "show me
            // everything"; searching lives on Find, which already owns the query
            // field and results. Tapping here just switches tabs rather than
            // duplicating that logic, so there is only ever one search to maintain.
            ShelfSearchBar(onClick = onOpenSearch)

            // Persistent, non-punitive reminder for free users with screenshots held
            // back by the tier limit. Hidden entirely once unlocked or when nothing
            // is held back, so it never nags someone with nothing to gain.
            if (quota.shouldSuggestUpgrade) {
                ShelfUpgradeBanner(
                    heldBack = quota.heldBack,
                    formattedPrice = price,
                    onUnlock = {
                        (context as? android.app.Activity)?.let(viewModel::onUnlockRequested)
                    },
                )
            }

            // Limited Mode is a working state, not an error, so the banner sits
            // above content without blocking it.
            LimitedModeBanner(
                access = state.access,
                visibleCount = state.pickedCount,
                onAddMore = openPicker,
                onGrantFullAccess = {
                    permissionLauncher.launch(
                        com.shelfie.feature.shelf.requestedMediaPermissions(),
                    )
                },
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            )

            // Placed above everything, because if this is showing then nothing
            // else on the screen is working.
            if (state.hasIndexingProblem) {
                IndexProblemCard(
                    stateSummary = state.stateSummary,
                    lastError = state.lastError,
                    onRetry = viewModel::onRetryIndexing,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }

            if (state.showStatusStrip) {
                IndexStatusStrip(
                    progress = state.progress,
                    onDismiss = viewModel::onStatusDismissed,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }

            // Folder and category chips moved to the Find tab. The shelf is now
            // purely "everything, newest first", so all this row carries is the
            // ordering control and a manual rescan.
            if (selection.isNotEmpty()) {
                SelectionBar(
                    count = selection.size,
                    onClear = viewModel.selection::clear,
                    onShare = {
                        scope.launch {
                            when (val share = viewModel.selection.prepareImageShare()) {
                                is ImageSharePreparation.Ready -> try {
                                    context.startActivity(share.chooserIntent)
                                    viewModel.selection.retainShareFailures(share.failures)
                                    if (share.failures.isNotEmpty()) {
                                        snackbarHostState.showSnackbar(
                                            context.resources.getQuantityString(
                                                R.plurals.shelf_share_skipped,
                                                share.failures.size,
                                                share.failures.size,
                                            ),
                                        )
                                    }
                                } catch (_: ActivityNotFoundException) {
                                    snackbarHostState.showSnackbar(shareFailedMessage)
                                } catch (_: SecurityException) {
                                    snackbarHostState.showSnackbar(shareFailedMessage)
                                }

                                is ImageSharePreparation.NothingShareable ->
                                    snackbarHostState.showSnackbar(shareNoneMessage)
                            }
                        }
                    },
                    onMove = { showMoveDialog = true },
                    onDelete = {
                        val indexOnly = !viewModel.selection.canDeleteFiles()
                        viewModel.selection.delete { sender ->
                            deleteLauncher.launch(IntentSenderRequest.Builder(sender).build())
                        }
                        if (indexOnly) {
                            scope.launch {
                                snackbarHostState.showSnackbar(indexOnlyMessage)
                            }
                        }
                    },
                )
            } else {
                ShelfToolbar(
                    sort = state.sortOrder,
                    isRefreshing = state.isRefreshing,
                    onSortChange = viewModel::onSortSelected,
                    onRefresh = viewModel::onRefresh,
                )
            }

            when {
                state.isEmpty && state.access.isLimited -> EmptyState(
                    icon = Icons.Outlined.PhotoLibrary,
                    title = stringResource(R.string.shelf_limited_empty_title),
                    description = stringResource(R.string.shelf_limited_empty_body),
                    actionLabel = stringResource(R.string.shelf_limited_empty_cta),
                    onAction = openPicker,
                )

                state.isEmpty -> EmptyState(
                    icon = Icons.Outlined.PhotoLibrary,
                    title = stringResource(R.string.shelf_empty_title),
                    description = stringResource(R.string.shelf_empty_body),
                )

                else -> ShelfGrid(
                    items = items,
                    // While selecting, a tap toggles instead of opening: opening the
                    // detail sheet mid-selection loses the selection.
                    onScreenshotClick = { id ->
                        if (selection.isEmpty()) onScreenshotClick(id) else viewModel.selection.onToggle(id)
                    },
                    onScreenshotLongPress = viewModel.selection::onLongPress,
                    selectedIds = selection,
                    folderFor = viewModel::folderFor,
                    onAction = { screenshot, action ->
                        scope.launch {
                            val ctx = viewModel.actionContext(screenshot.id)
                            val result = launcher.launch(
                                action = action,
                                primaryValue = screenshot.primaryValue,
                                fullText = ctx.fullText,
                            )
                            result.messageOrNull(copiedLabel, nothingToCopyLabel)
                                ?.let { snackbarHostState.showSnackbar(it) }
                        }
                    },
                )
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

@Composable
private fun ShelfGrid(
    items: LazyPagingItems<ShelfListItem>,
    onScreenshotClick: (Long) -> Unit,
    onScreenshotLongPress: (Long) -> Unit,
    selectedIds: Set<Long>,
    folderFor: (Screenshot) -> Folder?,
    onAction: (Screenshot, ScreenshotAction) -> Unit,
) {
    LazyVerticalGrid(
        // Adaptive rather than fixed, so tablets and foldables widen instead of
        // stretching three oversized tiles.
        columns = GridCells.Adaptive(minSize = 116.dp),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        items(
            count = items.itemCount,
            key = items.itemKey { it.key },
            span = { index ->
                // Date headers span the row. peek() avoids triggering a page load
                // just to compute a span.
                if (items.peek(index) is ShelfListItem.DateHeader) {
                    GridItemSpan(maxLineSpan)
                } else {
                    GridItemSpan(1)
                }
            },
        ) { index ->
            when (val item = items[index]) {
                is ShelfListItem.DateHeader -> Text(
                    text = item.label.resolve(),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp, bottom = 4.dp),
                )

                is ShelfListItem.Item -> ScreenshotTile(
                    screenshot = item.screenshot,
                    onClick = { onScreenshotClick(item.screenshot.id) },
                    onAction = { action -> onAction(item.screenshot, action) },
                    folder = folderFor(item.screenshot),
                    onLongClick = { onScreenshotLongPress(item.screenshot.id) },
                    selected = item.screenshot.id in selectedIds,
                    selectionActive = selectedIds.isNotEmpty(),
                )

                null -> Box(modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

private fun ActionResult.messageOrNull(copiedLabel: String, nothingToCopy: String): String? = when (this) {
    is ActionResult.Failed -> message
    is ActionResult.Copied -> if (showConfirmation) copiedLabel else null
    ActionResult.NothingToDo -> nothingToCopy
    ActionResult.Launched -> null
}

/**
 * Mirrors the onboarding permission set.
 *
 * Duplicated deliberately: `:feature:shelf` must not depend on
 * `:feature:onboarding`, and this array is small enough that pushing it into a
 * core module would be more indirection than it is worth.
 */
internal fun requestedMediaPermissions(): Array<String> = when {
    android.os.Build.VERSION.SDK_INT >= 34 -> arrayOf(
        "android.permission.READ_MEDIA_IMAGES",
        "android.permission.READ_MEDIA_VISUAL_USER_SELECTED",
    )

    android.os.Build.VERSION.SDK_INT >= 33 -> arrayOf("android.permission.READ_MEDIA_IMAGES")

    else -> arrayOf("android.permission.READ_EXTERNAL_STORAGE")
}

/** Photo picker selection cap. */
private const val MAX_PICK = 100

/** Resolves a date group heading to localised text. */
@Composable
private fun DateLabel.resolve(): String = when (this) {
    DateLabel.Today -> stringResource(R.string.shelf_date_today)
    DateLabel.Yesterday -> stringResource(R.string.shelf_date_yesterday)
    is DateLabel.Formatted -> text
}


@Composable
private fun ShelfUpgradeBanner(
    heldBack: Int,
    formattedPrice: String?,
    onUnlock: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 16.dp, top = 12.dp, end = 12.dp, bottom = 12.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Lock,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 12.dp),
            ) {
                Text(
                    text = stringResource(R.string.shelf_upgrade_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                Text(
                    text = pluralStringResource(R.plurals.shelf_upgrade_body, heldBack, heldBack),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            Button(onClick = onUnlock) {
                Text(
                    text = if (formattedPrice != null) {
                        stringResource(R.string.shelf_upgrade_cta_price, formattedPrice)
                    } else {
                        stringResource(R.string.shelf_upgrade_cta)
                    },
                )
            }
        }
    }
}

@Composable
private fun ShelfSearchBar(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Search,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(R.string.shelf_search_hint),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Sort control plus a manual rescan.
 *
 * The rescan button is deliberately always visible rather than appearing only when
 * something looks wrong. The previous design gated its only retry affordance behind
 * "nothing has ever been indexed", which meant a working library missing a single
 * new screenshot offered the user no way to do anything about it.
 */
@Composable
private fun ShelfToolbar(
    sort: ShelfSortOrder,
    isRefreshing: Boolean,
    onSortChange: (ShelfSortOrder) -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.End,
    ) {
        Spacer(modifier = Modifier.weight(1f))

        if (isRefreshing) {
            // Occupies the same slot as the button so the row does not reflow.
            Box(
                modifier = Modifier.size(48.dp),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
            }
        } else {
            IconButton(onClick = onRefresh) {
                Icon(
                    imageVector = Icons.Outlined.Refresh,
                    contentDescription = stringResource(R.string.shelf_refresh),
                )
            }
        }

        SortMenuButton(sort = sort, onSortChange = onSortChange)
    }
}
