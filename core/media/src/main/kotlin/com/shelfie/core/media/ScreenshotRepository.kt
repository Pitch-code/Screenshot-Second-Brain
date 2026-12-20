package com.shelfie.core.media

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.map
import com.shelfie.core.classify.ScreenshotClassifier
import com.shelfie.core.classify.UserRule
import com.shelfie.core.classify.UserRuleKeyword
import com.shelfie.core.classify.UserRuleKeywordValidation
import com.shelfie.core.database.IndexRecoveryBarrier
import com.shelfie.core.database.dao.CategoryCount
import com.shelfie.core.database.dao.FolderCount
import com.shelfie.core.database.dao.IndexStateCount
import com.shelfie.core.database.dao.SQL_ID_CHUNK
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.database.entity.newFolderEntity
import com.shelfie.core.database.entity.toDomain
import com.shelfie.core.datastore.PendingRuleMutation
import com.shelfie.core.datastore.RuleMutationOperation
import com.shelfie.core.datastore.RuleUpdateResult
import com.shelfie.core.datastore.ShelfiePreferences
import com.shelfie.core.datastore.StoredRule
import com.shelfie.core.datastore.UserRuleStore
import com.shelfie.core.model.Folder
import com.shelfie.core.model.FolderIcon
import com.shelfie.core.model.FolderWithCount
import com.shelfie.core.model.IndexProgress
import com.shelfie.core.model.IndexTier
import com.shelfie.core.model.MediaAccess
import com.shelfie.core.model.MediaFolder
import com.shelfie.core.model.Screenshot
import com.shelfie.core.model.ScreenshotCategory
import com.shelfie.core.model.ScreenshotSource
import com.shelfie.core.model.SearchSpec
import com.shelfie.core.model.ShelfFilter
import com.shelfie.core.model.ShelfSortOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Coordinates MediaStore discovery with the local index.
 *
 * The reconcile step is what makes screenshot detection reliable. A
 * ContentObserver callback is only ever a hint: it is not delivered while the
 * process is dead, and OEM skins drop events. So the persisted watermark is the
 * real source of truth, and every entry point — app start, observer callback,
 * periodic worker — simply asks "what is newer than the watermark".
 */
@Singleton
class ScreenshotRepository @Inject constructor(
    private val dao: ScreenshotDao,
    private val mediaStore: MediaStoreScreenshotSource,
    private val preferences: ShelfiePreferences,
    private val ruleStore: UserRuleStore,
    private val accessChecker: MediaAccessChecker,
    private val recoveryBarrier: IndexRecoveryBarrier,
    private val ruleMutationCoordinator: RuleMutationCoordinator,
    private val deleter: ScreenshotDeleter,
) {

    // ------------------------------------------------------------------ paging

    /** The shelf feed for a given filter and ordering. */
    fun pagedShelf(
        filter: ShelfFilter = ShelfFilter.All,
        sort: ShelfSortOrder = ShelfSortOrder.Default,
    ): Flow<PagingData<Screenshot>> = pager { dao.pagedShelf(filter, sort) }

    /**
     * Ranked text and structured search. Returns null only when [spec] has neither
     * searchable text nor a structured filter.
     *
     * Date arithmetic happens here, outside SQL, and the cutoff is passed to Room
     * as a bound argument.
     */
    fun search(
        spec: SearchSpec,
        nowEpochSeconds: Long = System.currentTimeMillis() / 1_000,
    ): Flow<PagingData<Screenshot>>? {
        if (!spec.hasCriteria) return null
        val cutoff = spec.dateRange.cutoffEpochSeconds(nowEpochSeconds)
        return pager { checkNotNull(dao.search(spec, cutoff)) }
    }

    private fun pager(
        source: () -> androidx.paging.PagingSource<Int, ScreenshotEntity>,
    ): Flow<PagingData<Screenshot>> = Pager(
        config = PagingConfig(
            // A screen holds roughly 15 tiles, so a 60-item page keeps several
            // screens buffered while never pulling 5,000 rows into memory.
            pageSize = 60,
            prefetchDistance = 30,
            initialLoadSize = 60,
            enablePlaceholders = false,
        ),
        pagingSourceFactory = source,
    ).flow.map { data -> data.map(ScreenshotEntity::toDomain) }

    // ------------------------------------------------------------------ detail

    fun observeScreenshot(id: Long): Flow<Screenshot?> =
        dao.observeById(id).map { it?.toDomain() }

    /** The recognised text, for the detail sheet. */
    suspend fun textFor(id: Long): String? = dao.textFor(id)

    /** Records one open after the caller de-duplicates repeated loads of the same id. */
    suspend fun recordOpened(
        id: Long,
        openedAt: Long = System.currentTimeMillis() / 1_000,
    ): Boolean = dao.recordOpened(id, openedAt) == 1

    /** Saves a local note. Blank text is represented as no note. */
    suspend fun setUserNote(id: Long, note: String?): Boolean {
        require(note == null || note.length <= MAX_USER_NOTE_LENGTH) {
            "Screenshot notes are limited to $MAX_USER_NOTE_LENGTH characters"
        }
        val persisted = note?.takeIf { it.isNotBlank() }
        return dao.setUserNote(id, persisted) == 1
    }

    /** Keep excludes only age-based cleanup; it does not alter other review groups. */
    suspend fun setKept(id: Long, kept: Boolean): Boolean = dao.setKept(id, kept) == 1

    /**
     * Applies a manual re-categorisation.
     *
     * Also clears any folder, because picking a category is the user saying "this
     * belongs there instead" — leaving it filed would make the choice appear to
     * have been ignored, since folders take precedence in the UI.
     */
    suspend fun setCategory(id: Long, category: ScreenshotCategory) {
        dao.setCategory(id, category)
    }

    // ----------------------------------------------------------------- folders

    fun observeFolders(): Flow<List<Folder>> =
        dao.observeFolders().map { rows -> rows.map { it.toDomain() } }

    /**
     * Folders with how many screenshots each holds.
     *
     * Mapped to the domain type here so the database row shape stays inside the
     * data layer and callers never touch [FolderCount].
     */
    fun observeFolderCounts(): Flow<List<FolderWithCount>> =
        dao.observeFolderCounts().map { rows ->
            rows.map { row ->
                FolderWithCount(
                    folder = Folder(
                        id = row.folderId,
                        name = row.name,
                        icon = FolderIcon.fromNameOrDefault(row.icon),
                    ),
                    count = row.count,
                )
            }
        }

    /**
     * Creates a folder, or returns the existing one with the same name.
     *
     * Idempotent by design: a double tap on "Create" must not produce two folders
     * that look identical. Uniqueness is enforced by the database's `name_key`
     * index, so this cannot race — the INSERT is ignored and the existing row is
     * read back.
     */
    suspend fun createFolder(
        rawName: String,
        icon: FolderIcon = FolderIcon.FOLDER,
        nowSeconds: Long = System.currentTimeMillis() / 1000,
    ): Folder? {
        if (!Folder.isValidName(rawName)) return null

        val entity = newFolderEntity(rawName, icon, nowSeconds)
        val id = dao.insertFolder(entity)

        // -1 means the unique index rejected it: a folder with this name is already
        // there, which is a success from the user's point of view.
        val row = if (id == -1L) dao.folderByNameKey(entity.nameKey) else entity.copy(id = id)
        return row?.toDomain()
    }

    /** Files a screenshot into a folder, or clears it when [folderId] is null. */
    suspend fun setFolder(id: Long, folderId: Long?) = dao.setFolder(id, folderId)

    /**
     * Files several screenshots at once, or clears their folder when null.
     *
     * Chunked for the same reason the prune is: a large selection would otherwise
     * bind more parameters than SQLite allows on older devices.
     */
    suspend fun setFolderForAll(ids: List<Long>, folderId: Long?) {
        ids.chunked(SQL_ID_CHUNK).forEach { chunk -> dao.setFolderForIds(chunk, folderId) }
    }

    /** Re-categorises several screenshots at once, clearing any folder. */
    suspend fun setCategoryForAll(ids: List<Long>, category: ScreenshotCategory) {
        ids.chunked(SQL_ID_CHUNK).forEach { chunk -> dao.setCategoryForIds(chunk, category) }
    }

    /** Deletes a folder; its screenshots return to their owned categories. */
    suspend fun deleteFolder(id: Long) = dao.deleteFolder(id)

    // ------------------------------------------------------------------- rules

    fun observeRules(): Flow<List<UserRule>> = ruleStore.rules.map { stored ->
        stored.map(::toUserRule)
    }

    /**
     * Counts matching live, unfiled UNSORTED screenshots without touching them.
     *
     * OCR transcripts can be large, so previews inspect only the newest
     * [RULE_PREVIEW_SCAN_LIMIT] eligible rows and report when more rows were left
     * unscanned. Equivalent existing rules are returned separately: Detail must not
     * present creation as a harmless backlog operation when Settings already owns the
     * keyword. Existing owners are deliberately not included in [matchingCount].
     */
    suspend fun previewRuleMatches(keyword: String): RuleMatchPreview? {
        val normalized = UserRuleKeyword.normalizeIfValid(keyword) ?: return null

        return withContext(Dispatchers.Default) {
            val existingRules = ruleStore.current()
                .filter { UserRuleKeyword.areEquivalent(it.keyword, normalized) }
                .map(::toUserRule)
            val rows = dao.idTextForCategoryPreview(
                category = ScreenshotCategory.NOT_SORTED,
                limit = RULE_PREVIEW_SCAN_LIMIT + 1,
            )
            val isLimited = rows.size > RULE_PREVIEW_SCAN_LIMIT
            val sampled = rows.take(RULE_PREVIEW_SCAN_LIMIT)
            val rule = UserRule(
                id = PREVIEW_RULE_ID,
                keyword = normalized,
                category = ScreenshotCategory.NOT_SORTED,
            )
            RuleMatchPreview(
                keyword = normalized,
                matchingCount = rule.selectMatchingIds(
                    sampled.map { it.id to it.text },
                ).size,
                scannedCount = sampled.size,
                isLimited = isLimited,
                existingRules = existingRules,
            )
        }
    }

    /** Creates a genuinely new rule without sweeping the uncategorised backlog. */
    suspend fun addRule(keyword: String, category: ScreenshotCategory): StoredRule? {
        val normalized = UserRuleKeyword.normalizeIfValid(keyword) ?: return null

        return ruleMutationCoordinator.withRuleLock {
            recoverPendingRuleMutationLocked()
            addRuleLocked(normalized, category, applyToBacklog = false)?.rule
        }
    }

    /**
     * Creates a genuinely new rule and applies it to the existing NOT_SORTED backlog.
     *
     * An equivalent rule, including a legacy collision, is rejected atomically by
     * DataStore. Detail cannot silently repoint an existing durable id; Settings edit
     * is the only route that can change a rule's destination.
     */
    suspend fun addRuleAndApply(keyword: String, category: ScreenshotCategory): Int {
        val normalized = UserRuleKeyword.normalizeIfValid(keyword) ?: return 0

        return ruleMutationCoordinator.withRuleLock {
            recoverPendingRuleMutationLocked()
            addRuleLocked(normalized, category, applyToBacklog = true)?.backlogUpdated ?: 0
        }
    }

    /** The caller must hold [RuleMutationCoordinator]'s rule lock. */
    private suspend fun addRuleLocked(
        keyword: String,
        category: ScreenshotCategory,
        applyToBacklog: Boolean,
    ): RuleAddResult? {
        val stored = ruleStore.add(keyword, category) ?: return null
        ruleMutationCoordinator.markRulesChanged()

        val backlogUpdated = if (applyToBacklog) {
            applyRuleToUnsortedBacklogLocked(toUserRule(stored))
        } else {
            0
        }
        return RuleAddResult(stored, backlogUpdated)
    }

    /**
     * Edits a durable rule and reconciles its Room-owned rows under the rule lock.
     *
     * DataStore writes a durable pending marker atomically with every semantic edit.
     * Room is then repaired idempotently and only then is the marker cleared. A
     * case/canonical-equivalent display edit has no ownership effect and therefore
     * does not clear values or requeue rows.
     */
    suspend fun editRule(
        ruleId: Long,
        keyword: String,
        category: ScreenshotCategory,
        applyToBacklog: Boolean = false,
    ): RuleEditResult {
        val validation = UserRuleKeyword.validate(keyword)
        if (!validation.isValid) return RuleEditResult.InvalidKeyword(validation)

        return ruleMutationCoordinator.withRuleLock {
            val recoveredBeforeEdit = recoverPendingRuleMutationLocked()
            when (val updated = ruleStore.update(ruleId, validation.normalized, category)) {
                is RuleUpdateResult.InvalidKeyword ->
                    RuleEditResult.InvalidKeyword(updated.validation)

                is RuleUpdateResult.DuplicateKeyword ->
                    RuleEditResult.DuplicateKeyword(updated.existingRuleId)

                RuleUpdateResult.NotFound -> RuleEditResult.NotFound

                is RuleUpdateResult.Updated -> {
                    val requeued = updated.pendingMutation?.let { pending ->
                        // Advance immediately after the durable rule definition changes.
                        // If Room throws, stale in-process indexers still revalidate and
                        // the durable marker remains for startup recovery.
                        ruleMutationCoordinator.markRulesChanged()
                        reconcilePendingRuleMutationLocked(pending)
                    } ?: 0
                    val backlogUpdated = if (applyToBacklog) {
                        applyRuleToUnsortedBacklogLocked(toUserRule(updated.rule))
                    } else {
                        0
                    }
                    RuleEditResult.Updated(
                        rule = toUserRule(updated.rule),
                        requeuedCount = recoveredBeforeEdit + requeued,
                        backlogUpdatedCount = backlogUpdated,
                    )
                }
            }
        }
    }

    /**
     * Applies a rule to screenshots already sitting in NOT_SORTED.
     *
     * Deliberately scoped to live, unfiled NOT_SORTED rows. A rule is the user's firm
     * instruction, but replaying it across the whole library could overwrite a category
     * or folder the user chose directly. The DAO repeats both ownership predicates at
     * update time, closing the gap between discovery and assignment.
     *
     * The caller must hold [RuleMutationCoordinator]'s rule lock.
     */
    private suspend fun applyRuleToUnsortedBacklogLocked(rule: UserRule): Int {
        if (!rule.enabled || !rule.keywordValidation.isValid) return 0
        val rows = dao.idTextForCategory(ScreenshotCategory.NOT_SORTED).map { it.id to it.text }
        val matchingIds = withContext(Dispatchers.Default) {
            rule.selectMatchingIds(rows)
        }
        if (matchingIds.isEmpty()) return 0

        var updated = 0
        matchingIds.chunked(SQL_ID_CHUNK).forEach { chunk ->
            updated += dao.setCategoryForRule(
                ids = chunk,
                category = rule.category,
                ruleId = rule.id,
                classifierVersion = ScreenshotClassifier.VERSION,
            )
        }
        return updated
    }

    /**
     * Replays an interrupted DataStore-to-Room rule edit and clears its marker.
     * Safe to call at every foreground/worker preparation and before each mutation.
     */
    suspend fun recoverPendingRuleMutation(): Int =
        ruleMutationCoordinator.withRuleLock { recoverPendingRuleMutationLocked() }

    /** The caller must hold [RuleMutationCoordinator]'s rule lock. */
    private suspend fun recoverPendingRuleMutationLocked(): Int {
        val pending = ruleStore.pendingMutation() ?: return 0
        ruleMutationCoordinator.markRulesChanged()
        return reconcilePendingRuleMutationLocked(pending)
    }

    /** The caller must hold [RuleMutationCoordinator]'s rule lock. */
    private suspend fun reconcilePendingRuleMutationLocked(
        pending: PendingRuleMutation,
    ): Int {
        val reconciled = when (pending.operation) {
            RuleMutationOperation.REPOINT -> dao.repointRuleAndRequeue(
                ruleId = pending.ruleId,
                category = pending.category,
                classifierVersion = ScreenshotClassifier.VERSION,
            )
        }
        check(ruleStore.clearPendingMutation(pending)) {
            "Reconciled rule mutation marker changed before it could be cleared"
        }
        return reconciled
    }

    /**
     * Removes a rule after releasing only rows that it owns back to the automatic
     * queue. Database-first ordering avoids permanently orphaning owned rows if the
     * preference write fails; the surviving rule can safely classify them again.
     */
    suspend fun removeRule(id: Long): Int = ruleMutationCoordinator.withRuleLock {
        recoverPendingRuleMutationLocked()
        val requeued = dao.clearRuleAndRequeue(id)
        ruleStore.remove(id)
        ruleMutationCoordinator.markRulesChanged()
        requeued
    }

    /** Loads rules and their generation atomically for one indexing batch. */
    suspend fun currentRuleSnapshot(): RuleSnapshot =
        ruleMutationCoordinator.withRuleLock {
            RuleSnapshot(
                rules = ruleStore.current().map(::toUserRule),
                generation = ruleMutationCoordinator.generation(),
            )
        }

    suspend fun currentRules(): List<UserRule> = ruleStore.current().map(::toUserRule)

    private fun toUserRule(rule: StoredRule) = UserRule(
        id = rule.id,
        keyword = rule.keyword,
        category = rule.category,
        enabled = rule.enabled,
    )

    private data class RuleAddResult(
        val rule: StoredRule,
        val backlogUpdated: Int,
    )

    // ------------------------------------------------------------------ export

    /**
     * Plain-text dump of the index, for the "Export my data" setting.
     *
     * Exists to satisfy the access and portability rights described in the
     * privacy policy. Since nothing is held on a server, exporting is entirely
     * local and there is no request for anyone to process.
     */
    suspend fun exportIndex(): String = buildString {
        appendLine("Shelfie index export")
        appendLine("Generated: ${java.time.Instant.now()}")
        appendLine()

        val rows = dao.exportRows()
        appendLine("${rows.size} screenshots")
        appendLine()

        rows.forEach { row ->
            appendLine("---")
            appendLine("Name: ${row.displayName}")
            appendLine("Date added (epoch seconds): ${row.dateAdded}")
            appendLine("Category: ${row.category}")
            row.primaryValue?.let { appendLine("Key value: $it") }
            row.userNote?.let { appendLine("Local note: $it") }
            appendLine("Text:")
            appendLine(row.text.orEmpty().ifBlank { "(no text recognised)" })
            appendLine()
        }
    }

    // ---------------------------------------------------------------- progress

    fun observeProgress(): Flow<IndexProgress> = dao.observeProgressCounts().map { counts ->
        IndexProgress(
            indexed = counts.indexedCount,
            total = counts.total,
            outstanding = counts.outstanding,
            tier = if (counts.outstanding <= 0) IndexTier.IDLE else IndexTier.BACKLOG,
        )
    }

    fun observeCategoryCounts(): Flow<List<CategoryCount>> = dao.observeCategoryCounts()

    /**
     * Diagnostics.
     *
     * The state distribution alone identifies a systematic indexing failure
     * without any logging, which matters because this app ships with no crash
     * reporting or analytics of any kind.
     */
    fun observeStateCounts(): Flow<List<IndexStateCount>> = dao.observeStateCounts()

    fun observeLastError(): Flow<String?> = dao.observeLastError()

    /** Requeues failed and skipped rows, e.g. after a fix or a permission change. */
    suspend fun requeueFailed(): Int = dao.requeueFailed()

    /** Requeues indexed rows so a changed text pipeline is applied to them. */
    suspend fun requeueAllIndexed(): Int = dao.requeueAllIndexed()

    /**
     * A handful of screenshots to show on a folder or category card.
     *
     * Loaded per card as it scrolls into view rather than joined into the counts
     * query. A top-N-per-group query is awkward in SQLite and would fetch previews
     * for every category whether or not it is on screen; this way an unopened Find
     * tab costs nothing and a visible card costs one indexed lookup.
     */
    suspend fun previews(filter: ShelfFilter, limit: Int): List<Screenshot> = when (filter) {
        is ShelfFilter.InFolder -> dao.folderPreviews(filter.folderId, limit)
        is ShelfFilter.Category -> dao.categoryPreviews(filter.category, limit)
        // Other filters are not browsable as cards, so there is nothing to preview.
        else -> emptyList()
    }.map { it.toDomain() }

    /**
     * Ids of live screenshots plus hidden confirmation/finalization retries in these
     * folders. They must remain reachable after caller loss or a Room failure.
     */
    suspend fun screenshotIdsInFolders(folderIds: List<Long>): List<Long> =
        if (folderIds.isEmpty()) emptyList() else dao.screenshotIdsInFolders(folderIds)

    /**
     * Finalizes screenshots before removing any owning folder row.
     *
     * A partial cross-store outcome is a hard gate: folders and their selection
     * remain actionable for retry. If every screenshot is finalized, folder removal
     * is attempted separately and reported rather than being mistaken for success.
     */
    suspend fun finalizeFolderDeletion(
        folderIds: List<Long>,
        screenshotIds: List<Long>,
    ): FolderPermanentDeletionResult {
        val outcome = try {
            deleter.finalizeDeletion(screenshotIds)
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: Throwable) {
            PermanentDeletionOutcome(
                failedCount = screenshotIds.distinct().size,
                hiddenForRetryCount = screenshotIds.distinct().size,
                infrastructureFailure = error.message ?: error::class.simpleName,
            )
        }
        if (!outcome.isComplete) {
            return FolderPermanentDeletionResult.FinalizationFailed(outcome)
        }

        return try {
            deleteFolders(folderIds)
            FolderPermanentDeletionResult.Completed(outcome)
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: Throwable) {
            FolderPermanentDeletionResult.FolderRemovalFailed(
                outcome = outcome,
                reason = error.message,
            )
        }
    }

    /**
     * Deletes several folders, returning their screenshots to their categories.
     *
     * One folder at a time because each [ScreenshotDao.deleteFolder] is already
     * transactional in the order that matters — assignments cleared before the row
     * goes, so a failure part way through can never leave a screenshot pointing at a
     * folder that no longer exists, which would hide it from both views.
     */
    suspend fun deleteFolders(ids: List<Long>) {
        ids.forEach { dao.deleteFolder(it) }
    }

    /**
     * Records a pipeline-level error not attributable to one screenshot.
     *
     * Attached to the newest row so the existing diagnostics card surfaces it. The
     * app ships with no crash reporting by design, so an error with nowhere to go
     * is an error the user can never report and I can never see.
     */
    suspend fun recordGlobalError(message: String) {
        val newest = runCatching { dao.newestRowId() }.getOrNull() ?: return
        runCatching { dao.setLastError(newest, message) }
    }

    /** How many screenshots Limited Mode can currently see. */
    fun observePickedCount(): Flow<Int> = dao.observePickedCount()

    fun observeTotalCount(): Flow<Int> = dao.observeTotalCount()

    fun currentAccess(): MediaAccess = accessChecker.current()

    /**
     * Discovers screenshots newer than the stored watermark and inserts them as
     * PENDING. Returns how many new rows were added.
     *
     * Idempotent: re-running reports no additions because insertion ignores the
     * unique MediaStore ids already present.
     */
    suspend fun discoverNew(limit: Int = 0): Int {
        if (!accessChecker.canReadAnyMedia()) return 0

        val watermark = currentWatermark()
        val found = mediaStore.queryScreenshotsSince(watermark, limit, chosenFolders())
        if (found.isEmpty()) return 0

        val inserted = insertDiscovered(found)

        // Advance after a successful write attempt, including an all-duplicate scan:
        // seeing the rows proves the watermark may safely move past them.
        found.maxOfOrNull { it.dateAdded }?.let { preferences.advanceWatermark(it) }

        return inserted
    }

    /**
     * Discovers the entire library, ignoring the watermark.
     *
     * The watermark-based [discoverNew] can only ever find screenshots *newer*
     * than what is already stored. Since the first pass deliberately seeds the
     * newest batch, the watermark immediately jumps to the newest screenshot on
     * the device and every later watermark scan matches nothing — leaving the
     * whole backlog permanently undiscovered.
     *
     * This is a cursor walk with no image work, so it is cheap enough to run on
     * every background pass.
     */
    suspend fun discoverAll(): Int {
        if (!accessChecker.canReadAnyMedia()) return 0

        val found = mediaStore.queryScreenshotsSince(
            sinceDateAddedSeconds = 0,
            limit = 0,
            includeFolders = chosenFolders(),
        )
        if (found.isEmpty()) return 0

        val inserted = insertDiscovered(found)
        found.maxOfOrNull { it.dateAdded }?.let { preferences.advanceWatermark(it) }
        return inserted
    }

    // ------------------------------------------------------------ folder choice

    /**
     * Folders the user has opted into, or an empty set.
     *
     * Read on each discovery pass rather than cached, so ticking a folder takes
     * effect on the next scan without needing a restart.
     */
    private suspend fun chosenFolders(): Set<String> =
        runCatching { preferences.extraFolders.first() }.getOrDefault(emptySet())

    /** Every image folder on the device, with counts. Backs the folder picker. */
    suspend fun availableFolders(): List<MediaFolder> =
        runCatching { mediaStore.queryFolders() }.getOrDefault(emptyList())

    fun observeChosenFolders(): Flow<Set<String>> = preferences.extraFolders

    /**
     * Saves the folder choice and rediscovers immediately.
     *
     * The rediscovery matters: without it, newly included folders would only appear
     * after some later background pass, and the setting would look broken.
     */
    suspend fun setChosenFolders(folderKeys: Set<String>) {
        preferences.setExtraFolders(folderKeys)
        runCatching { discoverAll() }
    }

    /**
     * Removes rows whose underlying image no longer exists on the device.
     *
     * Compares the app's own known ids against what MediaStore still reports, rather
     * than the other way round: the app knows about far fewer images than the device
     * holds, so this direction binds a handful of parameters instead of tens of
     * thousands.
     *
     * ### Two guards, both of which prevent deleting a user's index
     *
     * **Full access only.** Under Android 14's partial access, MediaStore reports
     * only the handful of images the user hand-picked. Every other row would then
     * look deleted, and the app would wipe an index built while full access was
     * granted. A permission downgrade must never destroy data.
     *
     * **Never act on an empty result.** A `SecurityException` mid-query returns an
     * empty set, which is indistinguishable from "the gallery is empty". Treating
     * that as "everything was deleted" would clear the whole library on a transient
     * failure.
     */
    private suspend fun pruneDeletedFiles(): PruneResult {
        val access = accessChecker.current()

        // Checked here as well as inside the decision, and not redundantly: without
        // this the next line would walk the device's entire image table before the
        // answer was thrown away.
        if (access != MediaAccess.FULL) return PruneResult()

        val liveIds = runCatching { mediaStore.queryAllImageIds() }.getOrDefault(emptySet())
        val known = runCatching { dao.allMediaStoreIds() }.getOrDefault(emptyList())

        // A confirmation-staged MediaStore row has an unknown system outcome after
        // process loss. Restore it only when a full MediaStore query proves the file
        // still exists. Missing staged rows remain hidden and are pruned below, so a
        // confirmed deletion can never flash back into visibility.
        val stagedRestored = if (liveIds.isNotEmpty()) {
            val restorableIds = runCatching { dao.confirmationStagedRows() }
                .getOrDefault(emptyList())
                .filter { row ->
                    row.source == ScreenshotSource.MEDIA_STORE &&
                        row.mediaStoreId in liveIds
                }
                .map { it.id }
            runCatching { dao.restoreConfirmationStaged(restorableIds) }.getOrDefault(0)
        } else {
            0
        }

        val missing = ReconcileDecisions.idsToRemove(access, liveIds, known)
        val removed = if (missing.isEmpty()) {
            0
        } else {
            runCatching { deleter.removeMissingMediaRows(missing) }.getOrDefault(0)
        }
        return PruneResult(removed = removed, stagingRestored = stagedRestored)
    }

    private data class PruneResult(
        val removed: Int = 0,
        val stagingRestored: Int = 0,
    )

    /** Records a diagnostic message against one screenshot. */
    suspend fun recordError(id: Long, message: String) = dao.setLastError(id, message)

    /**
     * Forced rescan, for the manual refresh control.
     *
     * Ignores the watermark entirely and reports what it found, because the whole
     * point of a refresh the user pressed is to bypass every optimisation that
     * might be the reason things look stale — and then to say plainly whether it
     * worked. Discovery failures are returned rather than swallowed.
     */
    suspend fun forceRescan(): RescanResult = runCatching {
        if (!accessChecker.canReadAnyMedia()) return RescanResult.NoAccess

        val before = dao.totalCount()
        discoverAll()
        val after = dao.totalCount()

        // Pruning belongs here as much as discovery does. Refresh previously only
        // ever added, so a user who deleted screenshots from their gallery and
        // pressed refresh saw nothing happen — the app had no way to notice a
        // deletion outside the six-hourly reconcile.
        val prune = pruneDeletedFiles()

        RescanResult.Completed(
            added = (after - before).coerceAtLeast(0),
            removed = prune.removed,
        )
    }.getOrElse { error ->
        // Cancellation is not a failure to report; it means the screen went away.
        if (error is kotlinx.coroutines.CancellationException) throw error
        RescanResult.Failed(error.message ?: error::class.simpleName ?: "unknown error")
    }

    /** How many screenshots Shelfie knows about, searchable or not. */
    suspend fun discoveredCount(): Int = dao.discoveredCount()

    /**
     * True when any of these is filed in a folder.
     *
     * Drives whether the move picker offers "Remove from folder": offering it for a
     * selection that is not in any folder is an action that would visibly do nothing.
     */
    suspend fun anyFiled(ids: List<Long>): Boolean =
        ids.chunked(SQL_ID_CHUNK).any { chunk -> dao.filedCount(chunk) > 0 }

    /**
     * Seeds the very first batch: the newest [limit] screenshots regardless of
     * watermark, so the shelf has content within seconds of first launch.
     *
     * Deliberately does not advance the watermark. This runs before the backlog has
     * been seen, so recording "the newest screenshot on the device" as the high-water
     * mark here is what would make every later watermark scan match nothing —
     * [discoverAll] exists to walk the rest.
     */
    suspend fun discoverNewest(limit: Int): Int {
        if (!accessChecker.canReadAnyMedia()) return 0

        val found = mediaStore.queryNewest(limit, chosenFolders())
        if (found.isEmpty()) return 0

        return insertDiscovered(found)
    }

    /**
     * Rows awaiting indexing, newest first.
     *
     * Recovery must finish before selection. Otherwise a later worker could run
     * recovery after another caller has claimed a row and reset that active claim.
     */
    suspend fun nextPending(limit: Int): List<ScreenshotEntity> {
        recoveryBarrier.awaitRecovery()
        return dao.nextPending(limit)
    }

    /**
     * Removes rows whose underlying file has been deleted elsewhere and expires
     * hidden rows after the shelf/Find undo-retention period.
     *
     * Expiry runs even without MediaStore permission because picker-owned copies
     * live in Shelfie's private storage. Reporting stays truthful: a no-access run
     * is only "skipped" when it performed no local expiry either.
     */
    suspend fun reconcile(nowSeconds: Long = System.currentTimeMillis() / 1000): ReconcileReport {
        // Expiry is deliberately outcome-based. A failed private-file deletion is
        // retained for retry but cannot prevent full discovery or missing-file prune.
        val expiry = deleter.purgeExpired(nowSeconds - RECOVERY_WINDOW_SECONDS)
        val expiryFailureCount = expiry.failedCount +
            if (expiry.infrastructureFailure != null && expiry.failedCount == 0) 1 else 0

        if (!accessChecker.canReadAnyMedia()) {
            if (
                expiry.removedCount == 0 &&
                expiryFailureCount == 0 &&
                expiry.restoredRowIds.isEmpty()
            ) {
                return ReconcileReport.Skipped
            }

            preferences.setLastReconcileAt(nowSeconds)
            return ReconcileReport.Completed(
                discovered = 0,
                pruned = 0,
                purged = expiry.removedCount,
                purgeFailed = expiryFailureCount,
                purgeHidden = expiry.hiddenForRetryCount,
                stagingRestored = expiry.restoredRowIds.size,
            )
        }

        // Full scan, not watermark-based: this is the safety net that finds
        // anything earlier passes missed. It always runs, even after partial expiry.
        val discovered = discoverAll()
        val prune = pruneDeletedFiles()

        preferences.setLastReconcileAt(nowSeconds)
        return ReconcileReport.Completed(
            discovered = discovered,
            pruned = prune.removed,
            purged = expiry.removedCount,
            purgeFailed = expiryFailureCount,
            purgeHidden = expiry.hiddenForRetryCount,
            stagingRestored = expiry.restoredRowIds.size + prune.stagingRestored,
        )
    }

    /**
     * Newest known MediaStore timestamp, clamped to now.
     *
     * The clamp is not paranoia, and it is not optional — see
     * [ReconcileDecisions.clampWatermark] for what an unclamped watermark does to
     * discovery.
     */
    private suspend fun currentWatermark(
        nowSeconds: Long = System.currentTimeMillis() / 1000,
    ): Long = ReconcileDecisions.clampWatermark(
        newestDateAdded = runCatching { dao.newestDateAdded() }.getOrNull(),
        nowSeconds = nowSeconds,
    )

    /**
     * Inserts only rows Shelfie does not already know and returns the true number of
     * additions. A full MediaStore scan therefore reports zero when nothing changed,
     * so reconciliation does not keep re-scheduling an empty indexing run.
     */
    private suspend fun insertDiscovered(found: List<MediaStoreScreenshot>): Int =
        dao.insertDiscoveredAll(found.map { it.toPendingEntity() })
            .count { rowId -> rowId > 0L }

    private fun MediaStoreScreenshot.toPendingEntity() = ScreenshotEntity(
        mediaStoreId = mediaStoreId,
        uri = uri,
        displayName = displayName,
        relativePath = relativePath,
        dateAdded = dateAdded,
        sizeBytes = sizeBytes,
        width = width,
        height = height,
    )

    private companion object {
        /** A preview is informative without loading an arbitrarily large OCR corpus. */
        const val RULE_PREVIEW_SCAN_LIMIT = 2_000
        const val PREVIEW_RULE_ID = 0L

        /** Shelf/Find hidden-row retention, after the immediate undo offer expires. */
        const val RECOVERY_WINDOW_SECONDS = 30L * 24 * 60 * 60
    }
}

/** Maximum UTF-16 character count accepted for a local screenshot note. */
const val MAX_USER_NOTE_LENGTH = 500

/** Rules and the process generation captured under the same mutation lock. */
data class RuleSnapshot(
    val rules: List<UserRule>,
    val generation: Long,
)

/** Result of a bounded, non-mutating rule match preview. */
data class RuleMatchPreview(
    val keyword: String,
    val matchingCount: Int,
    val scannedCount: Int,
    val isLimited: Boolean,
    /** Equivalent durable rules, kept separate from unowned backlog matches. */
    val existingRules: List<UserRule> = emptyList(),
) {
    /** A review warning, not a rejection: the user may intentionally want breadth. */
    val isBroad: Boolean
        get() = isLimited || matchingCount >= BROAD_RULE_MATCH_THRESHOLD

    private companion object {
        const val BROAD_RULE_MATCH_THRESHOLD = 50
    }
}

/** Cross-store result exposed to rule-management UI and tests. */
sealed interface RuleEditResult {
    data class Updated(
        val rule: UserRule,
        val requeuedCount: Int,
        val backlogUpdatedCount: Int,
    ) : RuleEditResult

    data class InvalidKeyword(
        val validation: UserRuleKeywordValidation,
    ) : RuleEditResult

    data class DuplicateKeyword(
        val existingRuleId: Long,
    ) : RuleEditResult

    data object NotFound : RuleEditResult
}

sealed interface FolderPermanentDeletionResult {
    data class Completed(
        val outcome: PermanentDeletionOutcome,
    ) : FolderPermanentDeletionResult

    data class FinalizationFailed(
        val outcome: PermanentDeletionOutcome,
    ) : FolderPermanentDeletionResult

    data class FolderRemovalFailed(
        val outcome: PermanentDeletionOutcome,
        val reason: String?,
    ) : FolderPermanentDeletionResult
}

sealed interface ReconcileReport {
    data object Skipped : ReconcileReport

    data class Completed(
        val discovered: Int,
        val pruned: Int,
        val purged: Int,
        val purgeFailed: Int = 0,
        val purgeHidden: Int = 0,
        val stagingRestored: Int = 0,
    ) : ReconcileReport
}

/**
 * Outcome of a user-triggered rescan.
 *
 * Deliberately reports the failure text: a refresh that silently does nothing is
 * exactly the experience this control exists to fix.
 */
sealed interface RescanResult {
    data class Completed(val added: Int, val removed: Int = 0) : RescanResult
    data object NoAccess : RescanResult
    data class Failed(val reason: String) : RescanResult
}
