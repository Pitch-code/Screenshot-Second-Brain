package com.shelfie.feature.settings

import android.net.Uri
import android.app.Activity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.shelfie.core.billing.BillingState
import com.shelfie.core.billing.PurchaseResult
import com.shelfie.core.billing.ShelfieBilling
import com.shelfie.core.classify.UserRule
import com.shelfie.core.classify.UserRuleKeyword
import com.shelfie.core.classify.UserRuleKeywordValidation
import com.shelfie.core.database.dao.IndexStateCount
import com.shelfie.core.datastore.ShelfiePreferences
import com.shelfie.core.media.IndexScheduler
import com.shelfie.core.media.IndexingQuota
import com.shelfie.core.media.QuotaState
import com.shelfie.core.media.RuleEditResult
import com.shelfie.core.media.RuleMatchPreview
import com.shelfie.core.media.ScreenshotDeleter
import com.shelfie.core.media.ScreenshotRepository
import com.shelfie.core.media.backup.OrganizationBackupFailure
import com.shelfie.core.media.backup.OrganizationBackupManager
import com.shelfie.core.media.backup.OrganizationBackupOperation
import com.shelfie.core.media.backup.OrganizationRestorePlan
import com.shelfie.core.media.backup.OrganizationRestorePreview
import com.shelfie.core.model.MediaFolder
import com.shelfie.core.model.MediaAccess
import com.shelfie.core.model.ScreenshotCategory
import com.shelfie.core.model.ThemeMode
import dagger.hilt.android.lifecycle.HiltViewModel
import com.shelfie.core.designsystem.component.UiMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val repository: ScreenshotRepository,
    private val preferences: ShelfiePreferences,
    private val billing: ShelfieBilling,
    private val quota: IndexingQuota,
    private val deleter: ScreenshotDeleter,
    private val scheduler: IndexScheduler,
    private val organizationBackupManager: OrganizationBackupManager,
) : ViewModel() {

    private val message = MutableStateFlow<UiMessage?>(null)

    /** Play's own error text, which arrives already localised. */
    private val failureText = MutableStateFlow<String?>(null)

    private val rulePreviewKeyword = MutableStateFlow("")
    private val ruleMutation = MutableStateFlow<RuleMutationUiState>(RuleMutationUiState.Idle)
    private val _organizationTransfer = MutableStateFlow<OrganizationTransferUiState>(
        OrganizationTransferUiState.Idle,
    )
    val organizationTransfer: StateFlow<OrganizationTransferUiState> = _organizationTransfer
    private var pendingRestorePlan: OrganizationRestorePlan? = null

    @OptIn(ExperimentalCoroutinesApi::class)
    val rulePreview: StateFlow<SettingsRulePreviewState> = rulePreviewKeyword
        .flatMapLatest { rawKeyword ->
            val validation = UserRuleKeyword.validate(rawKeyword)
            if (!validation.isValid) {
                flowOf<SettingsRulePreviewState>(SettingsRulePreviewState.Invalid(validation))
            } else {
                flow<SettingsRulePreviewState> {
                    emit(SettingsRulePreviewState.Loading(validation.normalized))
                    delay(RULE_PREVIEW_DEBOUNCE_MILLIS)
                    val preview = try {
                        repository.previewRuleMatches(validation.normalized)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Throwable) {
                        null
                    }
                    emit(
                        preview?.let { SettingsRulePreviewState.Ready(it) }
                            ?: SettingsRulePreviewState.Unavailable(validation.normalized),
                    )
                }
            }
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = SettingsRulePreviewState.Invalid(UserRuleKeyword.validate("")),
        )

    val state: StateFlow<SettingsUiState> = combine(
        repository.observeRules(),
        quota.state,
        billing.billingState,
        combine(
            preferences.useDynamicColor,
            preferences.themeMode,
            preferences.appLockEnabled,
        ) { dyn, mode, lock -> Appearance(dyn, mode, lock) },
        combine(message, failureText, ruleMutation) { m, f, mutation ->
            SettingsFeedback(m, f, mutation)
        },
        combine(
            repository.observeStateCounts(),
            repository.observeLastError(),
        ) { counts, error -> counts to error },
    ) { values ->
        @Suppress("UNCHECKED_CAST")
        val rules = values[0] as List<UserRule>
        val quotaState = values[1] as QuotaState
        val billingState = values[2] as BillingState
        val appearance = values[3] as Appearance
        val feedback = values[4] as SettingsFeedback
        val (counts, lastError) = values[5] as Pair<List<IndexStateCount>, String?>

        SettingsUiState(
            rules = rules,
            quota = quotaState,
            billing = billingState,
            useDynamicColor = appearance.dynamicColor,
            themeMode = appearance.themeMode,
            appLockEnabled = appearance.appLock,
            access = repository.currentAccess(),
            message = feedback.message,
            failureText = feedback.failureText,
            ruleMutation = feedback.ruleMutation,
            stateCounts = counts,
            lastError = lastError,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = SettingsUiState(),
    )

    init {
        // Also refreshes entitlement from Play, which is the restore-purchases
        // path. There is nothing for the user to tap.
        viewModelScope.launch { runCatching { billing.initialise() } }
    }

    /** Awaits WorkManager's enqueue transaction; cancellation remains cancellation. */
    private suspend fun scheduleIndexing(): Boolean = try {
        scheduler.scheduleAll()
        true
    } catch (error: CancellationException) {
        throw error
    } catch (_: Throwable) {
        false
    }

    fun onPurchase(activity: Activity) {
        viewModelScope.launch {
            when (val result = billing.purchase(activity)) {
                PurchaseResult.Success, PurchaseResult.AlreadyOwned -> {
                    // Free every held-back screenshot and let the unique worker
                    // re-index them.
                    val released = quota.releaseAll()
                    val scheduled = scheduleIndexing()
                    message.value = when {
                        !scheduled -> UiMessage.Text(R.string.settings_index_schedule_failed)
                        released > 0 -> UiMessage.Plural(
                            R.plurals.settings_purchase_reindexing,
                            released,
                            listOf(released),
                        )
                        else -> UiMessage.Text(R.string.settings_purchase_unlocked_message)
                    }
                }

                PurchaseResult.Pending ->
                    message.value = UiMessage.Text(R.string.settings_purchase_pending)

                PurchaseResult.Cancelled -> Unit

                is PurchaseResult.Failed ->
                    // Play supplies this text already localised.
                    failureText.value = result.message
            }
        }
    }

    /**
     * Redeems a developer-issued supporter code. On success it mirrors the purchase
     * path exactly: release every held-back screenshot and re-schedule indexing, so
     * a redeemed user is not left unlocked but with a half-built index.
     */
    fun onRedeemCode(code: String) {
        viewModelScope.launch {
            val accepted = runCatching { billing.redeemSupporterCode(code) }.getOrDefault(false)
            if (accepted) {
                val released = quota.releaseAll()
                val scheduled = scheduleIndexing()
                message.value = when {
                    !scheduled -> UiMessage.Text(R.string.settings_index_schedule_failed)
                    released > 0 -> UiMessage.Plural(
                        R.plurals.settings_purchase_reindexing,
                        released,
                        listOf(released),
                    )
                    else -> UiMessage.Text(R.string.settings_redeem_success)
                }
            } else {
                message.value = UiMessage.Text(R.string.settings_redeem_invalid)
            }
        }
    }

    fun onAppLockChanged(enabled: Boolean) {
        viewModelScope.launch { preferences.setAppLockEnabled(enabled) }
    }

    fun onThemeModeChanged(mode: ThemeMode) {
        viewModelScope.launch { preferences.setThemeMode(mode) }
    }

    fun onDynamicColorChanged(enabled: Boolean) {
        viewModelScope.launch { preferences.setDynamicColor(enabled) }
    }

    fun onRulePreviewKeywordChanged(keyword: String) {
        rulePreviewKeyword.value = keyword
    }

    fun onEditRule(
        ruleId: Long,
        keyword: String,
        category: ScreenshotCategory,
    ) {
        if (ruleMutation.value.isPending) return
        ruleMutation.value = RuleMutationUiState.Saving(ruleId)

        viewModelScope.launch {
            try {
                when (
                    val result = repository.editRule(
                        ruleId = ruleId,
                        keyword = keyword,
                        category = category,
                        applyToBacklog = true,
                    )
                ) {
                    is RuleEditResult.Updated -> {
                        val scheduled = result.requeuedCount == 0 || scheduleIndexing()
                        message.value = when {
                            !scheduled ->
                                UiMessage.Text(R.string.settings_index_schedule_failed)
                            result.backlogUpdatedCount > 0 -> UiMessage.Plural(
                                R.plurals.settings_rule_updated_matches,
                                result.backlogUpdatedCount,
                                listOf(result.backlogUpdatedCount),
                            )
                            else -> UiMessage.Text(R.string.settings_rule_updated)
                        }
                        ruleMutation.value = RuleMutationUiState.EditSucceeded(ruleId)
                    }

                    is RuleEditResult.InvalidKeyword -> {
                        message.value = UiMessage.Text(R.string.settings_rule_invalid)
                        ruleMutation.value = RuleMutationUiState.EditFailed(ruleId)
                    }

                    is RuleEditResult.DuplicateKeyword -> {
                        message.value = UiMessage.Text(R.string.settings_rule_duplicate)
                        ruleMutation.value = RuleMutationUiState.EditFailed(ruleId)
                    }

                    RuleEditResult.NotFound -> {
                        message.value = UiMessage.Text(R.string.settings_rule_missing)
                        ruleMutation.value = RuleMutationUiState.EditFailed(ruleId)
                    }
                }
            } catch (error: CancellationException) {
                ruleMutation.value = RuleMutationUiState.Idle
                throw error
            } catch (_: Throwable) {
                message.value = UiMessage.Text(R.string.settings_rule_save_failed)
                ruleMutation.value = RuleMutationUiState.EditFailed(ruleId)
            }
        }
    }

    fun onDeleteRule(id: Long) {
        if (ruleMutation.value.isPending) return
        ruleMutation.value = RuleMutationUiState.Deleting(id)

        viewModelScope.launch {
            try {
                val requeued = repository.removeRule(id)
                val scheduled = requeued == 0 || scheduleIndexing()
                message.value = when {
                    !scheduled -> UiMessage.Text(R.string.settings_index_schedule_failed)
                    requeued > 0 -> UiMessage.Plural(
                        R.plurals.settings_rule_deleted_requeued,
                        requeued,
                        listOf(requeued),
                    )
                    else -> UiMessage.Text(R.string.settings_rule_deleted)
                }
                ruleMutation.value = RuleMutationUiState.DeleteSucceeded(id)
            } catch (error: CancellationException) {
                ruleMutation.value = RuleMutationUiState.Idle
                throw error
            } catch (_: Throwable) {
                message.value = UiMessage.Text(R.string.settings_rule_delete_failed)
                ruleMutation.value = RuleMutationUiState.DeleteFailed(id)
            }
        }
    }

    /** Clears a terminal result after its dialog has reacted to it. */
    fun onRuleMutationResultHandled() {
        if (!ruleMutation.value.isPending) {
            ruleMutation.value = RuleMutationUiState.Idle
        }
    }

    /**
     * Re-checks ownership with Play, and reports the outcome.
     *
     * Restoration already happens automatically on launch, so this is a recovery
     * path rather than the main one: it covers a failed query, a Play Store that was
     * signed out at start-up, and the common support case of someone having bought
     * on a different Google account. Cheap to provide, and Play reviewers expect a
     * one-time purchase to have a visible restore route.
     */
    fun onRestorePurchase() {
        viewModelScope.launch {
            runCatching { billing.initialise() }

            val owned = quota.isUnlimited()
            var scheduled = true
            if (owned) {
                // Held-back rows must be released here too, or a restored user is
                // unlocked but still has an incomplete index.
                runCatching { quota.releaseAll() }
                scheduled = scheduleIndexing()
            }

            message.value = when {
                owned && !scheduled -> UiMessage.Text(R.string.settings_index_schedule_failed)
                owned -> UiMessage.Text(R.string.settings_restore_success)
                else -> UiMessage.Text(R.string.settings_restore_none)
            }
        }
    }

    // Folder deletion is not here. It lives in the Find tab, where the folders are
    // shown: long-press to select, then delete, with a confirmation that states how
    // many screenshots are inside. This KDoc outlived the function it described.

    // ------------------------------------------------------- folder scanning

    private val availableFolders = MutableStateFlow<List<MediaFolder>>(emptyList())

    /**
     * Loaded on demand rather than kept in the UI state.
     *
     * Listing folders walks the entire image table, so doing it eagerly would cost
     * every user a full scan just for opening Settings.
     */
    fun onLoadFolders() {
        viewModelScope.launch {
            availableFolders.value = repository.availableFolders()
        }
    }

    fun onFoldersChosen(folderKeys: Set<String>) {
        viewModelScope.launch {
            repository.setChosenFolders(folderKeys)
            val scheduled = scheduleIndexing()
            message.value = UiMessage.Text(
                if (scheduled) R.string.settings_folders_saved
                else R.string.settings_folders_schedule_failed,
            )
        }
    }

    val folderPickerState: StateFlow<FolderPickerState> = combine(
        availableFolders,
        repository.observeChosenFolders(),
    ) { available, chosen ->
        FolderPickerState(available = available, chosen = chosen)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = FolderPickerState(),
    )

    // ------------------------------------------------ organization portability

    fun onBackupOrganization(uri: Uri) {
        if (_organizationTransfer.value is OrganizationTransferUiState.Working) return
        _organizationTransfer.value = OrganizationTransferUiState.Working
        viewModelScope.launch {
            when (val result = organizationBackupManager.backupTo(uri)) {
                is OrganizationBackupOperation.Success -> {
                    val saved = result.value
                    message.value = UiMessage.Text(
                        R.string.settings_backup_saved,
                        listOf(saved.folders, saved.rules, saved.items, saved.skippedItems),
                    )
                }
                is OrganizationBackupOperation.Failure ->
                    message.value = organizationFailureMessage(result.reason)
            }
            _organizationTransfer.value = OrganizationTransferUiState.Idle
        }
    }

    fun onPreviewOrganizationRestore(uri: Uri) {
        if (_organizationTransfer.value is OrganizationTransferUiState.Working) return
        pendingRestorePlan = null
        _organizationTransfer.value = OrganizationTransferUiState.Working
        viewModelScope.launch {
            when (val result = organizationBackupManager.previewRestore(uri)) {
                is OrganizationBackupOperation.Success -> {
                    pendingRestorePlan = result.value
                    _organizationTransfer.value = OrganizationTransferUiState.Preview(
                        result.value.summary,
                    )
                }
                is OrganizationBackupOperation.Failure -> {
                    message.value = organizationFailureMessage(result.reason)
                    _organizationTransfer.value = OrganizationTransferUiState.Idle
                }
            }
        }
    }

    fun onCancelOrganizationRestore() {
        pendingRestorePlan = null
        _organizationTransfer.value = OrganizationTransferUiState.Idle
    }

    fun onConfirmOrganizationRestore() {
        val plan = pendingRestorePlan ?: return
        if (_organizationTransfer.value !is OrganizationTransferUiState.Preview) return
        _organizationTransfer.value = OrganizationTransferUiState.Working
        viewModelScope.launch {
            when (val result = organizationBackupManager.applyRestore(plan)) {
                is OrganizationBackupOperation.Success -> {
                    val restored = result.value
                    message.value = UiMessage.Text(
                        R.string.settings_restore_org_done,
                        listOf(
                            restored.itemsUpdated,
                            restored.foldersCreated,
                            restored.rulesCreated,
                            restored.conflicts,
                            restored.unmatched + restored.ambiguous,
                        ),
                    )
                }
                is OrganizationBackupOperation.Failure ->
                    message.value = organizationFailureMessage(result.reason)
            }
            pendingRestorePlan = null
            _organizationTransfer.value = OrganizationTransferUiState.Idle
        }
    }

    private fun organizationFailureMessage(
        failure: OrganizationBackupFailure,
    ): UiMessage.Text = UiMessage.Text(
        when (failure) {
            OrganizationBackupFailure.TOO_LARGE -> R.string.settings_backup_too_large
            OrganizationBackupFailure.INVALID_OR_UNSUPPORTED ->
                R.string.settings_backup_invalid
            OrganizationBackupFailure.INCOMPLETE_RULE_MUTATION ->
                R.string.settings_backup_rule_pending
            OrganizationBackupFailure.CANNOT_READ,
            OrganizationBackupFailure.CANNOT_WRITE,
            -> R.string.settings_backup_failed
        },
    )

    // Rules are created where a wrong category is noticed, through the explicit
    // recognised-text section in the viewer's Move dialog. Settings manages the
    // persisted list and previews edits against the same safe matcher.

    /** Plain-text export of the index, written by the caller to a chosen file. */
    suspend fun buildExport(): String = repository.exportIndex()

    /** Requeues everything that failed, for after a fix or a permission change. */
    fun onRetryFailed() {
        viewModelScope.launch {
            val requeued = repository.requeueFailed()
            message.value = UiMessage.Text(R.string.settings_diag_retry_done, listOf(requeued))
        }
    }

    /** Plain-text diagnostics, for pasting into a bug report. */
    fun diagnosticsText(): String = with(state.value) {
        buildString {
            appendLine("Shelfie diagnostics")
            appendLine("access=$access")
            appendLine("indexed=${quota.indexed} heldBack=${quota.heldBack}")
            stateCounts.forEach { appendLine("${it.state}=${it.count}") }
            appendLine("lastError=${lastError ?: "none"}")
        }
    }

    fun onMessageShown() {
        message.update { null }
        failureText.update { null }
    }
}

sealed interface SettingsRulePreviewState {
    val keyword: String

    data class Invalid(
        val validation: UserRuleKeywordValidation,
    ) : SettingsRulePreviewState {
        override val keyword: String = validation.normalized
    }

    data class Loading(override val keyword: String) : SettingsRulePreviewState
    data class Ready(val preview: RuleMatchPreview) : SettingsRulePreviewState {
        override val keyword: String = preview.keyword
    }

    data class Unavailable(override val keyword: String) : SettingsRulePreviewState
}

private const val RULE_PREVIEW_DEBOUNCE_MILLIS = 350L

data class FolderPickerState(
    val available: List<MediaFolder> = emptyList(),
    val chosen: Set<String> = emptySet(),
)

sealed interface OrganizationTransferUiState {
    data object Idle : OrganizationTransferUiState
    data object Working : OrganizationTransferUiState
    data class Preview(val summary: OrganizationRestorePreview) : OrganizationTransferUiState
}

sealed interface RuleMutationUiState {
    val isPending: Boolean
        get() = this is Saving || this is Deleting

    data object Idle : RuleMutationUiState
    data class Saving(val ruleId: Long) : RuleMutationUiState
    data class EditSucceeded(val ruleId: Long) : RuleMutationUiState
    data class EditFailed(val ruleId: Long) : RuleMutationUiState
    data class Deleting(val ruleId: Long) : RuleMutationUiState
    data class DeleteSucceeded(val ruleId: Long) : RuleMutationUiState
    data class DeleteFailed(val ruleId: Long) : RuleMutationUiState
}

internal fun RuleMutationUiState.closesEditDialog(ruleId: Long?): Boolean =
    this is RuleMutationUiState.EditSucceeded && this.ruleId == ruleId

internal fun RuleMutationUiState.closesDeleteDialog(ruleId: Long?): Boolean =
    this is RuleMutationUiState.DeleteSucceeded && this.ruleId == ruleId

data class SettingsUiState(
    val rules: List<UserRule> = emptyList(),

    val quota: QuotaState = QuotaState(),
    val billing: BillingState = BillingState.Connecting,
    /** Matches ShelfiePreferences.useDynamicColor's own default, so the switch does
     *  not render checked for a frame before the stored value arrives. */
    val useDynamicColor: Boolean = false,
    val themeMode: ThemeMode = ThemeMode.Default,
    val appLockEnabled: Boolean = false,
    val access: MediaAccess = MediaAccess.DENIED,
    val message: UiMessage? = null,
    val failureText: String? = null,
    val ruleMutation: RuleMutationUiState = RuleMutationUiState.Idle,
    val stateCounts: List<IndexStateCount> = emptyList(),
    val lastError: String? = null,
)


/**
 * The three appearance-and-access preferences, combined before entering the state.
 *
 * Grouped because `combine` accepts a limited number of sources and the settings state
 * was already at that limit. A named type rather than a Triple so the destructuring at
 * the call site cannot silently swap two booleans.
 */
private data class SettingsFeedback(
    val message: UiMessage?,
    val failureText: String?,
    val ruleMutation: RuleMutationUiState,
)

private data class Appearance(
    val dynamicColor: Boolean,
    val themeMode: ThemeMode,
    val appLock: Boolean,
)
