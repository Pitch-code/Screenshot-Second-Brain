package com.shelfie.feature.detail

import android.content.IntentSender
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.shelfie.core.classify.EntityExtractor
import com.shelfie.core.classify.ExtractedEntities
import com.shelfie.core.classify.UserRuleKeyword
import com.shelfie.core.classify.UserRuleKeywordValidation
import com.shelfie.core.media.MAX_USER_NOTE_LENGTH
import com.shelfie.core.media.ReminderNotificationAvailability
import com.shelfie.core.media.ReminderPreset
import com.shelfie.core.media.ReminderScheduler
import com.shelfie.core.media.ImageSharePreparation
import com.shelfie.core.media.RuleMatchPreview
import com.shelfie.core.media.ScreenshotDeleter
import com.shelfie.core.media.ScreenshotImageSharer
import com.shelfie.core.media.ScreenshotMetadata
import com.shelfie.core.media.ScreenshotMetadataReader
import com.shelfie.core.media.ScreenshotRepository
import com.shelfie.core.media.ScreenshotSelection
import com.shelfie.core.media.reminderTargetEpochSeconds
import com.shelfie.core.model.Folder
import com.shelfie.core.model.FolderIcon
import com.shelfie.core.model.Screenshot
import com.shelfie.core.model.ScreenshotCategory
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Detail state holder.
 *
 * Takes the screenshot id through [load] rather than from navigation arguments,
 * so the sheet can be rendered as an overlay on top of the shelf. Routing detail
 * as its own destination would blank the screen behind the scrim.
 */
@HiltViewModel
class DetailViewModel @Inject constructor(
    private val repository: ScreenshotRepository,
    private val metadataReader: ScreenshotMetadataReader,
    private val reminderScheduler: ReminderScheduler,
    private val imageSharer: ScreenshotImageSharer,
    deleter: ScreenshotDeleter,
) : ViewModel() {

    /**
     * Deletion, delegated to the same controller the shelf and the Find tab use.
     *
     * Not reimplemented here. A two-stage delete with a system confirmation, a soft
     * delete that has to be reverted when the user declines, and a trash request so
     * undo can restore the file is exactly the logic that rots when it exists twice.
     */
    val selection = ScreenshotSelection(repository, deleter, imageSharer, viewModelScope)

    private val screenshotId = MutableStateFlow<Long?>(null)
    private val text = MutableStateFlow<String?>(null)
    private val metadata = MutableStateFlow<ScreenshotMetadata?>(null)
    private val rulePreviewKeyword = MutableStateFlow("")
    private val localState = MutableStateFlow(DetailLocalState())

    /**
     * Debounced because typing should not issue a Room query for every character.
     * Loading is emitted immediately, while category rows remain independently
     * clickable, so a preview can never block a one-off move.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val rulePreview: StateFlow<RulePreviewUiState> = rulePreviewKeyword
        .flatMapLatest { rawKeyword ->
            val validation = UserRuleKeyword.validate(rawKeyword)
            if (!validation.isValid) {
                flowOf<RulePreviewUiState>(RulePreviewUiState.Invalid(validation))
            } else {
                flow<RulePreviewUiState> {
                    emit(RulePreviewUiState.Loading(validation.normalized))
                    delay(RULE_PREVIEW_DEBOUNCE_MILLIS)
                    val preview = try {
                        repository.previewRuleMatches(validation.normalized)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Throwable) {
                        null
                    }
                    emit(
                        preview?.let { RulePreviewUiState.Ready(it) }
                            ?: RulePreviewUiState.Unavailable(validation.normalized),
                    )
                }
            }
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = RulePreviewUiState.Invalid(UserRuleKeyword.validate("")),
        )

    @OptIn(ExperimentalCoroutinesApi::class)
    val uiState: StateFlow<DetailUiState> = screenshotId
        .flatMapLatest { id ->
            if (id == null) {
                flowOf(DetailUiState(isLoading = true))
            } else {
                combine(
                    repository.observeScreenshot(id),
                    text,
                    repository.observeFolders(),
                    metadata,
                    localState,
                ) { screenshot, recognisedText, folders, fileFacts, local ->
                    DetailUiState(
                        screenshot = screenshot,
                        text = recognisedText,
                        metadata = fileFacts,
                        // Re-extracted on the fly rather than stored: it is cheap
                        // on a single string, and an improved extractor then
                        // benefits every existing screenshot with no migration.
                        entities = recognisedText?.let(EntityExtractor::extract)
                            ?: ExtractedEntities.Empty,
                        folders = folders,
                        isLoading = screenshot == null,
                        noteDraft = local.noteDraft,
                        savedNote = local.savedNote,
                        isNoteReady = local.isNoteReady,
                        isNoteSaving = local.isNoteSaving,
                        isKeepSaving = local.isKeepSaving,
                        isReminderSaving = local.isReminderSaving,
                        message = local.message,
                    )
                }
            }
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = DetailUiState(isLoading = true),
        )

    /**
     * Loads data only when the requested screenshot id changes.
     *
     * This deliberately does not record an open. [DetailViewModel] is Activity-scoped
     * and can survive a viewer dismissal, while each new ScreenshotViewer composition
     * is a new presentation even for the same id. Presentation owns that event.
     */
    fun load(id: Long) {
        if (!isNewScreenshotDataLoad(screenshotId.value, id)) return

        screenshotId.value = id
        text.value = null
        metadata.value = null
        rulePreviewKeyword.value = ""
        localState.value = DetailLocalState()

        viewModelScope.launch {
            val screenshot = repository.observeScreenshot(id).firstOrNull()
            if (screenshotId.value == id) {
                val saved = screenshot?.userNote.orEmpty()
                localState.update {
                    it.copy(
                        noteDraft = saved,
                        savedNote = saved,
                        isNoteReady = true,
                    )
                }
            }
        }
        viewModelScope.launch {
            val recognisedText = repository.textFor(id)
            if (screenshotId.value == id) text.value = recognisedText
        }
    }

    /** Builds a read-only original-image Sharesheet payload for this screenshot. */
    suspend fun prepareImageShare(id: Long): ImageSharePreparation =
        imageSharer.prepare(listOf(id))

    /** Records one explicit full-screen viewer presentation, independent of data caching. */
    fun recordViewerOpen(id: Long) {
        viewModelScope.launch {
            try {
                repository.recordOpened(id)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                // Usage tracking must never prevent the screenshot from opening.
            }
        }
    }

    /**
     * Loads the file facts, on first opening the details panel.
     *
     * Not part of [load], because it is a MediaStore query and the overwhelming
     * majority of opens never expand details. It deliberately does not record an
     * additional open.
     */
    fun loadMetadata() {
        if (metadata.value != null) return
        val id = screenshotId.value ?: return

        viewModelScope.launch {
            val mediaStoreId = repository.observeScreenshot(id).firstOrNull()?.mediaStoreId
                ?: return@launch
            val loaded = runCatching { metadataReader.read(mediaStoreId) }.getOrNull()
            if (screenshotId.value == id) metadata.value = loaded
        }
    }

    fun onNoteChanged(note: String) {
        localState.update {
            it.copy(
                noteDraft = limitNoteDraft(note),
                message = null,
            )
        }
    }

    fun saveNote() {
        val id = screenshotId.value ?: return
        val current = localState.value
        if (!current.isNoteReady || current.isNoteSaving) return
        val note = current.noteDraft.takeIf { it.isNotBlank() }

        localState.update { it.copy(isNoteSaving = true, message = null) }
        viewModelScope.launch {
            val saved = try {
                repository.setUserNote(id, note)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                false
            }
            if (screenshotId.value != id) return@launch

            localState.update {
                if (saved) {
                    val persisted = note.orEmpty()
                    it.copy(
                        noteDraft = persisted,
                        savedNote = persisted,
                        isNoteSaving = false,
                        message = if (note == null) {
                            DetailMessage.NOTE_CLEARED
                        } else {
                            DetailMessage.NOTE_SAVED
                        },
                    )
                } else {
                    it.copy(isNoteSaving = false, message = DetailMessage.NOTE_SAVE_FAILED)
                }
            }
        }
    }

    fun clearNote() {
        val id = screenshotId.value ?: return
        val current = localState.value
        if (!current.isNoteReady || current.isNoteSaving) return

        localState.update { it.copy(isNoteSaving = true, message = null) }
        viewModelScope.launch {
            val cleared = try {
                repository.setUserNote(id, null)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                false
            }
            if (screenshotId.value != id) return@launch

            localState.update {
                if (cleared) {
                    it.copy(
                        noteDraft = "",
                        savedNote = "",
                        isNoteSaving = false,
                        message = DetailMessage.NOTE_CLEARED,
                    )
                } else {
                    it.copy(isNoteSaving = false, message = DetailMessage.NOTE_SAVE_FAILED)
                }
            }
        }
    }

    fun setKept(kept: Boolean) {
        val id = screenshotId.value ?: return
        if (localState.value.isKeepSaving) return

        localState.update { it.copy(isKeepSaving = true, message = null) }
        viewModelScope.launch {
            val updated = try {
                repository.setKept(id, kept)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                false
            }
            if (screenshotId.value != id) return@launch

            localState.update {
                it.copy(
                    isKeepSaving = false,
                    message = when {
                        !updated -> DetailMessage.KEEP_SAVE_FAILED
                        kept -> DetailMessage.KEPT
                        else -> DetailMessage.KEEP_REMOVED
                    },
                )
            }
        }
    }

    /**
     * Starts a reminder only when the shared notification availability check says it
     * can be delivered. Android 13 permission and Android Settings are distinct paths.
     */
    fun onReminderPresetSelected(
        preset: ReminderPreset,
        availability: ReminderNotificationAvailability,
    ): ReminderPermissionAction {
        val action = reminderPermissionAction(availability)
        when (action) {
            ReminderPermissionAction.REQUEST_PERMISSION -> localState.update {
                it.copy(pendingReminderPreset = preset, message = null)
            }

            ReminderPermissionAction.SCHEDULE -> scheduleReminder(preset)
            ReminderPermissionAction.OPEN_SETTINGS -> localState.update {
                it.copy(
                    pendingReminderPreset = null,
                    message = DetailMessage.REMINDER_NOTIFICATIONS_DISABLED,
                )
            }
        }
        return action
    }

    fun onNotificationPermissionResult(
        granted: Boolean,
        availability: ReminderNotificationAvailability,
    ): ReminderPermissionAction? {
        val pending = localState.value.pendingReminderPreset ?: return null
        localState.update { it.copy(pendingReminderPreset = null) }
        if (!granted) {
            localState.update { it.copy(message = DetailMessage.REMINDER_PERMISSION_DENIED) }
            return null
        }

        return reminderPermissionAction(availability).also { action ->
            when (action) {
                ReminderPermissionAction.SCHEDULE -> scheduleReminder(pending)
                ReminderPermissionAction.OPEN_SETTINGS -> localState.update {
                    it.copy(message = DetailMessage.REMINDER_NOTIFICATIONS_DISABLED)
                }
                ReminderPermissionAction.REQUEST_PERMISSION -> localState.update {
                    // A granted callback should make this branch transient at most.
                    // Never schedule while the shared check still says unavailable.
                    it.copy(message = DetailMessage.REMINDER_PERMISSION_DENIED)
                }
            }
        }
    }

    private fun scheduleReminder(preset: ReminderPreset) {
        val id = screenshotId.value ?: return
        if (localState.value.isReminderSaving) return
        val now = System.currentTimeMillis() / 1_000
        val target = reminderTargetEpochSeconds(preset, now)

        localState.update { it.copy(isReminderSaving = true, message = null) }
        viewModelScope.launch {
            val scheduled = try {
                reminderScheduler.setReminder(id, target, now)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                false
            }
            if (screenshotId.value != id) return@launch

            localState.update {
                it.copy(
                    isReminderSaving = false,
                    message = if (scheduled) {
                        DetailMessage.REMINDER_SET
                    } else {
                        DetailMessage.REMINDER_SET_FAILED
                    },
                )
            }
        }
    }

    fun removeReminder() {
        val id = screenshotId.value ?: return
        if (localState.value.isReminderSaving) return

        localState.update { it.copy(isReminderSaving = true, message = null) }
        viewModelScope.launch {
            val removed = try {
                reminderScheduler.removeReminder(id)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                false
            }
            if (screenshotId.value != id) return@launch

            localState.update {
                it.copy(
                    isReminderSaving = false,
                    message = if (removed) {
                        DetailMessage.REMINDER_REMOVED
                    } else {
                        DetailMessage.REMINDER_REMOVE_FAILED
                    },
                )
            }
        }
    }

    /** Deletes the screenshot currently open through the shared deletion controller. */
    fun deleteCurrent(launch: (IntentSender) -> Unit) {
        val id = screenshotId.value ?: return
        selection.clear()
        selection.onToggle(id)
        selection.delete(launch)
    }

    fun onRuleKeywordChanged(keyword: String) {
        rulePreviewKeyword.value = keyword
    }

    /** Moves once and only then attempts an optional standing rule. */
    fun onCategoryChanged(
        category: ScreenshotCategory,
        ruleKeyword: String? = null,
    ) {
        val id = screenshotId.value ?: return
        viewModelScope.launch {
            moveManuallyThenCreateOptionalRule(
                move = { repository.setCategory(id, category) },
                createRule = ruleKeyword?.let { keyword ->
                    { repository.addRuleAndApply(keyword, category) }
                },
            )
        }
    }

    /** Files this screenshot into an existing folder, or unfiles it when null. */
    fun onFolderChanged(folderId: Long?) {
        val id = screenshotId.value ?: return
        viewModelScope.launch { repository.setFolder(id, folderId) }
    }

    /** Creates a folder and immediately files this screenshot into it. */
    fun onCreateFolderAndFile(name: String, icon: FolderIcon) {
        val id = screenshotId.value ?: return
        viewModelScope.launch {
            val folder = repository.createFolder(name, icon) ?: return@launch
            repository.setFolder(id, folder.id)
        }
    }
}

/** Kept separate so ordering and cancellation semantics are unit-testable. */
internal suspend fun moveManuallyThenCreateOptionalRule(
    move: suspend () -> Unit,
    createRule: (suspend () -> Unit)?,
) {
    move()
    if (createRule == null) return

    try {
        createRule()
    } catch (error: CancellationException) {
        // The manual write already committed. Preserve structured cancellation.
        throw error
    } catch (_: Throwable) {
        // Rule creation is an enhancement to the move, never a gate for it.
    }
}

/** Pure id gate for data loading. Viewer presentation tracking is intentionally separate. */
internal fun isNewScreenshotDataLoad(currentId: Long?, requestedId: Long): Boolean =
    currentId != requestedId

/** Applies the same hard limit before a draft can enter ViewModel state. */
internal fun limitNoteDraft(note: String): String = note.take(MAX_USER_NOTE_LENGTH)

enum class ReminderPermissionAction {
    REQUEST_PERMISSION,
    SCHEDULE,
    OPEN_SETTINGS,
}

/** Pure mapping from the shared platform check to the only valid UI action. */
fun reminderPermissionAction(
    availability: ReminderNotificationAvailability,
): ReminderPermissionAction = when (availability) {
    ReminderNotificationAvailability.AVAILABLE -> ReminderPermissionAction.SCHEDULE
    ReminderNotificationAvailability.RUNTIME_PERMISSION_REQUIRED ->
        ReminderPermissionAction.REQUEST_PERMISSION
    ReminderNotificationAvailability.APP_NOTIFICATIONS_DISABLED,
    ReminderNotificationAvailability.CHANNEL_DISABLED,
    -> ReminderPermissionAction.OPEN_SETTINGS
}

sealed interface RulePreviewUiState {
    val keyword: String

    data class Invalid(
        val validation: UserRuleKeywordValidation,
    ) : RulePreviewUiState {
        override val keyword: String = validation.normalized
    }

    data class Loading(override val keyword: String) : RulePreviewUiState
    data class Ready(val preview: RuleMatchPreview) : RulePreviewUiState {
        override val keyword: String = preview.keyword
    }

    data class Unavailable(override val keyword: String) : RulePreviewUiState
}

enum class DetailMessage {
    NOTE_SAVED,
    NOTE_CLEARED,
    NOTE_SAVE_FAILED,
    KEPT,
    KEEP_REMOVED,
    KEEP_SAVE_FAILED,
    REMINDER_SET,
    REMINDER_SET_FAILED,
    REMINDER_REMOVED,
    REMINDER_REMOVE_FAILED,
    REMINDER_PERMISSION_DENIED,
    REMINDER_NOTIFICATIONS_DISABLED,
}

private data class DetailLocalState(
    val noteDraft: String = "",
    val savedNote: String = "",
    val isNoteReady: Boolean = false,
    val isNoteSaving: Boolean = false,
    val isKeepSaving: Boolean = false,
    val isReminderSaving: Boolean = false,
    val pendingReminderPreset: ReminderPreset? = null,
    val message: DetailMessage? = null,
)

private const val RULE_PREVIEW_DEBOUNCE_MILLIS = 350L

data class DetailUiState(
    val screenshot: Screenshot? = null,
    val text: String? = null,
    val metadata: ScreenshotMetadata? = null,
    val entities: ExtractedEntities = ExtractedEntities.Empty,
    val folders: List<Folder> = emptyList(),
    val isLoading: Boolean = false,
    val noteDraft: String = "",
    val savedNote: String = "",
    val isNoteReady: Boolean = false,
    val isNoteSaving: Boolean = false,
    val isKeepSaving: Boolean = false,
    val isReminderSaving: Boolean = false,
    val message: DetailMessage? = null,
) {
    /** The folder this screenshot is filed in, if any. */
    val folder: Folder?
        get() = screenshot?.folderId?.let { id -> folders.firstOrNull { it.id == id } }

    val hasUnsavedNote: Boolean
        get() = noteDraft != savedNote
}
