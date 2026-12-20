package com.shelfie.feature.detail

import android.Manifest
import androidx.annotation.StringRes
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import com.shelfie.core.model.ScreenshotCategory
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.shelfie.feature.detail.R
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.shelfie.core.designsystem.action.ScreenshotActionLauncher
import com.shelfie.core.designsystem.category.icon
import com.shelfie.core.designsystem.category.labelRes
import com.shelfie.core.model.Folder
import com.shelfie.core.designsystem.component.DetailActionChip
import com.shelfie.core.designsystem.component.EntityChip
import com.shelfie.core.classify.UserRuleKeyword
import com.shelfie.core.media.MAX_USER_NOTE_LENGTH
import com.shelfie.core.media.ReminderPreset
import com.shelfie.core.media.reminderNotificationAvailability
import com.shelfie.core.media.reminderNotificationSettingsIntent
import com.shelfie.core.model.ScreenshotAction

/**
 * Detail as a bottom sheet rather than a full screen, so the shelf stays visible
 * behind it and dismissing feels instant.
 *
 * @param onDeleted called once deletion has been started, so the caller can close the
 *   viewer behind this sheet. Deliberately fired before the system confirmation
 *   returns: the row is already soft-deleted by then, so leaving the screenshot on
 *   screen would show something the rest of the app has stopped listing. Declining the
 *   dialog restores it, exactly as it does on the shelf.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DetailSheet(
    screenshotId: Long,
    onDismiss: () -> Unit,
    onDeleted: () -> Unit = {},
    viewModel: DetailViewModel = hiltViewModel(key = "detail-$screenshotId"),
) {
    val context = LocalContext.current

    // Declining restores the soft-deleted row and takes the file back out of the bin,
    // so cancelling genuinely cancels.
    val deleteLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            viewModel.selection.onDeleteConfirmed()
        } else {
            viewModel.selection.onDeleteCancelled()
        }
    }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val availability = reminderNotificationAvailability(context)
        val action = viewModel.onNotificationPermissionResult(granted, availability)
        if (action == ReminderPermissionAction.OPEN_SETTINGS) {
            runCatching {
                context.startActivity(reminderNotificationSettingsIntent(context, availability))
            }
        }
    }

    LaunchedEffect(screenshotId) {
        viewModel.load(screenshotId)
        // Only queried because this sheet is open; the viewer alone does not need it.
        viewModel.loadMetadata()
    }

    val state by viewModel.uiState.collectAsStateWithLifecycle()

    // Opens fully expanded rather than half-height. The sheet's whole purpose is
    // reading the recognised text, and a half sheet showed a few lines with the rest
    // needing a second drag before anything useful was visible.
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    val launcher = remember(context) { ScreenshotActionLauncher(context) }
    val onSetReminder: (ReminderPreset) -> Unit = { preset ->
        val availability = reminderNotificationAvailability(context)
        when (viewModel.onReminderPresetSelected(preset, availability)) {
            ReminderPermissionAction.REQUEST_PERMISSION ->
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)

            ReminderPermissionAction.OPEN_SETTINGS -> runCatching {
                context.startActivity(reminderNotificationSettingsIntent(context, availability))
            }

            ReminderPermissionAction.SCHEDULE -> Unit
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        if (state.isLoading || state.screenshot == null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(48.dp),
                horizontalArrangement = Arrangement.Center,
            ) {
                CircularProgressIndicator()
            }
            return@ModalBottomSheet
        }

        val screenshot = state.screenshot!!
        val entities = state.entities

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            AsyncImage(
                model = screenshot.displayUri,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 280.dp),
            )

            // Where this screenshot currently lives. Read-only here: moving it is a
            // Move button on the screenshot itself now, rather than a "Change" link
            // buried two taps deep behind Details, which is where nobody looked for
            // the single most common thing they wanted to do.
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // Shows the folder when filed, so the move is visibly reflected
                // here and not only on the shelf.
                val filedIn = state.folder
                Icon(
                    imageVector = filedIn?.icon?.icon ?: screenshot.category.icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = filedIn?.name ?: stringResource(screenshot.category.labelRes),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
            }

            // Primary actions.
            screenshot.primaryAction?.let { primary ->
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (primary != ScreenshotAction.SHARE) {
                        DetailActionChip(
                            action = primary,
                            onClick = {
                                launcher.launch(
                                    action = primary,
                                    primaryValue = screenshot.primaryValue,
                                    fullText = state.text,
                                    firstUrl = entities.urls.firstOrNull(),
                                    firstPhone = entities.phoneNumbers.firstOrNull(),
                                    firstDate = entities.dates.firstOrNull(),
                                    firstTime = entities.times.firstOrNull(),
                                )
                            },
                        )
                    }
                    DetailActionChip(
                        action = ScreenshotAction.SHARE,
                        onClick = {
                            launcher.launch(
                                action = ScreenshotAction.SHARE,
                                primaryValue = screenshot.primaryValue,
                                fullText = state.text,
                            )
                        },
                    )
                }
            }

            // Detected values, each one tap to copy.
            val chips = buildList {
                entities.amounts.take(3).forEach { add(it) }
                entities.otpCodes.take(2).forEach { add(it) }
                entities.referenceIds.take(2).forEach { add(it) }
                entities.pnrCodes.take(2).forEach { add(it) }
                entities.phoneNumbers.take(2).forEach { add(it) }
                entities.dates.take(2).forEach { add(it) }
                entities.passwords.take(1).forEach { add(it) }
            }
            if (chips.isNotEmpty()) {
                Text(stringResource(R.string.detail_detected), style = MaterialTheme.typography.labelLarge)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    chips.forEach { value ->
                        EntityChip(value = value, onClick = { launcher.copy(value) })
                    }
                }
            }

            HorizontalDivider()

            // File facts, read live from MediaStore so they match the gallery.
            Text(
                text = stringResource(R.string.detail_file_heading),
                style = MaterialTheme.typography.labelLarge,
            )
            MetadataRows(screenshot = screenshot, metadata = state.metadata)

            HorizontalDivider()

            Text(
                text = stringResource(R.string.detail_note_heading),
                style = MaterialTheme.typography.labelLarge,
            )
            Text(
                text = stringResource(R.string.detail_note_explanation),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = state.noteDraft,
                onValueChange = viewModel::onNoteChanged,
                modifier = Modifier.fillMaxWidth(),
                enabled = state.isNoteReady && !state.isNoteSaving,
                label = { Text(stringResource(R.string.detail_note_label)) },
                minLines = 3,
                maxLines = 6,
                supportingText = {
                    Text(
                        stringResource(
                            R.string.detail_note_character_count,
                            state.noteDraft.length,
                            MAX_USER_NOTE_LENGTH,
                        ),
                    )
                },
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(
                    onClick = viewModel::clearNote,
                    enabled = state.isNoteReady &&
                        !state.isNoteSaving &&
                        (state.savedNote.isNotEmpty() || state.noteDraft.isNotEmpty()),
                ) {
                    Text(stringResource(R.string.detail_note_clear))
                }
                TextButton(
                    onClick = viewModel::saveNote,
                    enabled = state.isNoteReady &&
                        state.hasUnsavedNote &&
                        !state.isNoteSaving,
                ) {
                    Text(
                        stringResource(
                            if (state.isNoteSaving) {
                                R.string.detail_note_saving
                            } else {
                                R.string.detail_note_save
                            },
                        ),
                    )
                }
            }

            HorizontalDivider()

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .toggleable(
                        value = screenshot.isKept,
                        enabled = !state.isKeepSaving,
                        role = Role.Switch,
                        onValueChange = viewModel::setKept,
                    )
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = stringResource(R.string.detail_keep_heading),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Text(
                        text = stringResource(R.string.detail_keep_explanation),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = screenshot.isKept,
                    onCheckedChange = null,
                    enabled = !state.isKeepSaving,
                )
            }

            HorizontalDivider()

            Text(
                text = stringResource(R.string.detail_reminder_heading),
                style = MaterialTheme.typography.labelLarge,
            )
            Text(
                text = stringResource(R.string.detail_reminder_explanation),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            screenshot.reminderAt?.let { reminderAt ->
                MetadataFormat.timestamp(reminderAt * 1_000L)?.let { formatted ->
                    Text(
                        text = stringResource(R.string.detail_reminder_current, formatted),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(
                    onClick = { onSetReminder(ReminderPreset.TOMORROW) },
                    enabled = !state.isReminderSaving,
                ) { Text(stringResource(R.string.detail_reminder_tomorrow)) }
                TextButton(
                    onClick = { onSetReminder(ReminderPreset.ONE_WEEK) },
                    enabled = !state.isReminderSaving,
                ) { Text(stringResource(R.string.detail_reminder_one_week)) }
                TextButton(
                    onClick = { onSetReminder(ReminderPreset.ONE_MONTH) },
                    enabled = !state.isReminderSaving,
                ) { Text(stringResource(R.string.detail_reminder_one_month)) }
                if (screenshot.reminderAt != null) {
                    TextButton(
                        onClick = viewModel::removeReminder,
                        enabled = !state.isReminderSaving,
                    ) { Text(stringResource(R.string.detail_reminder_remove)) }
                }
            }

            state.message?.let { message ->
                Text(
                    text = stringResource(message.stringRes),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (message.isError) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                    modifier = Modifier.semantics {
                        liveRegion = LiveRegionMode.Polite
                    },
                )
            }

            HorizontalDivider()

            // Recognised text, selectable so any part can be copied.
            Text(
                text = stringResource(R.string.detail_text_heading),
                style = MaterialTheme.typography.labelLarge,
            )
            SelectionContainer {
                Text(
                    text = state.text?.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.detail_no_text),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            HorizontalDivider()

            // Destructive action, kept well away from the primary ones.
            TextButton(
                onClick = {
                    viewModel.deleteCurrent { sender ->
                        deleteLauncher.launch(IntentSenderRequest.Builder(sender).build())
                    }
                    onDismiss()
                    onDeleted()
                },
            ) {
                Icon(Icons.Outlined.Delete, contentDescription = null)
                Text(
                    text = "  " + stringResource(R.string.detail_delete),
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

/**
 * Category picker.
 *
 * Also offers to turn the correction into a standing rule. The most substantive
 * complaint about every competing app is that preset categories do not match what
 * people actually screenshot, so one correction here should fix every future
 * screenshot containing the same term.
 */
// Internal rather than private: the viewer owns the Move action now, and duplicating
// this dialog there would mean two lists of destinations to keep in step.
@Composable
internal fun CategoryPickerDialog(
    current: ScreenshotCategory,
    currentFolderId: Long?,
    folders: List<Folder>,
    suggestedRuleKeyword: String?,
    rulePreview: RulePreviewUiState,
    onRuleKeywordChanged: (String) -> Unit,
    onDismiss: () -> Unit,
    onPick: (ScreenshotCategory, String?) -> Unit,
    onPickFolder: (Folder) -> Unit,
    onCreateFolder: () -> Unit,
) {
    val initialKeyword = remember(suggestedRuleKeyword) {
        UserRuleKeyword.normalizeIfValid(suggestedRuleKeyword.orEmpty()).orEmpty()
    }
    var createRule by remember { mutableStateOf(false) }
    var keyword by remember(initialKeyword) { mutableStateOf(initialKeyword) }
    val validation = remember(keyword) { UserRuleKeyword.validate(keyword) }
    val readyPreview = (rulePreview as? RulePreviewUiState.Ready)
        ?.preview
        ?.takeIf { UserRuleKeyword.areEquivalent(it.keyword, validation.normalized) }
    val equivalentRuleCount = readyPreview?.existingRules?.size ?: 0
    val hasExistingRule = equivalentRuleCount > 0

    LaunchedEffect(createRule, keyword) {
        onRuleKeywordChanged(if (createRule) keyword else "")
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.detail_pick_category)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                // Folders lead, because a user who has made one is telling us their
                // own filing beats the app's category guesses.
                folders.forEach { folder ->
                    val isCurrent = folder.id == currentFolderId
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onPickFolder(folder) }
                            .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            imageVector = folder.icon.icon,
                            contentDescription = null,
                            tint = if (isCurrent) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                        Text(
                            text = folder.name,
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (isCurrent) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                        )
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onCreateFolder)
                        .padding(vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.CreateNewFolder,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = stringResource(
                            com.shelfie.core.designsystem.R.string.folder_new,
                        ),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                Text(
                    text = stringResource(R.string.detail_rule_section),
                    style = MaterialTheme.typography.labelLarge,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .toggleable(
                            value = createRule,
                            role = Role.Checkbox,
                            onValueChange = { createRule = it },
                        )
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Checkbox(
                        checked = createRule,
                        onCheckedChange = null,
                    )
                    Text(
                        text = stringResource(R.string.detail_rule_opt_in),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                OutlinedTextField(
                    value = keyword,
                    onValueChange = { keyword = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.detail_rule_keyword_label)) },
                    singleLine = true,
                    isError = createRule && !validation.isValid,
                )
                Text(
                    text = stringResource(R.string.detail_rule_text_only_explanation),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (createRule) {
                    when {
                        !validation.isValid -> Text(
                            text = stringResource(R.string.detail_rule_invalid),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )

                        hasExistingRule -> Text(
                            text = if (equivalentRuleCount == 1) {
                                stringResource(R.string.detail_rule_already_exists)
                            } else {
                                pluralStringResource(
                                    R.plurals.detail_rule_collision_exists,
                                    equivalentRuleCount,
                                    equivalentRuleCount,
                                )
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )

                        !UserRuleKeyword.areEquivalent(
                            rulePreview.keyword,
                            validation.normalized,
                        ) || rulePreview is RulePreviewUiState.Loading -> Text(
                            text = stringResource(R.string.detail_rule_preview_loading),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        rulePreview is RulePreviewUiState.Ready -> {
                            val preview = rulePreview.preview
                            Text(
                                text = when {
                                    preview.isLimited -> pluralStringResource(
                                        R.plurals.detail_rule_preview_limited,
                                        preview.matchingCount,
                                        preview.matchingCount,
                                        preview.scannedCount,
                                    )
                                    preview.matchingCount == 0 ->
                                        stringResource(R.string.detail_rule_preview_none)
                                    else -> pluralStringResource(
                                        R.plurals.detail_rule_preview,
                                        preview.matchingCount,
                                        preview.matchingCount,
                                    )
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            if (preview.isBroad) {
                                Text(
                                    text = stringResource(R.string.detail_rule_broad_warning),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }

                        rulePreview is RulePreviewUiState.Unavailable -> Text(
                            text = stringResource(R.string.detail_rule_preview_unavailable),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                ScreenshotCategory.entries.forEach { category ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                onPick(
                                    category,
                                    validation.normalized.takeIf {
                                        createRule && validation.isValid && !hasExistingRule
                                    },
                                )
                            }
                            .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        // Only "current" when nothing has been filed: a screenshot
                        // in a folder still has a category underneath, and
                        // highlighting both would suggest it lives in two places.
                        val isCurrent = category == current && currentFolderId == null
                        Icon(
                            imageVector = category.icon,
                            contentDescription = null,
                            tint = if (isCurrent) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                        Text(
                            text = stringResource(category.labelRes),
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (isCurrent) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                        )
                    }
                }

            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.detail_cancel)) }
        },
    )
}


@get:StringRes
private val DetailMessage.stringRes: Int
    get() = when (this) {
        DetailMessage.NOTE_SAVED -> R.string.detail_note_saved
        DetailMessage.NOTE_CLEARED -> R.string.detail_note_cleared
        DetailMessage.NOTE_SAVE_FAILED -> R.string.detail_note_save_failed
        DetailMessage.KEPT -> R.string.detail_keep_saved
        DetailMessage.KEEP_REMOVED -> R.string.detail_keep_removed
        DetailMessage.KEEP_SAVE_FAILED -> R.string.detail_keep_save_failed
        DetailMessage.REMINDER_SET -> R.string.detail_reminder_set
        DetailMessage.REMINDER_SET_FAILED -> R.string.detail_reminder_set_failed
        DetailMessage.REMINDER_REMOVED -> R.string.detail_reminder_removed
        DetailMessage.REMINDER_REMOVE_FAILED -> R.string.detail_reminder_remove_failed
        DetailMessage.REMINDER_PERMISSION_DENIED ->
            R.string.detail_reminder_permission_denied
        DetailMessage.REMINDER_NOTIFICATIONS_DISABLED ->
            R.string.detail_reminder_notifications_disabled
    }

private val DetailMessage.isError: Boolean
    get() = this == DetailMessage.NOTE_SAVE_FAILED ||
        this == DetailMessage.KEEP_SAVE_FAILED ||
        this == DetailMessage.REMINDER_SET_FAILED ||
        this == DetailMessage.REMINDER_REMOVE_FAILED ||
        this == DetailMessage.REMINDER_PERMISSION_DENIED ||
        this == DetailMessage.REMINDER_NOTIFICATIONS_DISABLED

/**
 * Date, dimensions, size and location.
 *
 * Falls back to the app's own indexed values for dimensions and size when MediaStore
 * cannot be read — a screenshot imported through the photo picker has no row this app
 * may query. Showing the values it does have beats showing an empty panel, and they
 * were read from the same file.
 *
 * A row is omitted entirely rather than printed as "unknown". A details panel exists
 * to be trusted, and a column of "unknown" teaches the reader to distrust the values
 * beside it.
 */
@Composable
private fun MetadataRows(
    screenshot: com.shelfie.core.model.Screenshot,
    metadata: com.shelfie.core.media.ScreenshotMetadata?,
) {
    val capturedLabel = if (metadata?.capturedAtIsExact == true) {
        R.string.detail_meta_taken
    } else {
        // Deliberately different wording: without DATE_TAKEN this is when the file
        // appeared, which for a screenshot is close to but not the same as when it
        // was captured, and claiming otherwise would be inventing precision.
        R.string.detail_meta_added
    }

    val capturedAt = MetadataFormat.timestamp(
        metadata?.capturedAtMillis ?: screenshot.dateAdded.times(1000L),
    )
    val dimensions = MetadataFormat.dimensions(
        width = metadata?.width?.takeIf { it > 0 } ?: screenshot.width,
        height = metadata?.height?.takeIf { it > 0 } ?: screenshot.height,
    )
    val size = MetadataFormat.fileSize(
        metadata?.sizeBytes?.takeIf { it > 0L } ?: screenshot.sizeBytes,
    )

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        capturedAt?.let { MetadataRow(stringResource(capturedLabel), it) }
        dimensions?.let { MetadataRow(stringResource(R.string.detail_meta_dimensions), it) }
        size?.let { MetadataRow(stringResource(R.string.detail_meta_size), it) }
        MetadataRow(
            label = stringResource(R.string.detail_meta_name),
            value = screenshot.displayName,
        )
        metadata?.path?.let { MetadataRow(stringResource(R.string.detail_meta_path), it) }
    }
}

@Composable
private fun MetadataRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            // Fixed label column so the values line up into a readable second column
            // rather than starting at a different place on every row.
            modifier = Modifier.width(104.dp),
        )
        // Selectable because a path is something people copy.
        SelectionContainer(modifier = Modifier.weight(1f)) {
            Text(text = value, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
