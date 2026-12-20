package com.shelfie.feature.settings

import android.content.Intent
import android.net.Uri
import androidx.core.net.toUri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.outlined.Backup
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Lock
import androidx.biometric.BiometricManager
import androidx.compose.material.icons.outlined.Redeem
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material.icons.outlined.StarBorder
import com.shelfie.core.model.IndexState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.pluralStringResource
import com.shelfie.feature.settings.R
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.shelfie.core.billing.BillingState
import com.shelfie.core.designsystem.category.icon
import com.shelfie.core.media.IndexingQuota
import com.shelfie.core.designsystem.component.resolve
import com.shelfie.core.model.MediaAccess
import com.shelfie.core.model.ThemeMode
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SettingsScreen(
    modifier: Modifier = Modifier,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val organizationTransfer by viewModel.organizationTransfer.collectAsStateWithLifecycle()
    val rulePreview by viewModel.rulePreview.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val exportFilename = stringResource(R.string.settings_export_filename)
    val backupFilename = stringResource(R.string.settings_backup_filename)
    val exportSaved = stringResource(R.string.settings_export_saved)
    val exportFailed = stringResource(R.string.settings_export_failed)
    val clipboard = LocalClipboardManager.current
    val diagCopied = stringResource(R.string.settings_diag_copied)
    var copyRequested by remember { mutableStateOf(false) }
    var diagnosticsExpanded by remember { mutableStateOf(false) }
    var showFolderPicker by remember { mutableStateOf(false) }
    var showRedeemDialog by remember { mutableStateOf(false) }
    val folderPicker by viewModel.folderPickerState.collectAsStateWithLifecycle()

    if (showRedeemDialog) {
        RedeemCodeDialog(
            onDismiss = { showRedeemDialog = false },
            onRedeem = { code ->
                viewModel.onRedeemCode(code)
                showRedeemDialog = false
            },
        )
    }

    if (showFolderPicker) {
        FolderChoiceDialog(
            folders = folderPicker.available,
            initiallySelected = folderPicker.chosen,
            onDismiss = { showFolderPicker = false },
            onSave = { chosen ->
                viewModel.onFoldersChosen(chosen)
                showFolderPicker = false
            },
        )
    }

    LaunchedEffect(copyRequested) {
        if (copyRequested) {
            snackbarHostState.showSnackbar(diagCopied)
            copyRequested = false
        }
    }

    // Export via the system document picker: the user chooses where the file
    // lands, so no storage permission is needed.
    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val content = viewModel.buildExport()
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val output = context.contentResolver.openOutputStream(uri)
                        ?: error("Document provider returned no output stream")
                    output.use { out -> out.write(content.toByteArray()) }
                }.isSuccess
            }
            snackbarHostState.showSnackbar(if (ok) exportSaved else exportFailed)
        }
    }

    val backupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
    ) { uri: Uri? -> uri?.let(viewModel::onBackupOrganization) }
    val restoreOrganizationLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? -> uri?.let(viewModel::onPreviewOrganizationRestore) }

    val resolvedMessage = state.message?.resolve() ?: state.failureText
    LaunchedEffect(resolvedMessage) {
        resolvedMessage?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.onMessageShown()
        }
    }

    if (organizationTransfer is OrganizationTransferUiState.Preview) {
        val preview = (organizationTransfer as OrganizationTransferUiState.Preview).summary
        AlertDialog(
            onDismissRequest = viewModel::onCancelOrganizationRestore,
            title = { Text(stringResource(R.string.settings_restore_org_preview_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.settings_restore_org_preview_body,
                        preview.matched,
                        preview.unmatched,
                        preview.ambiguous,
                        preview.folders,
                        preview.rules,
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = viewModel::onConfirmOrganizationRestore) {
                    Text(stringResource(R.string.settings_restore_org_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::onCancelOrganizationRestore) {
                    Text(stringResource(R.string.settings_restore_org_cancel))
                }
            },
        )
    }

    val transferWorking = organizationTransfer is OrganizationTransferUiState.Working

    Column(modifier = modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item { SectionHeader(stringResource(R.string.settings_section_full)) }
            item { PurchaseCard(state = state, onPurchase = viewModel::onPurchase) }

            // Restoration already happens automatically on every launch; this is the
            // recovery path for a failed check, a signed-out Play Store, or the
            // common case of having bought on a different Google account.
            item {
                ListItem(
                    leadingContent = {
                        Icon(Icons.Outlined.Restore, contentDescription = null)
                    },
                    headlineContent = { Text(stringResource(R.string.settings_restore_title)) },
                    supportingContent = { Text(stringResource(R.string.settings_restore_detail)) },
                    trailingContent = {
                        TextButton(onClick = viewModel::onRestorePurchase) {
                            Text(stringResource(R.string.settings_restore_cta))
                        }
                    },
                )
            }

            // Offline unlock via a developer-issued code. Only offered while locked:
            // a user who already has the full version has nothing to redeem.
            if (!(state.quota.isUnlimited || state.billing is BillingState.Owned)) {
                item {
                    ListItem(
                        leadingContent = {
                            Icon(Icons.Outlined.Redeem, contentDescription = null)
                        },
                        headlineContent = {
                            Text(stringResource(R.string.settings_redeem_title))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.settings_redeem_detail))
                        },
                        trailingContent = {
                            TextButton(onClick = { showRedeemDialog = true }) {
                                Text(stringResource(R.string.settings_redeem_cta))
                            }
                        },
                    )
                }
            }

            item { SectionHeader(stringResource(R.string.settings_section_access)) }
            item {
                ListItem(
                    headlineContent = {
                        Text(
                            when (state.access) {
                                MediaAccess.FULL -> stringResource(R.string.settings_access_full)
                                MediaAccess.PARTIAL -> stringResource(R.string.settings_access_partial)
                                MediaAccess.DENIED -> stringResource(R.string.settings_access_denied)
                            },
                        )
                    },
                    supportingContent = {
                        Text(
                            stringResource(
                                if (state.access == MediaAccess.FULL) {
                                    R.string.settings_access_full_detail
                                } else {
                                    R.string.settings_access_limited_detail
                                },
                            ),
                        )
                    },
                    trailingContent = {
                        TextButton(onClick = { context.openAppSettings() }) {
                            Text(stringResource(R.string.settings_change))
                        }
                    },
                )
            }

            // Deliberately near the top, next to Access: "what can Shelfie see" and
            // "where does it look" are the same question in a user's head.
            item { SectionHeader(stringResource(R.string.settings_section_folders)) }
            item {
                val unlocked = state.quota.isUnlimited || state.billing is BillingState.Owned
                val chosenCount = folderPicker.chosen.size

                ListItem(
                    leadingContent = {
                        Icon(Icons.Outlined.FolderOpen, contentDescription = null)
                    },
                    headlineContent = { Text(stringResource(R.string.settings_folders_manage)) },
                    supportingContent = {
                        Column {
                            Text(
                                if (chosenCount == 0) {
                                    stringResource(R.string.settings_folders_none_chosen)
                                } else {
                                    pluralStringResource(
                                        R.plurals.settings_folders_chosen,
                                        chosenCount,
                                        chosenCount,
                                    )
                                },
                            )
                            Text(
                                text = stringResource(R.string.settings_folders_detail),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (!unlocked) {
                                Text(
                                    text = stringResource(R.string.settings_folders_locked),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    },
                    trailingContent = {
                        TextButton(
                            enabled = unlocked,
                            onClick = {
                                viewModel.onLoadFolders()
                                showFolderPicker = true
                            },
                        ) {
                            Text(stringResource(R.string.settings_folders_manage))
                        }
                    },
                )
            }

            item { SectionHeader(stringResource(R.string.settings_section_rules)) }
            item {
                SortingRules(
                    rules = state.rules,
                    preview = rulePreview,
                    mutation = state.ruleMutation,
                    onPreviewKeywordChanged = viewModel::onRulePreviewKeywordChanged,
                    onSave = viewModel::onEditRule,
                    onDelete = viewModel::onDeleteRule,
                    onMutationHandled = viewModel::onRuleMutationResultHandled,
                )
            }

            item { SectionHeader(stringResource(R.string.settings_section_appearance)) }
            item {
                // A segmented row rather than a light-mode switch. A switch has to be
                // labelled either "light" or "dark", which makes the third and default
                // option — follow the phone — unrepresentable, so it either disappears
                // or has to be inferred from the switch never having been touched.
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                    Text(
                        text = stringResource(R.string.settings_theme),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Text(
                        text = stringResource(R.string.settings_theme_detail),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.size(10.dp))
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        ThemeMode.entries.forEachIndexed { index, mode ->
                            SegmentedButton(
                                selected = state.themeMode == mode,
                                onClick = { viewModel.onThemeModeChanged(mode) },
                                shape = SegmentedButtonDefaults.itemShape(
                                    index = index,
                                    count = ThemeMode.entries.size,
                                ),
                                label = { Text(stringResource(mode.labelRes())) },
                            )
                        }
                    }
                }
            }
            item {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.settings_dynamic_color)) },
                    supportingContent = { Text(stringResource(R.string.settings_dynamic_color_detail)) },
                    trailingContent = {
                        Switch(
                            checked = state.useDynamicColor,
                            onCheckedChange = viewModel::onDynamicColorChanged,
                            colors = shelfieSwitchColors(),
                        )
                    },
                )
            }

            // Its own section rather than filed under Appearance. A lock is not a
            // matter of taste, and someone scanning for it will look for a privacy
            // heading, not a colour one.
            item { SectionHeader(stringResource(R.string.settings_section_privacy_lock)) }
            item {
                // Checked at composition, not cached: someone can add or remove their
                // screen lock in phone settings and come straight back here.
                val canLock = remember { canUseDeviceLock(context) }

                ListItem(
                    leadingContent = { Icon(Icons.Outlined.Lock, contentDescription = null) },
                    headlineContent = { Text(stringResource(R.string.settings_app_lock)) },
                    supportingContent = {
                        Text(
                            if (canLock) {
                                stringResource(R.string.settings_app_lock_detail)
                            } else {
                                // Says what to do about it. A disabled switch with no
                                // explanation reads as a broken feature.
                                stringResource(R.string.settings_app_lock_unavailable)
                            },
                        )
                    },
                    trailingContent = {
                        Switch(
                            checked = state.appLockEnabled && canLock,
                            enabled = canLock,
                            onCheckedChange = viewModel::onAppLockChanged,
                            colors = shelfieSwitchColors(),
                        )
                    },
                )
            }

            // Folders are managed where they are used, in the Find tab: long press
            // one to select it, then delete. A second list of the same folders here,
            // with different delete behaviour, meant two places to learn and two
            // places to keep correct.

            item { SectionHeader(stringResource(R.string.settings_section_data)) }
            item {
                ListItem(
                    leadingContent = { Icon(Icons.Outlined.Backup, contentDescription = null) },
                    headlineContent = { Text(stringResource(R.string.settings_backup_title)) },
                    supportingContent = { Text(stringResource(R.string.settings_backup_detail)) },
                    trailingContent = {
                        TextButton(
                            enabled = !transferWorking,
                            onClick = { backupLauncher.launch(backupFilename) },
                        ) {
                            Text(stringResource(R.string.settings_backup_cta))
                        }
                    },
                )
            }
            item {
                ListItem(
                    leadingContent = { Icon(Icons.Outlined.Restore, contentDescription = null) },
                    headlineContent = {
                        Text(stringResource(R.string.settings_restore_org_title))
                    },
                    supportingContent = {
                        Text(stringResource(R.string.settings_restore_org_detail))
                    },
                    trailingContent = {
                        TextButton(
                            enabled = !transferWorking,
                            onClick = {
                                restoreOrganizationLauncher.launch(
                                    arrayOf("application/json", "text/json", "text/plain"),
                                )
                            },
                        ) {
                            Text(stringResource(R.string.settings_restore_org_cta))
                        }
                    },
                )
            }
            item {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.settings_export_title)) },
                    supportingContent = {
                        Text(stringResource(R.string.settings_export_detail))
                    },
                    trailingContent = {
                        TextButton(onClick = { exportLauncher.launch(exportFilename) }) {
                            Text(stringResource(R.string.settings_export_cta))
                        }
                    },
                )
            }
            item {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.settings_privacy_title)) },
                    supportingContent = {
                        Column {
                            Text(stringResource(R.string.settings_privacy_detail))
                            Text(
                                text = stringResource(R.string.settings_privacy_no_network),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    trailingContent = {
                        TextButton(onClick = { context.openPrivacyPolicy() }) {
                            Text(stringResource(R.string.settings_privacy_cta))
                        }
                    },
                )
            }



            /*
             * Collapsed by default, and phrased as a question rather than as
             * "Diagnostics / Last error".
             *
             * The old version put raw state names and a stack-trace-ish error string
             * on screen permanently. That was invaluable while chasing a silent OCR
             * failure — the app carries no crash reporting by design, so an
             * unreported failure is an invisible one — but for someone whose app is
             * working it reads as "something is broken and you cannot tell what".
             * The information is kept; it just no longer greets everybody.
             */
            item {
                ListItem(
                    modifier = Modifier.clickable { diagnosticsExpanded = !diagnosticsExpanded },
                    headlineContent = {
                        Text(stringResource(R.string.settings_diag_section))
                    },
                    supportingContent = { Text(state.healthSummary()) },
                    trailingContent = {
                        Icon(
                            imageVector = if (diagnosticsExpanded) {
                                Icons.Outlined.ExpandLess
                            } else {
                                Icons.Outlined.ExpandMore
                            },
                            contentDescription = null,
                        )
                    },
                )
            }

            if (diagnosticsExpanded) {
                item {
                    ListItem(
                        headlineContent = {
                            Text(stringResource(R.string.settings_diag_technical))
                        },
                        supportingContent = {
                            Column {
                                Text(state.stateCounts.joinToString("  ") { "${it.state.name}=${it.count}" })
                                state.lastError?.let { error ->
                                    Text(
                                        text = stringResource(
                                            R.string.settings_diag_last_error_value,
                                            error,
                                        ),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        },
                    )
                }
                item {
                    Row {
                        TextButton(onClick = viewModel::onRetryFailed) {
                            Text(stringResource(R.string.settings_diag_retry))
                        }
                        TextButton(
                            onClick = {
                                clipboard.setText(AnnotatedString(viewModel.diagnosticsText()))
                                copyRequested = true
                            },
                        ) {
                            Text(stringResource(R.string.settings_diag_copy))
                        }
                    }
                }
            }

            item { SectionHeader(stringResource(R.string.settings_section_about)) }
            item {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.settings_about_title)) },
                    supportingContent = { Text(stringResource(R.string.settings_about_detail)) },
                )
            }

            item {
                ListItem(
                    leadingContent = {
                        Icon(Icons.Outlined.StarBorder, contentDescription = null)
                    },
                    headlineContent = { Text(stringResource(R.string.settings_rate_title)) },
                    supportingContent = { Text(stringResource(R.string.settings_rate_detail)) },
                    trailingContent = {
                        TextButton(onClick = { context.openPlayStoreReviews() }) {
                            Text(stringResource(R.string.settings_rate_cta))
                        }
                    },
                )
            }
        }

        SnackbarHost(hostState = snackbarHostState)
    }
}

@Composable
private fun PurchaseCard(state: SettingsUiState, onPurchase: (android.app.Activity) -> Unit) {
    val context = LocalContext.current

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when {
                state.quota.isUnlimited || state.billing is BillingState.Owned -> {
                    Text(stringResource(R.string.settings_unlocked_title), style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = stringResource(R.string.settings_unlocked_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                else -> {
                    Text(
                        text = stringResource(R.string.settings_purchase_title),
                        style = MaterialTheme.typography.titleMedium,
                    )

                    // The prompt only appears when there is something concrete to
                    // gain, rather than nagging on a timer.
                    Text(
                        text = if (state.quota.hasHeldBackItems) {
                            pluralStringResource(
                                R.plurals.settings_purchase_held_back,
                                state.quota.heldBack,
                                state.quota.heldBack,
                            )
                        } else {
                            pluralStringResource(
                                R.plurals.settings_purchase_free_tier,
                                IndexingQuota.FREE_INDEX_LIMIT,
                                IndexingQuota.FREE_INDEX_LIMIT,
                            )
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    when (val billing = state.billing) {
                        is BillingState.Available -> Button(
                            onClick = {
                                (context as? android.app.Activity)?.let(onPurchase)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.settings_purchase_cta, billing.formattedPrice))
                        }

                        BillingState.Connecting -> Text(
                            text = stringResource(R.string.settings_purchase_checking),
                            style = MaterialTheme.typography.bodySmall,
                        )

                        is BillingState.Unavailable -> Text(
                            text = stringResource(R.string.settings_purchase_unavailable),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        BillingState.Owned -> Unit
                    }
                }
            }
        }
    }
}

@Composable
private fun shelfieSwitchColors() = SwitchDefaults.colors(
    // The brand dark palette sets `outline` to the same colour as the switch track,
    // which made an unchecked switch's thumb and border vanish into the track on dark
    // theme. Pin them to a colour that always contrasts with the track instead.
    uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
    uncheckedBorderColor = MaterialTheme.colorScheme.onSurfaceVariant,
)

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, top = 8.dp),
    )
}

private fun android.content.Context.openAppSettings() {
    runCatching {
        startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
        )
    }
}

private fun android.content.Context.openPrivacyPolicy() {
    // Opens the browser, which does the networking. Shelfie itself still has no
    // network permission.
    runCatching {
        startActivity(
            Intent(Intent.ACTION_VIEW, PRIVACY_POLICY_URL.toUri())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}

/**
 * Opens the Play Store listing on its reviews section.
 *
 * Two-step by necessity. `market://` hands straight to the installed Play app,
 * which is the only way to reach the in-app rating UI; if Play is absent (an
 * emulator, a de-Googled ROM, a sideloaded build) that intent throws, so it falls
 * back to the web listing in a browser.
 *
 * `showAllReviews=true` is what lands on the ratings section rather than the top of
 * the listing.
 *
 * Note this always targets [PLAY_PACKAGE_NAME], never the running package: debug
 * builds are `com.pitchcode.shelfie.debug`, which is not on Play, so using
 * `packageName` here would reliably open a "not found" page during development.
 *
 * Shelfie still holds no INTERNET permission. Launching an intent is not
 * networking — whichever app handles it does its own.
 */
private fun android.content.Context.openPlayStoreReviews() {
    val marketIntent = Intent(
        Intent.ACTION_VIEW,
        "market://details?id=$PLAY_PACKAGE_NAME&showAllReviews=true".toUri(),
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    val webIntent = Intent(
        Intent.ACTION_VIEW,
        "https://play.google.com/store/apps/details?id=$PLAY_PACKAGE_NAME&showAllReviews=true"
            .toUri(),
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    runCatching { startActivity(marketIntent) }
        .recoverCatching { startActivity(webIntent) }
}

/** Replace with the hosted policy URL before release. */
/**
 * The hosted privacy policy.
 *
 * Served by GitHub Pages from `docs/privacy.html` in this repository, so the policy
 * lives alongside the code it describes — a claim about what the app does and the
 * code that does it cannot then drift apart unnoticed.
 *
 * Play will not review a listing without a reachable policy URL.
 */
private const val PRIVACY_POLICY_URL =
    "https://pitch-code.github.io/Screenshot-Second-Brain/privacy.html"

/**
 * The release application id, which is what Play knows about.
 *
 * Deliberately a constant rather than `context.packageName`, so debug builds link
 * to the real listing instead of to a package Play has never heard of.
 */
// Must equal the applicationId in app/build.gradle.kts, not the Kotlin namespace.
// Those two differ here, and getting it wrong sends Rate the app to a stranger's
// store page — which is worse than a dead link, because it looks like it worked.
private const val PLAY_PACKAGE_NAME = "com.pitchcode.shelfie"


/**
 * Plain-language health line, shown collapsed above the technical details.
 *
 * Deliberately says what the numbers *mean*. "QUOTA_HELD: 6" is accurate and
 * useless to the person reading it; "6 held back by the free limit" tells them both
 * what happened and what would change it. Terminal states are only mentioned when
 * they are non-zero, so a healthy app reads as one short reassuring sentence.
 */
@Composable
private fun SettingsUiState.healthSummary(): String {
    fun countOf(vararg states: IndexState) =
        stateCounts.filter { it.state in states }.sumOf { it.count }

    val searchable = countOf(IndexState.INDEXED)
    val working = countOf(IndexState.PENDING, IndexState.IN_PROGRESS, IndexState.FAILED)
    val held = countOf(IndexState.QUOTA_HELD)
    val unreadable = countOf(IndexState.SKIPPED)

    if (searchable == 0 && working == 0 && held == 0 && unreadable == 0) {
        return stringResource(R.string.settings_health_nothing)
    }

    val parts = buildList {
        add(pluralStringResource(R.plurals.settings_health_searchable, searchable, searchable))
        if (working > 0) {
            add(pluralStringResource(R.plurals.settings_health_reading, working, working))
        }
        if (held > 0) {
            add(pluralStringResource(R.plurals.settings_health_held, held, held))
        }
        if (unreadable > 0) {
            add(pluralStringResource(R.plurals.settings_health_unreadable, unreadable, unreadable))
        }
    }

    return parts.joinToString(" · ")
}


/** Label for a theme choice. Kept next to the picker so the two cannot drift. */
@androidx.annotation.StringRes
private fun ThemeMode.labelRes(): Int = when (this) {
    ThemeMode.SYSTEM -> R.string.settings_theme_system
    ThemeMode.LIGHT -> R.string.settings_theme_light
    ThemeMode.DARK -> R.string.settings_theme_dark
}


/**
 * Whether this phone has anything to authenticate with.
 *
 * Duplicates one call from the lock gate in `:app` rather than sharing a module for it.
 * The two ask the same question for opposite reasons — this one decides whether to
 * *offer* the setting, the gate decides whether to *enforce* it — and a new module for
 * a single library call would cost more to follow than the repetition does.
 *
 * Accepts weak biometrics or the device credential, matching the gate exactly. Asking
 * a stricter question here would hide the setting on phones where the lock works.
 */
private fun canUseDeviceLock(context: android.content.Context): Boolean =
    BiometricManager.from(context).canAuthenticate(
        BiometricManager.Authenticators.BIOMETRIC_WEAK or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL,
    ) == BiometricManager.BIOMETRIC_SUCCESS
