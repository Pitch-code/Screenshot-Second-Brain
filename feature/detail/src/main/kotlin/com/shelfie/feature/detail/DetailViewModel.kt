package com.shelfie.feature.detail

import android.content.IntentSender
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.shelfie.core.classify.EntityExtractor
import com.shelfie.core.classify.ExtractedEntities
import com.shelfie.core.classify.UserRuleKeyword
import com.shelfie.core.classify.UserRuleKeywordValidation
import com.shelfie.core.media.RuleMatchPreview
import com.shelfie.core.media.ScreenshotDeleter
import com.shelfie.core.media.ScreenshotMetadata
import com.shelfie.core.media.ScreenshotMetadataReader
import com.shelfie.core.media.ScreenshotRepository
import com.shelfie.core.media.ScreenshotSelection
import com.shelfie.core.model.Folder
import com.shelfie.core.model.FolderIcon
import com.shelfie.core.model.Screenshot
import com.shelfie.core.model.ScreenshotCategory
import dagger.hilt.android.lifecycle.HiltViewModel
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
import kotlinx.coroutines.launch
import javax.inject.Inject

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
    deleter: ScreenshotDeleter,
) : ViewModel() {

    /**
     * Deletion, delegated to the same controller the shelf and the Find tab use.
     *
     * Not reimplemented here. A two-stage delete with a system confirmation, a soft
     * delete that has to be reverted when the user declines, and a trash request so
     * undo can restore the file is exactly the logic that rots when it exists twice —
     * which is why [ScreenshotSelection] was extracted in the first place. This screen
     * gets the behaviour by using it, not by copying it.
     */
    val selection = ScreenshotSelection(repository, deleter, viewModelScope)

    private val screenshotId = MutableStateFlow<Long?>(null)
    private val text = MutableStateFlow<String?>(null)
    private val metadata = MutableStateFlow<ScreenshotMetadata?>(null)
    private val rulePreviewKeyword = MutableStateFlow("")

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
                ) { screenshot, recognisedText, folders, fileFacts ->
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
                    )
                }
            }
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = DetailUiState(isLoading = true),
        )

    fun load(id: Long) {
        if (screenshotId.value == id) return

        screenshotId.value = id
        text.value = null
        metadata.value = null
        rulePreviewKeyword.value = ""
        viewModelScope.launch { text.value = repository.textFor(id) }
    }

    /**
     * Loads the file facts, on first opening the details panel.
     *
     * Not part of [load], because it is a MediaStore query and the overwhelming
     * majority of opens never expand details — paying for it on every tap of a
     * screenshot would be a query per tap for something usually unseen.
     */
    fun loadMetadata() {
        if (metadata.value != null) return
        val id = screenshotId.value ?: return

        viewModelScope.launch {
            val mediaStoreId = repository.observeScreenshot(id).firstOrNull()?.mediaStoreId
                ?: return@launch
            metadata.value = runCatching { metadataReader.read(mediaStoreId) }.getOrNull()
        }
    }

    /**
     * Deletes the screenshot currently open.
     *
     * Routed through [selection] so this behaves identically to deleting from a grid:
     * the row is soft-deleted at once, the file is moved to the system bin rather than
     * destroyed, and declining the system dialog restores both.
     *
     * The selection is cleared first because this screen only ever acts on one
     * screenshot, and a stale id left over from a previous open would otherwise be
     * deleted alongside it.
     *
     * @param launch shows the system's delete confirmation, which Android requires for
     *   media this app did not create.
     */
    fun deleteCurrent(launch: (IntentSender) -> Unit) {
        val id = screenshotId.value ?: return
        selection.clear()
        selection.onToggle(id)
        selection.delete(launch)
    }

    fun onRuleKeywordChanged(keyword: String) {
        rulePreviewKeyword.value = keyword
    }

    /**
     * Moves this screenshot once and only then attempts an optional standing rule.
     *
     * The MANUAL Room write is the primary action. Optional DataStore creation and
     * its backlog sweep happen afterward, so their failure or cancellation cannot
     * make the category tap disappear.
     */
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

    /**
     * Creates a folder and immediately files this screenshot into it.
     *
     * One step rather than two, because the user only reached this dialog in order
     * to move *this* screenshot — creating an empty folder and leaving them to move
     * it themselves would be a pointless extra tap.
     */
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

private const val RULE_PREVIEW_DEBOUNCE_MILLIS = 350L

data class DetailUiState(
    val screenshot: Screenshot? = null,
    val text: String? = null,
    val metadata: ScreenshotMetadata? = null,
    val entities: ExtractedEntities = ExtractedEntities.Empty,
    val folders: List<Folder> = emptyList(),
    val isLoading: Boolean = false,
) {
    /** The folder this screenshot is filed in, if any. */
    val folder: Folder?
        get() = screenshot?.folderId?.let { id -> folders.firstOrNull { it.id == id } }
}
