package com.shelfie.feature.cleanup

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.BlurOn
import androidx.compose.material.icons.outlined.CleaningServices
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.HistoryToggleOff
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.shelfie.core.designsystem.component.EmptyState
import com.shelfie.core.designsystem.component.SelectableThumbnail
import com.shelfie.core.designsystem.component.resolve
import com.shelfie.core.media.DuplicateGroup
import com.shelfie.core.media.DuplicateKind
import com.shelfie.core.model.ByteFormat
import com.shelfie.core.model.Screenshot
import com.shelfie.core.model.ScreenshotSource

@Composable
fun CleanupScreen(
    modifier: Modifier = Modifier,
    viewModel: CleanupViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    // System delete confirmation. Declining restores the soft-deleted rows, so
    // cancelling genuinely cancels.
    val deleteLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            viewModel.onDeletionConfirmed()
        } else {
            viewModel.onDeletionCancelled()
        }
    }

    val resolvedMessage = state.lastMessage?.resolve()
    val retryLabel = stringResource(R.string.cleanup_retry)
    LaunchedEffect(resolvedMessage, state.restoreRetryAvailable) {
        resolvedMessage?.let { message ->
            val result = snackbarHostState.showSnackbar(
                message = message,
                actionLabel = retryLabel.takeIf { state.restoreRetryAvailable },
            )
            viewModel.onMessageShown()
            if (result == SnackbarResult.ActionPerformed) {
                viewModel.retryPendingRestore()
            }
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        when {
            state.isLoading -> Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) { CircularProgressIndicator() }

            state.openGroup != null -> GroupDetail(
                group = state.openGroup!!,
                state = state,
                onToggle = viewModel::onToggleSelected,
                onSelectAll = viewModel::onSelectAll,
                onClear = viewModel::onClearSelection,
                onKeep = viewModel::onDuplicateKeeperChanged,
                onBack = viewModel::onCategoryClosed,
                onDelete = {
                    viewModel.onDeleteSelected { sender ->
                        deleteLauncher.launch(IntentSenderRequest.Builder(sender).build())
                    }
                },
            )

            state.report.isEmpty -> EmptyState(
                icon = Icons.Outlined.AutoAwesome,
                title = stringResource(R.string.cleanup_empty_title),
                description = stringResource(R.string.cleanup_empty_body),
            )

            else -> Overview(state = state, onOpen = viewModel::onCategoryOpened)
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

@Composable
private fun Overview(state: CleanupUiState, onOpen: (CleanupGroup) -> Unit) {
    val cleanupItems = state.report.duplicateGroups.flatMap { it.removable } +
        state.report.blurry +
        state.report.olderScreenshots
    val hasMediaStoreItems = cleanupItems.any { it.source == ScreenshotSource.MEDIA_STORE }
    val hasPickerItems = cleanupItems.any { it.source == ScreenshotSource.PICKER }
    val canStateExactReclaimableBytes = state.canDeleteFiles &&
        !hasPickerItems &&
        !state.report.comparisonLimitReached

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "cleanup-summary") {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = ByteFormat.format(state.report.totalReclaimableBytes),
                    style = MaterialTheme.typography.displaySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = stringResource(
                        if (canStateExactReclaimableBytes) {
                            R.string.cleanup_freeable
                        } else {
                            R.string.cleanup_identified_size
                        },
                    ),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!state.report.comparisonLimitReached) {
                    Text(
                        text = pluralStringResource(
                            R.plurals.cleanup_total_candidate_count,
                            state.report.totalCandidateCount,
                            state.report.totalCandidateCount,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (!state.canDeleteFiles && hasMediaStoreItems) {
                    Text(
                        text = stringResource(R.string.cleanup_no_delete_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        }

        if (state.report.comparisonLimitReached) {
            item(key = "similar-analysis-limited") {
                AnalysisWarning(stringResource(R.string.cleanup_similar_analysis_limited))
            }
        }
        if (state.report.verificationLimitReached) {
            item(key = "exact-verification-limited") {
                AnalysisWarning(stringResource(R.string.cleanup_exact_verification_limited))
            }
        }

        item(key = "duplicates-card") {
            CleanupCard(
                icon = Icons.Outlined.ContentCopy,
                title = stringResource(R.string.cleanup_duplicates_title),
                subtitle = if (state.report.comparisonLimitReached) {
                    stringResource(R.string.cleanup_duplicates_partial_results)
                } else {
                    stringResource(
                        R.string.cleanup_subtitle_format,
                        pluralStringResource(
                            R.plurals.cleanup_duplicates_count,
                            state.report.duplicateCount,
                            state.report.duplicateCount,
                        ),
                        ByteFormat.format(state.report.duplicateBytes),
                    )
                },
                detail = stringResource(R.string.cleanup_duplicates_detail),
                enabled = state.report.duplicateCount > 0,
                onClick = { onOpen(CleanupGroup.DUPLICATES) },
            )
        }
        item(key = "blurry-card") {
            CleanupCard(
                icon = Icons.Outlined.BlurOn,
                title = stringResource(R.string.cleanup_blurry_title),
                subtitle = stringResource(
                    R.string.cleanup_subtitle_format,
                    pluralStringResource(
                        R.plurals.cleanup_screenshot_count,
                        state.report.blurry.size,
                        state.report.blurry.size,
                    ),
                    ByteFormat.format(state.report.blurryBytes),
                ),
                detail = stringResource(R.string.cleanup_blurry_detail),
                enabled = state.report.blurry.isNotEmpty(),
                onClick = { onOpen(CleanupGroup.BLURRY) },
            )
        }
        item(key = "older-card") {
            CleanupCard(
                icon = Icons.Outlined.HistoryToggleOff,
                title = stringResource(R.string.cleanup_older_title),
                subtitle = stringResource(
                    R.string.cleanup_subtitle_format,
                    pluralStringResource(
                        R.plurals.cleanup_screenshot_count,
                        state.report.olderScreenshots.size,
                        state.report.olderScreenshots.size,
                    ),
                    ByteFormat.format(state.report.olderBytes),
                ),
                detail = stringResource(R.string.cleanup_older_detail),
                enabled = state.report.olderScreenshots.isNotEmpty(),
                onClick = { onOpen(CleanupGroup.OLDER) },
            )
        }
    }
}

@Composable
private fun AnalysisWarning(message: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        ),
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(12.dp),
        )
    }
}

@Composable
private fun CleanupCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    detail: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Card(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
        ),
    ) {
        ListItem(
            headlineContent = { Text(title) },
            supportingContent = {
                Column {
                    Text(subtitle)
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            leadingContent = {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(28.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
            },
            colors = androidx.compose.material3.ListItemDefaults.colors(
                containerColor = Color.Transparent,
            ),
        )
    }
}

/**
 * Preview-before-delete.
 *
 * Nothing is ever deleted from the overview. The user sees exactly which images
 * will go and, only when all selected files are confirmable MediaStore rows, the
 * size that will actually be reclaimed.
 */
@Composable
private fun GroupDetail(
    group: CleanupGroup,
    state: CleanupUiState,
    onToggle: (Long) -> Unit,
    onSelectAll: () -> Unit,
    onClear: () -> Unit,
    onKeep: (groupId: Long, memberId: Long) -> Unit,
    onBack: () -> Unit,
    onDelete: () -> Unit,
) {
    if (group == CleanupGroup.DUPLICATES) {
        DuplicateGroupDetail(
            state = state,
            onToggle = onToggle,
            onSelectAll = onSelectAll,
            onClear = onClear,
            onKeep = onKeep,
            onBack = onBack,
            onDelete = onDelete,
        )
        return
    }

    BackHandler(onBack = onBack)
    val reviewItems = state.itemsFor(group)
    Column(modifier = Modifier.fillMaxSize()) {
        ReviewHeader(
            allSelected = reviewItems.isNotEmpty() &&
                reviewItems.all { it.id in state.selectedIds },
            onSelectAll = onSelectAll,
            onClear = onClear,
            onBack = onBack,
        )

        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 104.dp),
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(items = reviewItems, key = { it.id }) { screenshot ->
                SelectableThumbnail(
                    model = screenshot.displayUri,
                    selected = screenshot.id in state.selectedIds,
                    onClick = { onToggle(screenshot.id) },
                )
            }
        }

        DeletionFooter(
            items = reviewItems,
            state = state,
            onDelete = onDelete,
            onBack = onBack,
        )
    }
}

/** A single lazy-list row in grouped duplicate review. */
internal sealed interface DuplicateReviewListItem {
    val stableKey: String

    data class Header(
        val groupId: Long,
        val kind: DuplicateKind,
    ) : DuplicateReviewListItem {
        override val stableKey: String = "duplicate-header-$groupId"
    }

    data class Member(
        val groupId: Long,
        val screenshot: Screenshot,
        val isKeeper: Boolean,
        val position: Int,
        val memberCount: Int,
    ) : DuplicateReviewListItem {
        override val stableKey: String = "duplicate-member-$groupId-${screenshot.id}"
    }
}

/** Flattens every group header and member into independently lazy-composed rows. */
internal fun flattenDuplicateReviewGroups(
    groups: List<DuplicateGroup>,
): List<DuplicateReviewListItem> = buildList {
    groups.forEach { group ->
        add(DuplicateReviewListItem.Header(group.id, group.kind))
        val orderedMembers = group.allMembers.sortedWith(
            compareBy<Screenshot> { it.id != group.keep.id }
                .thenBy { it.dateAdded }
                .thenBy { it.id },
        )
        orderedMembers.forEachIndexed { index, screenshot ->
            add(
                DuplicateReviewListItem.Member(
                    groupId = group.id,
                    screenshot = screenshot,
                    isKeeper = screenshot.id == group.keep.id,
                    position = index + 1,
                    memberCount = orderedMembers.size,
                ),
            )
        }
    }
}

/** Stable data needed to keep a preview independent from lazy-row composition. */
internal data class DuplicatePreviewIdentity(
    val screenshotId: Long,
    val displayName: String,
    val model: String,
)

internal fun Screenshot.toDuplicatePreviewIdentity(): DuplicatePreviewIdentity =
    DuplicatePreviewIdentity(
        screenshotId = id,
        displayName = displayName,
        model = displayUri,
    )

/** Every duplicate header and member is a separate keyed LazyColumn item. */
@Composable
private fun DuplicateGroupDetail(
    state: CleanupUiState,
    onToggle: (Long) -> Unit,
    onSelectAll: () -> Unit,
    onClear: () -> Unit,
    onKeep: (groupId: Long, memberId: Long) -> Unit,
    onBack: () -> Unit,
    onDelete: () -> Unit,
) {
    val groups = state.report.duplicateGroups
    val removable = groups.flatMap { it.removable }
    val reviewItems = remember(groups) { flattenDuplicateReviewGroups(groups) }
    var preview by remember { mutableStateOf<DuplicatePreviewIdentity?>(null) }

    BackHandler(enabled = preview == null, onBack = onBack)

    Column(modifier = Modifier.fillMaxSize()) {
        ReviewHeader(
            allSelected = removable.isNotEmpty() &&
                removable.all { it.id in state.selectedIds },
            onSelectAll = onSelectAll,
            onClear = onClear,
            onBack = onBack,
        )

        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (state.report.comparisonLimitReached) {
                item(key = "duplicate-similar-analysis-limited") {
                    AnalysisWarning(stringResource(R.string.cleanup_similar_analysis_limited))
                }
            }
            if (state.report.verificationLimitReached) {
                item(key = "duplicate-exact-verification-limited") {
                    AnalysisWarning(stringResource(R.string.cleanup_exact_verification_limited))
                }
            }
            items(
                count = reviewItems.size,
                key = { index -> reviewItems[index].stableKey },
                contentType = { index ->
                    when (reviewItems[index]) {
                        is DuplicateReviewListItem.Header -> "duplicate-header"
                        is DuplicateReviewListItem.Member -> "duplicate-member"
                    }
                },
            ) { index ->
                when (val item = reviewItems[index]) {
                    is DuplicateReviewListItem.Header -> DuplicateGroupHeader(item.kind)
                    is DuplicateReviewListItem.Member -> DuplicateMemberRow(
                        screenshot = item.screenshot,
                        isKeeper = item.isKeeper,
                        selected = item.screenshot.id in state.selectedIds,
                        position = item.position,
                        memberCount = item.memberCount,
                        onPreview = {
                            preview = item.screenshot.toDuplicatePreviewIdentity()
                        },
                        onToggle = { onToggle(item.screenshot.id) },
                        onKeep = { onKeep(item.groupId, item.screenshot.id) },
                    )
                }
            }
        }

        DeletionFooter(
            items = removable,
            state = state,
            onDelete = onDelete,
            onBack = onBack,
        )
    }

    preview?.let { identity ->
        DuplicateImagePreview(
            preview = identity,
            onDismiss = { preview = null },
        )
    }
}

@Composable
private fun ReviewHeader(
    allSelected: Boolean,
    onSelectAll: () -> Unit,
    onClear: () -> Unit,
    onBack: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(onClick = onBack) { Text(stringResource(R.string.cleanup_back)) }
        Box(modifier = Modifier.weight(1f))
        TextButton(onClick = if (allSelected) onClear else onSelectAll) {
            Text(
                stringResource(
                    if (allSelected) R.string.cleanup_clear else R.string.cleanup_select_all,
                ),
            )
        }
    }
}

@Composable
private fun DuplicateGroupHeader(kind: DuplicateKind) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = stringResource(
                    if (kind == DuplicateKind.EXACT) {
                        R.string.cleanup_exact_copies
                    } else {
                        R.string.cleanup_similar_screenshots
                    },
                ),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(
                    if (kind == DuplicateKind.EXACT) {
                        R.string.cleanup_exact_copies_detail
                    } else {
                        R.string.cleanup_similar_screenshots_detail
                    },
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun DuplicateMemberRow(
    screenshot: Screenshot,
    isKeeper: Boolean,
    selected: Boolean,
    position: Int,
    memberCount: Int,
    onPreview: () -> Unit,
    onToggle: () -> Unit,
    onKeep: () -> Unit,
) {
    val displayName = screenshot.displayName.ifBlank {
        stringResource(R.string.cleanup_unnamed_screenshot)
    }
    val identity = stringResource(
        R.string.cleanup_duplicate_member_identity,
        displayName,
        position,
        memberCount,
    )
    val previewDescription = stringResource(
        R.string.cleanup_preview_thumbnail_description,
        identity,
    )
    val previewAction = stringResource(R.string.cleanup_preview_action, identity)
    val selectionDescription = stringResource(
        R.string.cleanup_select_named_for_deletion,
        identity,
    )
    val keepDescription = stringResource(R.string.cleanup_keep_named, identity)

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
        ),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                AsyncImage(
                    model = screenshot.displayUri,
                    contentDescription = previewDescription,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .size(width = 80.dp, height = 104.dp)
                        .clickable(
                            onClickLabel = previewAction,
                            onClick = onPreview,
                        ),
                )

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = displayName,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    ScreenshotMetadata(screenshot)
                    if (isKeeper) {
                        Text(
                            text = stringResource(R.string.cleanup_currently_kept),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }

            if (!isKeeper) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = selected,
                        onCheckedChange = { onToggle() },
                        modifier = Modifier.semantics {
                            contentDescription = selectionDescription
                        },
                    )
                    Text(
                        text = stringResource(R.string.cleanup_select_for_deletion),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TextButton(
                    onClick = onKeep,
                    modifier = Modifier
                        .align(Alignment.End)
                        .semantics { contentDescription = keepDescription },
                ) {
                    Text(stringResource(R.string.cleanup_keep_this))
                }
            }
        }
    }
}

@Composable
private fun ScreenshotMetadata(screenshot: Screenshot) {
    val details = buildList {
        if (screenshot.width > 0 && screenshot.height > 0) {
            add(
                stringResource(
                    R.string.cleanup_dimensions,
                    screenshot.width,
                    screenshot.height,
                ),
            )
        }
        if (screenshot.sizeBytes > 0) add(ByteFormat.format(screenshot.sizeBytes))
    }

    if (details.isNotEmpty()) {
        Text(
            text = details.joinToString(" · "),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun DuplicateImagePreview(
    preview: DuplicatePreviewIdentity,
    onDismiss: () -> Unit,
) {
    val displayName = preview.displayName.ifBlank {
        stringResource(R.string.cleanup_unnamed_screenshot)
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = true,
            usePlatformDefaultWidth = false,
        ),
    ) {
        BackHandler(onBack = onDismiss)
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = Color.Black,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .safeDrawingPadding(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = displayName,
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                        modifier = Modifier.weight(1f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.Outlined.Close,
                            contentDescription = stringResource(
                                R.string.cleanup_close_preview_named,
                                displayName,
                            ),
                            tint = Color.White,
                        )
                    }
                }
                AsyncImage(
                    model = preview.model,
                    contentDescription = stringResource(
                        R.string.cleanup_full_size_preview_description,
                        displayName,
                    ),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(8.dp),
                )
            }
        }
    }
}

@Composable
private fun DeletionFooter(
    items: List<Screenshot>,
    state: CleanupUiState,
    onDelete: () -> Unit,
    onBack: () -> Unit,
) {
    val selectedItems = items.filter { it.id in state.selectedIds }
    val selectedBytes = selectedItems.sumOf { it.sizeBytes }
    val deletionMode = cleanupDeletionMode(
        screenshots = selectedItems.ifEmpty { items },
        canDeleteMediaStoreFiles = state.canDeleteFiles,
    )
    val canStateExactReclaimableBytes = deletionMode == CleanupDeletionMode.SYSTEM_CONFIRMATION &&
        selectedItems.all { it.source == ScreenshotSource.MEDIA_STORE }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = if (canStateExactReclaimableBytes) {
                pluralStringResource(
                    R.plurals.cleanup_selected_summary,
                    selectedItems.size,
                    selectedItems.size,
                    ByteFormat.format(selectedBytes),
                )
            } else {
                pluralStringResource(
                    R.plurals.cleanup_selected_count,
                    selectedItems.size,
                    selectedItems.size,
                )
            },
            style = MaterialTheme.typography.bodyLarge,
        )
        Button(
            onClick = onDelete,
            enabled = selectedItems.isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(Icons.Outlined.CleaningServices, contentDescription = null)
            Text("  " + stringResource(R.string.cleanup_delete_selected))
        }
        OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.cleanup_cancel))
        }
        Text(
            text = stringResource(
                when (deletionMode) {
                    CleanupDeletionMode.SYSTEM_CONFIRMATION -> R.string.cleanup_recovery_note
                    CleanupDeletionMode.PICKER_ONLY -> R.string.cleanup_picker_delete_note
                    CleanupDeletionMode.INDEX_ONLY -> R.string.cleanup_index_only_note
                    CleanupDeletionMode.MIXED_LEGACY -> R.string.cleanup_mixed_legacy_note
                },
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
