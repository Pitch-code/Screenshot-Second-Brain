package com.shelfie.core.database.dao

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Transaction
import androidx.sqlite.db.SupportSQLiteQuery
import com.shelfie.core.database.SearchSqlQuery
import com.shelfie.core.database.OrganizationRestoreMutation
import com.shelfie.core.database.OrganizationRoomRestoreResult
import com.shelfie.core.database.ShelfQuery
import com.shelfie.core.database.entity.FolderEntity
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.database.entity.ScreenshotTextEntity
import com.shelfie.core.model.CategorySource
import com.shelfie.core.model.IndexState
import com.shelfie.core.model.ScreenshotAction
import com.shelfie.core.model.ScreenshotCategory
import com.shelfie.core.model.SearchSpec
import com.shelfie.core.model.ShelfFilter
import com.shelfie.core.model.ShelfSortOrder
import kotlinx.coroutines.flow.Flow

@Dao
interface ScreenshotDao {

    // ---------------------------------------------------------------- writes

    /**
     * Inserts newly discovered screenshots without treating the generated `id=0` as
     * their identity. MediaStore identity lives in the unique `media_store_id`
     * index; IGNORE makes repeated full scans idempotent on that index instead of
     * sending Room's primary-key-based Upsert down a conflict/failed-update path.
     *
     * Room returns the inserted row id, or -1 for each existing row.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertDiscovered(screenshot: ScreenshotEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertDiscoveredAll(screenshots: List<ScreenshotEntity>): List<Long>

    @Query("SELECT id FROM screenshots WHERE media_store_id = :mediaStoreId LIMIT 1")
    suspend fun idForMediaStoreId(mediaStoreId: Long): Long?

    @Query("SELECT * FROM screenshots WHERE id = :id LIMIT 1")
    suspend fun entityById(id: Long): ScreenshotEntity?

    /**
     * Refreshes the durable local copy and makes an explicit picker re-import
     * visible and eligible for a fresh indexing attempt. Folder/category choices and
     * live reminder ownership are retained; a deleted row can never resurrect an old
     * reminder. Generated values and quality signals are cleared.
     */
    @Query(
        """
        UPDATE screenshots
        SET uri = :uri,
            display_name = :displayName,
            date_added = :dateAdded,
            size_bytes = :sizeBytes,
            width = :width,
            height = :height,
            local_thumbnail_path = :localThumbnailPath,
            index_state = 'PENDING',
            attempt_count = 0,
            is_deleted = 0,
            deleted_at = NULL,
            last_error = NULL,
            primary_value = NULL,
            primary_action = NULL,
            perceptual_hash = NULL,
            blur_score = NULL,
            indexed_at = NULL,
            reminder_at = CASE
                WHEN is_deleted = 1 THEN NULL
                ELSE reminder_at
            END
        WHERE media_store_id = :mediaStoreId AND source = 'PICKER'
        """,
    )
    suspend fun refreshPickerMetadata(
        mediaStoreId: Long,
        uri: String,
        displayName: String,
        dateAdded: Long,
        sizeBytes: Long,
        width: Int,
        height: Int,
        localThumbnailPath: String?,
    ): Int

    /**
     * Makes an explicit picker re-import visible and eligible again, and removes
     * OCR text derived from the previous bytes before the row is reprocessed.
     * User folder/category choices and their provenance are retained until the new
     * result is committed; MANUAL ownership remains protected during that commit.
     *
     * Returns the row as persisted after refresh. Callers must index this entity,
     * rather than the newly built picker entity whose category fields are defaults.
     */
    @Transaction
    suspend fun reactivatePicker(screenshot: ScreenshotEntity): ScreenshotEntity? {
        val id = idForMediaStoreId(screenshot.mediaStoreId) ?: return null
        val updated = refreshPickerMetadata(
            mediaStoreId = screenshot.mediaStoreId,
            uri = screenshot.uri,
            displayName = screenshot.displayName,
            dateAdded = screenshot.dateAdded,
            sizeBytes = screenshot.sizeBytes,
            width = screenshot.width,
            height = screenshot.height,
            localThumbnailPath = screenshot.localThumbnailPath,
        )
        if (updated != 1) return null
        deleteTextFor(listOf(id))
        return entityById(id)
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putText(text: ScreenshotTextEntity)

    /**
     * Persists searchable text, classification, action, and quality in one
     * transaction, but only while this caller still owns a live indexing claim.
     *
     * The guarded row update deliberately runs before the FTS insert. A missing,
     * deleted, reactivated, or otherwise superseded row returns false without
     * creating standalone searchable text. If the later FTS write fails, Room rolls
     * the row update back with the rest of this transaction.
     */
    @Transaction
    suspend fun saveIndexResult(
        screenshotId: Long,
        text: String,
        category: ScreenshotCategory,
        confidence: Float,
        categorySource: CategorySource,
        categoryScore: Float,
        categoryMargin: Float,
        matchedRuleId: Long?,
        classifierVersion: Int,
        primaryValue: String?,
        primaryAction: ScreenshotAction?,
        perceptualHash: String?,
        blurScore: Float?,
        indexedAt: Long,
    ): Boolean {
        val committed = markIndexed(
            id = screenshotId,
            category = category,
            confidence = confidence,
            categorySource = categorySource,
            categoryScore = categoryScore,
            categoryMargin = categoryMargin,
            matchedRuleId = matchedRuleId,
            classifierVersion = classifierVersion,
            primaryValue = primaryValue,
            primaryAction = primaryAction,
            perceptualHash = perceptualHash,
            blurScore = blurScore,
            indexedAt = indexedAt,
        )
        if (committed != 1) return false

        putText(ScreenshotTextEntity(screenshotId = screenshotId, text = text))
        return true
    }

    // -------------------------------------------------------------- diagnostics

    /**
     * Row counts per index state.
     *
     * This is the single most useful diagnostic in the app: the distribution alone
     * identifies the failure class without any logging. All PENDING means the
     * pipeline never ran; all FAILED points at the recogniser; all SKIPPED points
     * at image decoding; all INDEXED with no text means OCR returned nothing.
     */
    @Query(
        """
        SELECT index_state AS state, COUNT(*) AS count FROM screenshots
        WHERE is_deleted = 0
        GROUP BY index_state
        """,
    )
    fun observeStateCounts(): Flow<List<IndexStateCount>>

    @Query(
        """
        SELECT last_error FROM screenshots
        WHERE last_error IS NOT NULL
        ORDER BY id DESC LIMIT 1
        """,
    )
    fun observeLastError(): Flow<String?>

    /**
     * Commits an index result without letting stale automatic work overwrite a
     * manual move that happened after the row was claimed.
     *
     * A MANUAL result may refresh a pre-existing manual row when its category still
     * matches. If the current manual category differs, that is a newer user choice
     * and every category-owned field is retained. OCR text, quality, state, and
     * diagnostics still commit in either case.
     */
    @Query(
        """
        UPDATE screenshots
        SET index_state = 'INDEXED',
            category = CASE
                WHEN category_source = 'MANUAL'
                 AND (:categorySource != 'MANUAL' OR category != :category)
                THEN category ELSE :category END,
            category_confidence = CASE
                WHEN category_source = 'MANUAL'
                 AND (:categorySource != 'MANUAL' OR category != :category)
                THEN category_confidence ELSE :confidence END,
            category_source = CASE
                WHEN category_source = 'MANUAL'
                 AND (:categorySource != 'MANUAL' OR category != :category)
                THEN category_source ELSE :categorySource END,
            category_score = CASE
                WHEN category_source = 'MANUAL'
                 AND (:categorySource != 'MANUAL' OR category != :category)
                THEN category_score ELSE :categoryScore END,
            category_margin = CASE
                WHEN category_source = 'MANUAL'
                 AND (:categorySource != 'MANUAL' OR category != :category)
                THEN category_margin ELSE :categoryMargin END,
            matched_rule_id = CASE
                WHEN category_source = 'MANUAL'
                 AND (:categorySource != 'MANUAL' OR category != :category)
                THEN matched_rule_id ELSE :matchedRuleId END,
            classifier_version = CASE
                WHEN category_source = 'MANUAL'
                 AND (:categorySource != 'MANUAL' OR category != :category)
                THEN classifier_version ELSE :classifierVersion END,
            primary_value = CASE
                WHEN category_source = 'MANUAL'
                 AND (:categorySource != 'MANUAL' OR category != :category)
                THEN primary_value ELSE :primaryValue END,
            primary_action = CASE
                WHEN category_source = 'MANUAL'
                 AND (:categorySource != 'MANUAL' OR category != :category)
                THEN primary_action ELSE :primaryAction END,
            -- Quality is best-effort. A transient analyzer failure during a reindex
            -- must not erase a previously valid cleanup signal for unchanged bytes.
            perceptual_hash = COALESCE(:perceptualHash, perceptual_hash),
            blur_score = COALESCE(:blurScore, blur_score),
            indexed_at = :indexedAt,
            -- Clears any error from an earlier attempt. Without this a screenshot
            -- that failed once and then succeeded kept its stale error forever,
            -- and the diagnostics panel reported long-fixed problems as current.
            last_error = NULL
        WHERE id = :id
          AND is_deleted = 0
          AND index_state = 'IN_PROGRESS'
        """,
    )
    suspend fun markIndexed(
        id: Long,
        category: ScreenshotCategory,
        confidence: Float,
        categorySource: CategorySource,
        categoryScore: Float,
        categoryMargin: Float,
        matchedRuleId: Long?,
        classifierVersion: Int,
        primaryValue: String?,
        primaryAction: ScreenshotAction?,
        perceptualHash: String?,
        blurScore: Float?,
        indexedAt: Long,
    ): Int

    /**
     * Atomically claims one eligible row for indexing.
     *
     * The state predicate is part of the UPDATE, rather than a separate read, so
     * concurrent callers cannot both claim the same screenshot. A zero return
     * means another caller won, the row was deleted, or it is no longer eligible.
     *
     * Deliberately does **not** touch attempt_count. Attempts are consumed only by
     * real failures, not by starting work.
     */
    @Query(
        """
        UPDATE screenshots
        SET index_state = 'IN_PROGRESS'
        WHERE id = :id
          AND is_deleted = 0
          AND index_state IN ('PENDING', 'FAILED')
          AND attempt_count < $MAX_INDEX_ATTEMPTS
        """,
    )
    suspend fun claimForIndexing(id: Long): Int

    /** Returns an active claim to the queue without consuming a retry attempt. */
    @Query(
        """
        UPDATE screenshots
        SET index_state = 'PENDING'
        WHERE id = :id AND index_state = 'IN_PROGRESS'
        """,
    )
    suspend fun requeue(id: Long)

    /**
     * Requeues everything that previously failed, clearing the attempt counter so
     * the retry limit does not immediately block it again.
     */
    @Query(
        """
        UPDATE screenshots
        SET index_state = 'PENDING', attempt_count = 0
        WHERE index_state IN ('FAILED', 'SKIPPED')
        """,
    )
    suspend fun requeueFailed(): Int

    /** Records a diagnostic message without changing state or attempt count. */
    @Query("UPDATE screenshots SET last_error = :error WHERE id = :id")
    suspend fun setLastError(id: Long, error: String?)

    /** Records a failed attempt, with the reason, and increments the counter. */
    @Query(
        """
        UPDATE screenshots
        SET index_state = :state,
            attempt_count = attempt_count + 1,
            last_error = :error
        WHERE id = :id
        """,
    )
    suspend fun markFailed(id: Long, state: IndexState, error: String?)

    /**
     * Returns rows abandoned by an earlier process to the queue.
     *
     * [com.shelfie.core.database.IndexRecoveryBarrier] invokes this once before
     * this process can select or claim queue work. It must not be called at each
     * worker start, because a later caller could otherwise reset a claim that is
     * actively being processed in this same process.
     */
    @Query("UPDATE screenshots SET index_state = 'PENDING' WHERE index_state = 'IN_PROGRESS'")
    suspend fun requeueStaleInProgress(): Int

    /**
     * Ids of actionable screenshots filed in any of these folders.
     *
     * Live rows preserve the folder dialog's existing count. Pending permanent and
     * confirmation-staged rows are included even though hidden, because destructive
     * folder deletion must be able to retry/restore state after caller loss.
     * Ordinary undo-retention rows are not pulled into a separate destructive action.
     *
     * Not chunked, unlike the screenshot-id queries: the parameter list here is
     * folders the user created by hand, which is a number in the low tens, nowhere
     * near SQLite's limit on bound parameters.
     */
    @Query(
        """
        SELECT id FROM screenshots
        WHERE folder_id IN (:folderIds)
          AND (
            is_deleted = 0
            OR deleted_at IN (
              $PERMANENT_DELETION_PENDING_AT,
              $CONFIRMATION_STAGED_AT
            )
          )
        """,
    )
    suspend fun screenshotIdsInFolders(folderIds: List<Long>): List<Long>

    /**
     * Returns every successfully indexed row to the queue so its text is produced
     * again by the current pipeline.
     *
     * For when the extraction algorithm itself changes: the stored text is not wrong
     * in a way the app can detect, it is simply the output of an older algorithm, and
     * nothing else would ever cause it to be re-read. Deliberately narrow —
     * INDEXED only:
     *
     *  - FAILED and SKIPPED rows have no text to regenerate, and requeueing them here
     *    would quietly hand them fresh retry attempts that the failure path decided
     *    they had exhausted.
     *  - QUOTA_HELD rows were never read in the first place, and releasing them would
     *    index past the free limit.
     *
     * The attempt counter is left alone. These rows succeeded, so it is already at
     * or near zero, and resetting it would forgive genuine flakiness that the retry
     * limit exists to catch.
     */
    @Query(
        """
        UPDATE screenshots
        SET index_state = 'PENDING'
        WHERE is_deleted = 0 AND index_state = 'INDEXED'
        """,
    )
    suspend fun requeueAllIndexed(): Int

    // ------------------------------------------------ classification refresh

    /**
     * Repairs pre-provenance photo rows before text-only reclassification runs.
     *
     * Early visual fallback rows used the SQL default AUTOMATIC_TEXT and version 0.
     * Marking known visual categories here prevents empty stored text from turning
     * them into NOT_SORTED. Only live INDEXED rows are repaired; MANUAL and
     * USER_RULE ownership are intentionally excluded.
     */
    @Query(
        """
        UPDATE screenshots
        SET category_source = 'AUTOMATIC_VISUAL',
            classifier_version = :classifierVersion,
            matched_rule_id = NULL,
            category_score = 0,
            category_margin = 0
        WHERE is_deleted = 0
          AND index_state = 'INDEXED'
          AND classifier_version < :classifierVersion
          AND category IN (
            'PHOTOS', 'PETS_ANIMALS', 'VEHICLES', 'FOOD_PHOTOS',
            'NATURE_SCENERY', 'FASHION_OUTFITS', 'NOTES_PHOTO'
          )
          AND category_source IN (
            'AUTOMATIC_TEXT', 'AUTOMATIC_ENTITY', 'AUTOMATIC_VISUAL', 'UNSORTED'
          )
        """,
    )
    suspend fun normalizeLegacyVisualClassifications(classifierVersion: Int): Int

    /**
     * A bounded page of stored OCR text whose automatic classification is stale.
     * Only live INDEXED rows are eligible. INNER JOIN is deliberate: rows without
     * stored text cannot be refreshed without OCR and do not belong in this
     * classification-only path.
     */
    @Query(
        """
        SELECT s.id AS id, f.text AS text
        FROM screenshots AS s
        JOIN screenshot_text_fts AS f ON s.id = f.rowid
        WHERE s.is_deleted = 0
          AND s.index_state = 'INDEXED'
          AND s.classifier_version < :classifierVersion
          AND s.category_source NOT IN ('MANUAL', 'AUTOMATIC_VISUAL')
        ORDER BY s.id ASC
        LIMIT :limit
        """,
    )
    suspend fun nextClassificationRefreshCandidates(
        classifierVersion: Int,
        limit: Int,
    ): List<ClassificationRefreshCandidate>

    @Query(
        """
        SELECT COUNT(*)
        FROM screenshots AS s
        JOIN screenshot_text_fts AS f ON s.id = f.rowid
        WHERE s.is_deleted = 0
          AND s.index_state = 'INDEXED'
          AND s.classifier_version < :classifierVersion
          AND s.category_source NOT IN ('MANUAL', 'AUTOMATIC_VISUAL')
        """,
    )
    suspend fun classificationRefreshCandidateCount(classifierVersion: Int): Int

    /**
     * Replaces only classifier-owned columns. The live-state, ownership, and version
     * predicates repeat the selection boundary so an indexing claim, concurrent
     * manual move, visual repair, deletion, or newer refresh wins without touching
     * OCR, state, quality, folder, or file data.
     */
    @Query(
        """
        UPDATE screenshots
        SET category = :category,
            category_confidence = :confidence,
            category_source = :categorySource,
            category_score = :categoryScore,
            category_margin = :categoryMargin,
            matched_rule_id = :matchedRuleId,
            classifier_version = :classifierVersion,
            primary_value = :primaryValue,
            primary_action = :primaryAction
        WHERE id = :id
          AND is_deleted = 0
          AND index_state = 'INDEXED'
          AND classifier_version < :classifierVersion
          AND category_source NOT IN ('MANUAL', 'AUTOMATIC_VISUAL')
        """,
    )
    suspend fun updateClassificationOnly(
        id: Long,
        category: ScreenshotCategory,
        confidence: Float,
        categorySource: CategorySource,
        categoryScore: Float,
        categoryMargin: Float,
        matchedRuleId: Long?,
        classifierVersion: Int,
        primaryValue: String?,
        primaryAction: ScreenshotAction?,
    ): Int

    /**
     * Applies a manual re-categorisation in one statement. Clearing the rule id,
     * classifier evidence, and folder is part of the same atomic write as MANUAL
     * ownership, so no observer can see a half-applied choice.
     */
    @Query(
        """
        UPDATE screenshots
        SET category = :category,
            category_confidence = 1.0,
            category_source = 'MANUAL',
            matched_rule_id = NULL,
            classifier_version = 0,
            category_score = 0,
            category_margin = 0,
            folder_id = NULL
        WHERE id = :id
        """,
    )
    suspend fun setCategory(id: Long, category: ScreenshotCategory)

    /** Low-level chunk primitive. Use [softDelete] for caller-owned id lists. */
    @Query(
        """
        UPDATE screenshots
        SET is_deleted = 1,
            deleted_at = :deletedAt,
            reminder_at = NULL
        WHERE id IN (:ids)
          AND (
            deleted_at IS NULL
            OR deleted_at NOT IN (
              $LEGACY_MEDIA_TOMBSTONE_DELETED_AT,
              $PERMANENT_DELETION_PENDING_AT,
              $CONFIRMATION_STAGED_AT
            )
          )
        """,
    )
    suspend fun softDeleteChunk(ids: List<Long>, deletedAt: Long): Int

    /**
     * Hides the complete logical selection in one Room transaction.
     *
     * Chunking stays below old SQLite parameter limits. The enclosing transaction is
     * equally important: cancellation or a failing later chunk rolls every earlier
     * chunk back, so a large selection can never become partially hidden.
     */
    @Transaction
    suspend fun softDelete(ids: List<Long>, deletedAt: Long): Int {
        var updated = 0
        ids.distinct().chunked(SQL_ID_CHUNK).forEach { chunk ->
            updated += softDeleteChunk(chunk, deletedAt)
        }
        return updated
    }

    /**
     * Durable state used while a permanent operation waits for Android confirmation.
     * It is excluded from expiry and restored by maintenance if caller state is lost.
     */
    @Query(
        """
        UPDATE screenshots
        SET is_deleted = 1,
            deleted_at = $CONFIRMATION_STAGED_AT,
            reminder_at = NULL
        WHERE id IN (:ids)
          AND (
            deleted_at IS NULL
            OR deleted_at NOT IN (
              $LEGACY_MEDIA_TOMBSTONE_DELETED_AT,
              $PERMANENT_DELETION_PENDING_AT
            )
          )
        """,
    )
    suspend fun stagePermanentConfirmationChunk(ids: List<Long>): Int

    @Transaction
    suspend fun stagePermanentConfirmation(ids: List<Long>): Int {
        var updated = 0
        ids.distinct().chunked(SQL_ID_CHUNK).forEach { chunk ->
            updated += stagePermanentConfirmationChunk(chunk)
        }
        return updated
    }

    @Query(
        """
        SELECT * FROM screenshots
        WHERE is_deleted = 1 AND deleted_at = $CONFIRMATION_STAGED_AT
        ORDER BY id
        """,
    )
    suspend fun confirmationStagedRows(): List<ScreenshotEntity>

    @Query(
        """
        UPDATE screenshots
        SET is_deleted = 0,
            deleted_at = NULL,
            reminder_at = NULL,
            index_state = CASE
                WHEN index_state = 'IN_PROGRESS' THEN 'PENDING'
                ELSE index_state
            END
        WHERE id IN (:ids) AND deleted_at = $CONFIRMATION_STAGED_AT
        """,
    )
    suspend fun restoreConfirmationStagedChunk(ids: List<Long>): Int

    @Transaction
    suspend fun restoreConfirmationStaged(ids: List<Long>): Int {
        var updated = 0
        ids.distinct().chunked(SQL_ID_CHUNK).forEach { chunk ->
            updated += restoreConfirmationStagedChunk(chunk)
        }
        return updated
    }

    /** Low-level chunk primitive. Permanent deletion states are never undoable. */
    @Query(
        """
        UPDATE screenshots
        SET is_deleted = 0,
            deleted_at = NULL,
            reminder_at = NULL,
            index_state = CASE
                WHEN index_state = 'IN_PROGRESS' THEN 'PENDING'
                ELSE index_state
            END
        WHERE id IN (:ids)
          AND deleted_at NOT IN (
            $LEGACY_MEDIA_TOMBSTONE_DELETED_AT,
            $PERMANENT_DELETION_PENDING_AT,
            $CONFIRMATION_STAGED_AT
          )
        """,
    )
    suspend fun restoreChunk(ids: List<Long>): Int

    /** Atomically restores every ordinary retained row in [ids]. */
    @Transaction
    suspend fun restore(ids: List<Long>): Int {
        var updated = 0
        ids.distinct().chunked(SQL_ID_CHUNK).forEach { chunk ->
            updated += restoreChunk(chunk)
        }
        return updated
    }

    /** Marks rows non-restorable before crossing a filesystem or confirmed-media boundary. */
    @Query(
        """
        UPDATE screenshots
        SET is_deleted = 1,
            deleted_at = $PERMANENT_DELETION_PENDING_AT,
            reminder_at = NULL
        WHERE id IN (:ids)
          AND (deleted_at IS NULL OR deleted_at != $LEGACY_MEDIA_TOMBSTONE_DELETED_AT)
        """,
    )
    suspend fun markPermanentDeletionPendingChunk(ids: List<Long>): Int

    @Transaction
    suspend fun markPermanentDeletionPending(ids: List<Long>): Int {
        var updated = 0
        ids.distinct().chunked(SQL_ID_CHUNK).forEach { chunk ->
            updated += markPermanentDeletionPendingChunk(chunk)
        }
        return updated
    }

    /**
     * Restores only rows in the internal pending-finalization state.
     *
     * Callers use this after proving the picker file was not removed, or before any
     * external side effect occurred. Generic undo cannot restore this state.
     */
    @Query(
        """
        UPDATE screenshots
        SET is_deleted = 0,
            deleted_at = NULL,
            reminder_at = NULL,
            index_state = CASE
                WHEN index_state = 'IN_PROGRESS' THEN 'PENDING'
                ELSE index_state
            END
        WHERE id IN (:ids) AND deleted_at = $PERMANENT_DELETION_PENDING_AT
        """,
    )
    suspend fun restorePermanentDeletionPendingChunk(ids: List<Long>): Int

    @Transaction
    suspend fun restorePermanentDeletionPending(ids: List<Long>): Int {
        var updated = 0
        ids.distinct().chunked(SQL_ID_CHUNK).forEach { chunk ->
            updated += restorePermanentDeletionPendingChunk(chunk)
        }
        return updated
    }

    @Query(
        """
        SELECT id FROM screenshots
        WHERE id IN (:ids) AND source = 'MEDIA_STORE'
        """,
    )
    suspend fun mediaStoreRowIds(ids: List<Long>): List<Long>

    @Query(
        """
        UPDATE screenshots
        SET uri = '',
            display_name = '',
            relative_path = '',
            date_added = 0,
            size_bytes = 0,
            width = 0,
            height = 0,
            index_state = 'SKIPPED',
            category = 'NOT_SORTED',
            category_confidence = 0,
            category_source = 'UNSORTED',
            matched_rule_id = NULL,
            classifier_version = 0,
            category_score = 0,
            category_margin = 0,
            primary_value = NULL,
            primary_action = NULL,
            perceptual_hash = NULL,
            blur_score = NULL,
            indexed_at = NULL,
            attempt_count = 0,
            is_deleted = 1,
            deleted_at = $LEGACY_MEDIA_TOMBSTONE_DELETED_AT,
            local_thumbnail_path = NULL,
            last_error = NULL,
            folder_id = NULL,
            user_note = NULL,
            last_opened_at = NULL,
            open_count = 0,
            is_kept = 0,
            reminder_at = NULL
        WHERE id IN (:ids) AND source = 'MEDIA_STORE'
        """,
    )
    suspend fun markLegacyMediaTombstoneChunk(ids: List<Long>): Int

    /**
     * Converts legacy index-only removals into durable conflict tombstones.
     *
     * The unique MediaStore id remains, so discovery's conflict-ignore insert cannot
     * resurrect a file Android 10 and below could not delete. Standalone OCR is
     * removed in this same transaction. Missing-file pruning may later remove the
     * minimal row once MediaStore no longer reports the underlying file.
     */
    @Transaction
    suspend fun markLegacyMediaTombstones(ids: List<Long>): Int {
        var updated = 0
        ids.distinct().chunked(SQL_ID_CHUNK).forEach { requestedChunk ->
            val mediaIds = mediaStoreRowIds(requestedChunk)
            if (mediaIds.isNotEmpty()) {
                deleteTextFor(mediaIds)
                updated += markLegacyMediaTombstoneChunk(mediaIds)
            }
        }
        return updated
    }

    /** Rows eligible for expiry or for retrying interrupted permanent finalization. */
    @Query(
        """
        SELECT * FROM screenshots
        WHERE is_deleted = 1
          AND deleted_at != $LEGACY_MEDIA_TOMBSTONE_DELETED_AT
          AND deleted_at != $CONFIRMATION_STAGED_AT
          AND (
            deleted_at = $PERMANENT_DELETION_PENDING_AT
            OR deleted_at < :threshold
          )
        ORDER BY id
        """,
    )
    suspend fun deletedBefore(threshold: Long): List<ScreenshotEntity>

    /** Row ids for a set of MediaStore ids, so their text can be removed too. */
    @Query("SELECT id FROM screenshots WHERE media_store_id IN (:mediaStoreIds)")
    suspend fun idsForMediaStoreIds(mediaStoreIds: List<Long>): List<Long>

    /**
     * Removes screenshots whose underlying file is gone, along with their
     * recognised text.
     *
     * Takes the ids to *remove* rather than the ids to keep. The previous approach
     * bound every image id on the device into a `NOT IN (...)` clause, which meant a
     * phone with a large gallery bound tens of thousands of parameters — past
     * SQLite's limit on older versions, where it throws rather than pruning. The
     * number of rows this app knows about is always far smaller than the number of
     * images on the device, so comparing in that direction is both correct and
     * bounded.
     *
     * Deleting the FTS rows is not optional. `screenshot_text_fts` is a standalone
     * FTS4 table, not external-content, so its rows outlive the `screenshots` rows
     * that referenced them. Without this, text extracted from a deleted screenshot —
     * one-time passcodes, bank messages — stayed in the database indefinitely, which
     * contradicts the privacy policy's promise that deleting removes everything.
     */
    @Transaction
    suspend fun removeByMediaStoreIds(mediaStoreIds: List<Long>): Int {
        if (mediaStoreIds.isEmpty()) return 0

        var removed = 0
        // Chunked to stay well inside SQLite's bound-parameter limit regardless of
        // the device's SQLite version.
        mediaStoreIds.chunked(SQL_ID_CHUNK).forEach { mediaIdChunk ->
            val rowIds = idsForMediaStoreIds(mediaIdChunk)
            rowIds.chunked(SQL_ID_CHUNK).forEach { rowIdChunk ->
                deleteTextFor(rowIdChunk)
                removed += deleteScreenshotRows(rowIdChunk)
            }
        }
        return removed
    }

    // ----------------------------------------------------------------- reads

    /**
     * The shelf feed, for any combination of filter and sort order.
     *
     * A raw query rather than eight near-identical `@Query` methods: SQLite cannot
     * parameterise ORDER BY, so four sort orders across three filter shapes would
     * otherwise mean a dozen hand-maintained copies of the same SELECT. The SQL is
     * assembled by [ShelfQuery] from closed enums only — no user input reaches it,
     * and filter values are bound as arguments.
     */
    @RawQuery(observedEntities = [ScreenshotEntity::class])
    fun pagedShelfRaw(query: SupportSQLiteQuery): PagingSource<Int, ScreenshotEntity>

    /**
     * Typed entry point for the shelf feed.
     *
     * Exists so `SupportSQLiteQuery` never escapes this module — callers ask in
     * terms of a filter and a sort order, not SQL.
     */
    fun pagedShelf(
        filter: ShelfFilter,
        sort: ShelfSortOrder,
    ): PagingSource<Int, ScreenshotEntity> = pagedShelfRaw(ShelfQuery.shelf(filter, sort))

    /**
     * Ranked full-text and structured search.
     *
     * Both tables are observed: changing screenshot metadata can alter scope/date
     * membership, while replacing OCR text can alter candidates, rank, or entity
     * filters. [SearchSqlQuery] binds every runtime value.
     */
    @RawQuery(observedEntities = [ScreenshotEntity::class, ScreenshotTextEntity::class])
    fun searchRaw(query: SupportSQLiteQuery): PagingSource<Int, ScreenshotEntity>

    /** Typed entry point that keeps raw SQL inside the database module. */
    fun search(
        spec: SearchSpec,
        dateCutoffEpochSeconds: Long?,
    ): PagingSource<Int, ScreenshotEntity>? =
        SearchSqlQuery.search(spec, dateCutoffEpochSeconds)?.let(::searchRaw)

    @Query("SELECT text FROM screenshot_text_fts WHERE rowid = :screenshotId")
    suspend fun textFor(screenshotId: Long): String?

    /**
     * Records one full-screen viewer presentation in a single SQL statement. Both
     * fields change atomically, so concurrent opens cannot lose an increment.
     */
    @Query(
        """
        UPDATE screenshots
        SET last_opened_at = :openedAt,
            open_count = open_count + 1
        WHERE id = :id AND is_deleted = 0
        """,
    )
    suspend fun recordOpened(id: Long, openedAt: Long): Int

    /** Notes are local metadata; null means that no note is saved. */
    @Query("UPDATE screenshots SET user_note = :note WHERE id = :id AND is_deleted = 0")
    suspend fun setUserNote(id: Long, note: String?): Int

    /** Keep applies only to the age-based cleanup query below. */
    @Query("UPDATE screenshots SET is_kept = :kept WHERE id = :id AND is_deleted = 0")
    suspend fun setKept(id: Long, kept: Boolean): Int

    /** Persists or removes a one-time local reminder for a live screenshot. */
    @Query("UPDATE screenshots SET reminder_at = :reminderAt WHERE id = :id AND is_deleted = 0")
    suspend fun setReminderAt(id: Long, reminderAt: Long?): Int

    /** Compare-and-clear prevents a replaced worker from erasing a newer reminder. */
    @Query(
        """
        UPDATE screenshots SET reminder_at = NULL
        WHERE id = :id AND reminder_at = :expectedReminderAt
        """,
    )
    suspend fun clearReminderIfMatches(id: Long, expectedReminderAt: Long): Int

    /** Checks delivery ownership without mutating durable reminder state. */
    @Query(
        """
        SELECT EXISTS(
            SELECT 1 FROM screenshots
            WHERE id = :id
              AND is_deleted = 0
              AND reminder_at = :expectedReminderAt
        )
        """,
    )
    suspend fun reminderMatches(id: Long, expectedReminderAt: Long): Boolean

    /** Durable reminders used to repair missing WorkManager requests at app start. */
    @Query(
        """
        SELECT id, reminder_at AS reminderAt FROM screenshots
        WHERE is_deleted = 0 AND reminder_at IS NOT NULL
        ORDER BY reminder_at ASC, id ASC
        """,
    )
    suspend fun persistedReminders(): List<PersistedReminder>

    /**
     * The indexing work queue. Ordered newest-first so every foreground or
     * scheduled pass prioritises the screenshots the user is most likely to need.
     */
    @Query(
        """
        SELECT * FROM screenshots
        WHERE index_state IN ('PENDING', 'FAILED')
          AND is_deleted = 0
          AND attempt_count < :maxAttempts
        ORDER BY date_added DESC
        LIMIT :limit
        """,
    )
    suspend fun nextPending(
        limit: Int,
        maxAttempts: Int = MAX_INDEX_ATTEMPTS,
    ): List<ScreenshotEntity>

    /**
     * All shelf progress counts from one table snapshot and one invalidation flow.
     * The outstanding predicate must stay identical to [observeOutstandingCount].
     */
    @Query(
        """
        SELECT
            (SELECT COUNT(*) FROM screenshots WHERE is_deleted = 0) AS total,
            (SELECT COUNT(*) FROM screenshots
             WHERE is_deleted = 0 AND index_state = 'INDEXED') AS indexedCount,
            (SELECT COUNT(*) FROM screenshots
             WHERE is_deleted = 0
               AND (
                   index_state IN ('PENDING', 'IN_PROGRESS')
                   OR (index_state = 'FAILED' AND attempt_count < :maxAttempts)
               )) AS outstanding
        """,
    )
    fun observeProgressCounts(
        maxAttempts: Int = MAX_INDEX_ATTEMPTS,
    ): Flow<IndexProgressCounts>

    @Query("SELECT COUNT(*) FROM screenshots WHERE is_deleted = 0")
    fun observeTotalCount(): Flow<Int>

    /** One-shot equivalent, for measuring what a rescan actually added. */
    @Query("SELECT COUNT(*) FROM screenshots WHERE is_deleted = 0")
    suspend fun totalCount(): Int

    @Query("SELECT COUNT(*) FROM screenshots WHERE index_state = 'INDEXED' AND is_deleted = 0")
    fun observeIndexedCount(): Flow<Int>

    /**
     * Rows that can still change state.
     *
     * Mirrors [nextPending]'s eligibility rules exactly, because this is what
     * decides whether the shelf's progress banner has any reason to be on screen.
     * Counting *all* rows instead meant the banner stayed up forever for free
     * users, whose held-back rows can never reach INDEXED.
     */
    @Query(
        """
        SELECT COUNT(*) FROM screenshots
        WHERE is_deleted = 0
          AND (
            index_state IN ('PENDING', 'IN_PROGRESS')
            OR (index_state = 'FAILED' AND attempt_count < :maxAttempts)
          )
        """,
    )
    fun observeOutstandingCount(maxAttempts: Int = MAX_INDEX_ATTEMPTS): Flow<Int>

    /**
     * Categories to list in the Find tab, with how many screenshots each holds.
     *
     * ### The predicate must match [ShelfQuery]'s category filter exactly
     *
     * This is the bug that made a manual move disappear. The list was computed with
     * `index_state = 'INDEXED'` while the view it links to had no state filter at all,
     * so the two disagreed: a category could be absent from the list while holding
     * screenshots, or show a count lower than what opening it revealed.
     *
     * It bit hardest on the free tier. With a window of 50, most of a larger library
     * is QUOTA_HELD — those screenshots are still on the shelf and still browsable,
     * only their text is not searchable — so moving one into a category counted for
     * nothing and the category stayed hidden.
     *
     * The rule now: if opening a category would show it, the count includes it.
     *
     * ### Why the threshold is 1
     *
     * It was 3, to stop low-confidence automatic guesses cluttering the list with
     * one-item categories. Reasonable for guesses, wrong for choices: a screenshot the
     * user deliberately moved into OTP codes must appear there immediately, and
     * anything else reads as the app having lost it. The count is displayed beside each
     * category, so a small one is visible rather than misleading.
     */
    @Query(
        """
        SELECT category, COUNT(*) AS count FROM screenshots
        WHERE is_deleted = 0 AND folder_id IS NULL
        GROUP BY category
        HAVING count >= :minimumMatches
        ORDER BY count DESC
        """,
    )
    fun observeCategoryCounts(minimumMatches: Int = 1): Flow<List<CategoryCount>>

    /**
     * Newest few screenshots in a folder, for the preview strip on its card.
     *
     * Newest rather than a fixed selection so a card visibly changes when something is
     * added, which is what makes the strip worth looking at.
     */
    @Query(
        """
        SELECT * FROM screenshots
        WHERE is_deleted = 0 AND folder_id = :folderId
        ORDER BY date_added DESC
        LIMIT :limit
        """,
    )
    suspend fun folderPreviews(folderId: Long, limit: Int): List<ScreenshotEntity>

    /**
     * Newest few screenshots in a category.
     *
     * The predicate has to match [observeCategoryCounts] exactly — `folder_id IS NULL`
     * included. A previous bug came from two views of the same category disagreeing on
     * what belonged to it, and a card whose count says four while its strip shows six
     * is that bug wearing a new hat.
     */
    @Query(
        """
        SELECT * FROM screenshots
        WHERE is_deleted = 0 AND folder_id IS NULL AND category = :category
        ORDER BY date_added DESC
        LIMIT :limit
        """,
    )
    suspend fun categoryPreviews(category: ScreenshotCategory, limit: Int): List<ScreenshotEntity>

    // ----------------------------------------------------------------- folders

    @Query("SELECT * FROM folders ORDER BY name COLLATE NOCASE ASC")
    fun observeFolders(): Flow<List<FolderEntity>>

    /**
     * Returns the new row id, or -1 when a folder with this name already exists.
     *
     * IGNORE rather than REPLACE: replacing would allocate a new id and orphan
     * every screenshot already filed under the old one.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertFolder(folder: FolderEntity): Long

    @Query("SELECT * FROM folders WHERE name_key = :nameKey LIMIT 1")
    suspend fun folderByNameKey(nameKey: String): FolderEntity?

    @Query("UPDATE screenshots SET folder_id = :folderId WHERE id = :id")
    suspend fun setFolder(id: Long, folderId: Long?)

    /**
     * Files several screenshots at once, or clears their folder when null.
     *
     * One statement rather than a loop so a bulk move is atomic — a partially applied
     * move would leave the user's selection split across two folders with no obvious
     * way to tell which went where.
     */
    @Query("UPDATE screenshots SET folder_id = :folderId WHERE id IN (:ids)")
    suspend fun setFolderForIds(ids: List<Long>, folderId: Long?)

    /**
     * Re-categorises several screenshots as an explicit manual choice.
     *
     * Every ownership field and folder_id changes in the same SQL statement, so
     * observers cannot see a manual category with stale rule provenance or a
     * category hidden by the folder it was meant to replace.
     */
    @Query(
        """
        UPDATE screenshots
        SET category = :category,
            category_confidence = 1.0,
            category_source = 'MANUAL',
            matched_rule_id = NULL,
            classifier_version = 0,
            category_score = 0,
            category_margin = 0,
            folder_id = NULL
        WHERE id IN (:ids)
        """,
    )
    suspend fun setCategoryForIds(ids: List<Long>, category: ScreenshotCategory)

    /**
     * Assigns unowned, unfiled NOT_SORTED rows to a user rule without making them
     * MANUAL. Both predicates are repeated in the UPDATE because either ownership
     * can change after backlog discovery. Folder ownership is never written here.
     */
    @Query(
        """
        UPDATE screenshots
        SET category = :category,
            category_confidence = 1.0,
            category_source = 'USER_RULE',
            matched_rule_id = :ruleId,
            classifier_version = :classifierVersion,
            category_score = 0,
            category_margin = 0
        WHERE id IN (:ids)
          AND category = 'NOT_SORTED'
          AND category_source = 'UNSORTED'
          AND folder_id IS NULL
        """,
    )
    suspend fun setCategoryForRule(
        ids: List<Long>,
        category: ScreenshotCategory,
        ruleId: Long,
        classifierVersion: Int,
    ): Int

    /**
     * Moves rows owned by a repointed rule to its new category immediately and
     * queues them to refresh category-specific values and actions. MANUAL rows are
     * protected by the ownership predicate, while folder_id is deliberately retained
     * so filing always continues to take precedence over the underlying category.
     */
    @Query(
        """
        UPDATE screenshots
        SET index_state = 'PENDING',
            attempt_count = 0,
            category = :category,
            category_confidence = 1.0,
            classifier_version = :classifierVersion,
            category_score = 0,
            category_margin = 0,
            primary_value = NULL,
            primary_action = NULL
        WHERE category_source = 'USER_RULE'
          AND matched_rule_id = :ruleId
        """,
    )
    suspend fun repointRuleAndRequeue(
        ruleId: Long,
        category: ScreenshotCategory,
        classifierVersion: Int,
    ): Int

    /**
     * Releases only categories owned by [ruleId]. A MANUAL row can never match
     * this predicate, including when the manual write races rule removal.
     */
    @Query(
        """
        UPDATE screenshots
        SET index_state = 'PENDING',
            attempt_count = 0,
            category = 'NOT_SORTED',
            category_confidence = 0,
            category_source = 'UNSORTED',
            matched_rule_id = NULL,
            classifier_version = 0,
            category_score = 0,
            category_margin = 0,
            primary_value = NULL,
            primary_action = NULL
        WHERE category_source = 'USER_RULE'
          AND matched_rule_id = :ruleId
        """,
    )
    suspend fun clearRuleAndRequeue(ruleId: Long): Int

    /**
     * Counts per folder, including empty folders.
     *
     * Unlike categories there is no minimum: the user made this folder on purpose,
     * so hiding it until it reaches a threshold would look like the app lost it.
     */
    @Query(
        """
        SELECT f.id AS folderId,
               f.name AS name,
               f.icon AS icon,
               COUNT(s.id) AS count
        FROM folders AS f
        LEFT JOIN screenshots AS s
          ON s.folder_id = f.id AND s.is_deleted = 0
        GROUP BY f.id
        ORDER BY f.name COLLATE NOCASE ASC
        """,
    )
    fun observeFolderCounts(): Flow<List<FolderCount>>

    @Query("DELETE FROM folders WHERE id = :id")
    suspend fun deleteFolderRow(id: Long)

    @Query("UPDATE screenshots SET folder_id = NULL WHERE folder_id = :id")
    suspend fun clearFolderAssignments(id: Long)

    /**
     * Deletes a folder and returns its screenshots to their owned categories.
     *
     * Transactional and in this order so a crash can never leave rows pointing at
     * a folder that no longer exists, which would make them invisible: they would
     * be excluded from their category as "filed" while belonging to nothing.
     */
    @Transaction
    suspend fun deleteFolder(id: Long) {
        clearFolderAssignments(id)
        deleteFolderRow(id)
    }

    @Query("SELECT * FROM screenshots WHERE id = :id")
    fun observeById(id: Long): Flow<ScreenshotEntity?>

    // ----------------------------------------------------- organization backup

    @Query("SELECT * FROM folders ORDER BY name COLLATE NOCASE ASC, id ASC")
    suspend fun foldersForOrganizationBackup(): List<FolderEntity>

    @Query(
        """
        SELECT * FROM screenshots
        WHERE is_deleted = 0
          AND (
            folder_id IS NOT NULL
            OR user_note IS NOT NULL
            OR is_kept = 1
            OR category_source = 'MANUAL'
          )
        ORDER BY id ASC
        """,
    )
    suspend fun rowsForOrganizationBackup(): List<ScreenshotEntity>

    /** Candidate rows contain file identity metadata but never OCR text. */
    @Query(
        """
        SELECT * FROM screenshots
        WHERE is_deleted = 0
        ORDER BY id ASC
        """,
    )
    suspend fun liveRowsForOrganizationRestore(): List<ScreenshotEntity>

    @Query(
        """
        UPDATE screenshots
        SET user_note = COALESCE(user_note, :note),
            is_kept = CASE WHEN :keep THEN 1 ELSE is_kept END,
            folder_id = COALESCE(folder_id, :folderId),
            category = COALESCE(:manualCategory, category),
            category_confidence = CASE
                WHEN :manualCategory IS NOT NULL THEN 1.0
                ELSE category_confidence
            END,
            category_source = CASE
                WHEN :manualCategory IS NOT NULL THEN 'MANUAL'
                ELSE category_source
            END,
            matched_rule_id = CASE
                WHEN :manualCategory IS NOT NULL THEN NULL
                ELSE matched_rule_id
            END,
            classifier_version = CASE
                WHEN :manualCategory IS NOT NULL THEN 0
                ELSE classifier_version
            END,
            category_score = CASE
                WHEN :manualCategory IS NOT NULL THEN 0
                ELSE category_score
            END,
            category_margin = CASE
                WHEN :manualCategory IS NOT NULL THEN 0
                ELSE category_margin
            END
        WHERE id = :id AND is_deleted = 0
        """,
    )
    suspend fun applyOrganizationFields(
        id: Long,
        note: String?,
        keep: Boolean,
        folderId: Long?,
        manualCategory: ScreenshotCategory?,
    ): Int

    /** Non-destructive merge: destination-owned values always win conflicts. */
    @Transaction
    suspend fun applyOrganizationRestore(
        folders: List<FolderEntity>,
        mutations: List<OrganizationRestoreMutation>,
    ): OrganizationRoomRestoreResult {
        var foldersCreated = 0
        var conflicts = 0
        val folderIdsByKey = linkedMapOf<String, Long>()
        folders.forEach { folder ->
            val existing = folderByNameKey(folder.nameKey)
            if (existing != null && existing.icon != folder.icon) conflicts++
            val folderId = existing?.id ?: insertFolder(folder).takeIf { it > 0L }
                ?: folderByNameKey(folder.nameKey)?.id
            if (existing == null && folderId != null) foldersCreated++
            if (folderId != null) folderIdsByKey[folder.nameKey] = folderId
        }

        var itemsUpdated = 0
        mutations.forEach { mutation ->
            val current = entityById(mutation.screenshotId)
            if (current == null || current.isDeleted) return@forEach

            val noteToSet = mutation.note?.takeIf { note ->
                when {
                    current.userNote == null -> true
                    current.userNote == note -> false
                    else -> {
                        conflicts++
                        false
                    }
                }
            }
            val requestedFolderId = mutation.folderNameKey?.let(folderIdsByKey::get)
            val folderToSet = requestedFolderId?.takeIf { requested ->
                when {
                    current.folderId == null -> true
                    current.folderId == requested -> false
                    else -> {
                        conflicts++
                        false
                    }
                }
            }
            val categoryToSet = mutation.manualCategory?.takeIf { requested ->
                when (current.categorySource) {
                    CategorySource.MANUAL -> {
                        if (current.category != requested) conflicts++
                        false
                    }
                    CategorySource.USER_RULE -> {
                        conflicts++
                        false
                    }
                    else -> true
                }
            }
            val keepChanges = mutation.keep && !current.isKept
            if (noteToSet != null || folderToSet != null || categoryToSet != null || keepChanges) {
                itemsUpdated += applyOrganizationFields(
                    id = current.id,
                    note = noteToSet,
                    keep = keepChanges,
                    folderId = folderToSet,
                    manualCategory = categoryToSet,
                )
            }
        }
        return OrganizationRoomRestoreResult(foldersCreated, itemsUpdated, conflicts)
    }

    // ------------------------------------------------------------------ export

    /** Flattened rows for the data export, joined with their recognised text. */
    @Query(
        """
        SELECT s.display_name AS displayName,
               s.date_added AS dateAdded,
               s.category AS category,
               s.primary_value AS primaryValue,
               s.user_note AS userNote,
               f.text AS text
        FROM screenshots AS s
        LEFT JOIN screenshot_text_fts AS f ON s.id = f.rowid
        WHERE s.is_deleted = 0
        ORDER BY s.date_added DESC
        """,
    )
    suspend fun exportRows(): List<ExportRow>

    /**
     * Id + recognised text for every live, unfiled screenshot in [category].
     *
     * Backs the backlog sweep that runs when a rule is created: the caller confirms
     * each row's text against the rule's own matcher, so the reclassification is
     * identical to what a future scan would decide. LEFT JOIN so a row with no text
     * row still appears — it simply matches no keyword.
     */
    @Query(
        """
        SELECT s.id AS id, f.text AS text
        FROM screenshots AS s
        LEFT JOIN screenshot_text_fts AS f ON s.id = f.rowid
        WHERE s.category = :category
          AND s.category_source = 'UNSORTED'
          AND s.is_deleted = 0
          AND s.folder_id IS NULL
        """,
    )
    suspend fun idTextForCategory(category: ScreenshotCategory): List<IdText>

    /**
     * Bounded newest-first sample for a live rule preview.
     *
     * The caller requests one row beyond its display limit, which lets it report
     * that the preview was capped without loading every OCR transcript into memory.
     */
    @Query(
        """
        SELECT s.id AS id, f.text AS text
        FROM screenshots AS s
        LEFT JOIN screenshot_text_fts AS f ON s.id = f.rowid
        WHERE s.category = :category
          AND s.category_source = 'UNSORTED'
          AND s.is_deleted = 0
          AND s.folder_id IS NULL
        ORDER BY s.date_added DESC, s.id DESC
        LIMIT :limit
        """,
    )
    suspend fun idTextForCategoryPreview(
        category: ScreenshotCategory,
        limit: Int,
    ): List<IdText>

    // --------------------------------------------------------- free-tier quota

    /**
     * Ids of indexed screenshots outside the newest [limit].
     *
     * Newest-first, so the free tier always keeps the most recent window — the
     * screenshots a user is actually likely to search for.
     */
    @Query(
        """
        SELECT id FROM screenshots
        WHERE index_state = 'INDEXED' AND is_deleted = 0
        ORDER BY date_added DESC
        LIMIT -1 OFFSET :limit
        """,
    )
    suspend fun indexedIdsBeyond(limit: Int): List<Long>

    /**
     * The [limit]th newest screenshot's timestamp, or null if there are fewer.
     *
     * Used to avoid recognising text that is about to be thrown away. On the free
     * tier the window keeps only the newest N, so a pending screenshot older than
     * this boundary would be recognised and then immediately held back — on a library
     * of a few thousand that is hours of battery spent producing nothing.
     */
    @Query(
        """
        SELECT date_added FROM screenshots
        WHERE is_deleted = 0 AND index_state IN ('INDEXED', 'QUOTA_HELD')
        ORDER BY date_added DESC
        LIMIT 1 OFFSET :limit
        """,
    )
    suspend fun dateAddedAtRank(limit: Int): Long?

    /**
     * Holds a row back without recognising it.
     *
     * Distinct from the post-recognition path: there is no text to delete, because
     * none was ever extracted.
     */
    @Query("UPDATE screenshots SET index_state = 'QUOTA_HELD' WHERE id = :id")
    suspend fun holdWithoutIndexing(id: Long)

    /** Whether any of these screenshots is currently filed in a folder. */
    @Query("SELECT COUNT(*) FROM screenshots WHERE id IN (:ids) AND folder_id IS NOT NULL")
    suspend fun filedCount(ids: List<Long>): Int

    /** Screenshots known about but never processed, for the "found N" total. */
    @Query("SELECT COUNT(*) FROM screenshots WHERE is_deleted = 0")
    suspend fun discoveredCount(): Int

    @Query("UPDATE screenshots SET index_state = 'QUOTA_HELD' WHERE id IN (:ids)")
    suspend fun markQuotaHeld(ids: List<Long>)

    /** Frees every held row for re-indexing, after the full version is unlocked. */
    @Query("UPDATE screenshots SET index_state = 'PENDING' WHERE index_state = 'QUOTA_HELD'")
    suspend fun releaseQuotaHolds(): Int

    /** One-shot indexed count, for deciding how much room the free window has. */
    @Query("SELECT COUNT(*) FROM screenshots WHERE index_state = 'INDEXED' AND is_deleted = 0")
    suspend fun indexedCount(): Int

    /**
     * Returns up to [limit] held-back screenshots to the queue, newest first.
     *
     * Newest-first because that is the direction the free window rolls: if only some
     * can come back, they should be the most recent of the held set.
     *
     * attempt_count is cleared as well. Being held back is not a failure, so a row
     * that had used up retries before it was ever held must not stay permanently
     * ineligible once it is released.
     */
    @Query(
        """
        UPDATE screenshots
        SET index_state = 'PENDING', attempt_count = 0
        WHERE id IN (
          SELECT id FROM screenshots
          WHERE index_state = 'QUOTA_HELD' AND is_deleted = 0
          ORDER BY date_added DESC
          LIMIT :limit
        )
        """,
    )
    suspend fun releaseNewestQuotaHolds(limit: Int): Int

    // is_deleted filter matters: without it, deleting a held screenshot left it
    // counted in the upgrade prompt, offering to unlock rows that no longer exist.
    @Query("SELECT COUNT(*) FROM screenshots WHERE index_state = 'QUOTA_HELD' AND is_deleted = 0")
    fun observeQuotaHeldCount(): Flow<Int>

    /** Drops standalone FTS rows before any owning screenshot rows are removed. */
    @Query("DELETE FROM screenshot_text_fts WHERE rowid IN (:ids)")
    suspend fun deleteTextFor(ids: List<Long>)

    /**
     * Low-level transaction primitive. Permanent-delete entry points must clear FTS
     * first and must never call this with an unchunked caller-owned list.
     */
    @Query("DELETE FROM screenshots WHERE id IN (:ids)")
    suspend fun deleteScreenshotRows(ids: List<Long>): Int

    /**
     * Rolls rows out of the free window atomically, so a crash can never leave a
     * row marked INDEXED with its text already gone.
     */
    @Transaction
    suspend fun holdBeyondQuota(limit: Int): Int {
        val ids = indexedIdsBeyond(limit)
        if (ids.isEmpty()) return 0

        deleteTextFor(ids)
        markQuotaHeld(ids)
        return ids.size
    }

    // ------------------------------------------------------------- cleanup

    /**
     * All rows with a perceptual hash, ordered deterministically for local exact and
     * near-duplicate grouping. Loading only hashes that already occurred twice hid
     * the ordinary case where two re-compressions had different-but-near hashes.
     */
    @Query(
        """
        SELECT * FROM screenshots
        WHERE is_deleted = 0 AND perceptual_hash IS NOT NULL
        ORDER BY perceptual_hash, date_added ASC
        """,
    )
    suspend fun duplicateCandidates(): List<ScreenshotEntity>

    @Query(
        """
        SELECT * FROM screenshots
        WHERE is_deleted = 0 AND blur_score IS NOT NULL AND blur_score < :threshold
        ORDER BY blur_score ASC
        """,
    )
    suspend fun blurryScreenshots(threshold: Float): List<ScreenshotEntity>

    /**
     * Conservative age-review candidates. A null last_opened_at means only that no
     * viewer presentation has been recorded since tracking started in schema v6. Keep excludes
     * a row from this query alone; duplicate and unreadable review remain independent.
     */
    @Query(
        """
        SELECT * FROM screenshots
        WHERE is_deleted = 0
          AND date_added < :olderThan
          AND is_kept = 0
          AND (last_opened_at IS NULL OR last_opened_at < :notOpenedSince)
        ORDER BY date_added ASC
        """,
    )
    suspend fun olderNotRecentlyOpened(
        olderThan: Long,
        notOpenedSince: Long,
    ): List<ScreenshotEntity>

    /*
     * pagedDeleted and observeDeletedCount once existed for a deleted-items browser
     * that was never built, and had no callers.
     *
     * Hidden retention is still real: shelf/Find deletion bins MediaStore files,
     * retains rows for RECOVERY_WINDOW_SECONDS, and offers immediate undo. Reconcile
     * expires them later. There is no screen to browse retained rows after the undo
     * snackbar closes, so query APIs suggesting otherwise would misstate the product.
     *
     * Reinstate them only together with an actual browser.
     */

    @Query("SELECT * FROM screenshots WHERE id IN (:ids)")
    suspend fun byIds(ids: List<Long>): List<ScreenshotEntity>

    /**
     * Permanently removes exactly the requested rows and their standalone FTS data.
     *
     * Counts come from SQLite's affected-row result rather than the input size, so
     * duplicate, missing, and already-deleted ids cannot inflate the result.
     */
    @Transaction
    suspend fun hardDelete(ids: List<Long>): Int {
        if (ids.isEmpty()) return 0

        var removed = 0
        ids.chunked(SQL_ID_CHUNK).forEach { chunk ->
            deleteTextFor(chunk)
            removed += deleteScreenshotRows(chunk)
        }
        return removed
    }

    /**
     * Watermark source. Restricted to MEDIA_STORE rows: picker imports are
     * stamped with the import time, so counting them would advance the watermark
     * to "now" and permanently skip older screenshots still on disk.
     *
     * The value is not trusted as-is — see `ReconcileDecisions.clampWatermark`, which
     * bounds it before any scan uses it.
     */
    @Query("SELECT MAX(date_added) FROM screenshots WHERE source = 'MEDIA_STORE'")
    suspend fun newestDateAdded(): Long?

    /** Somewhere to hang a pipeline-level diagnostic message. */
    @Query("SELECT id FROM screenshots ORDER BY id DESC LIMIT 1")
    suspend fun newestRowId(): Long?

    @Query("SELECT media_store_id FROM screenshots WHERE source = 'MEDIA_STORE'")
    suspend fun allMediaStoreIds(): List<Long>

    /** Keys of picker-imported rows, so orphaned local copies can be pruned. */
    @Query("SELECT media_store_id FROM screenshots WHERE source = 'PICKER'")
    suspend fun allPickerIds(): List<Long>

    @Query("SELECT COUNT(*) FROM screenshots WHERE source = 'PICKER' AND is_deleted = 0")
    fun observePickedCount(): Flow<Int>
}

/**
 * Retry budget per screenshot.
 *
 * Shared by the work queue and the outstanding-work count so the banner can never
 * disagree with the queue about whether a row still has a chance of being read.
 */
const val MAX_INDEX_ATTEMPTS = 3

/**
 * How many ids to bind in one statement.
 *
 * SQLite's `SQLITE_MAX_VARIABLE_NUMBER` was 999 before version 3.32 and 32766 after,
 * and which one a device has depends on its Android version. 500 is comfortably below
 * the older limit, so the same code is safe on every supported release.
 */
const val SQL_ID_CHUNK = 500

/**
 * Durable policy marker for MediaStore files Shelfie cannot delete on Android 10
 * and below. The row's unique media_store_id deliberately survives discovery and
 * expiry until missing-file pruning proves the underlying file is gone.
 */
const val LEGACY_MEDIA_TOMBSTONE_DELETED_AT = 9_223_372_036_854_775_807L

/**
 * Durable non-restorable state used before deleting a picker file, and while Room
 * cleanup retries after an external file has already gone.
 */
const val PERMANENT_DELETION_PENDING_AT = 9_223_372_036_854_775_806L

/**
 * Durable, non-expiring state for rows hidden while Android confirmation is pending.
 * Maintenance restores this state if cancellation/process loss drops caller ids.
 */
const val CONFIRMATION_STAGED_AT = 9_223_372_036_854_775_805L

/** Aggregate counts used by the shelf's indexing progress banner. */
data class IndexProgressCounts(
    val total: Int,
    val indexedCount: Int,
    val outstanding: Int,
)

/** Row count for one index state, used by the diagnostics panel. */
data class IndexStateCount(
    val state: IndexState,
    val count: Int,
)

/** One row of the plain-text data export. */
data class ExportRow(
    val displayName: String,
    val dateAdded: Long,
    val category: ScreenshotCategory,
    val primaryValue: String?,
    val userNote: String?,
    val text: String?,
)

/** One durable one-time reminder, used to reconcile WorkManager after restore. */
data class PersistedReminder(
    val id: Long,
    val reminderAt: Long,
)

/** An id paired with its recognised text, for backlog reclassification. */
data class IdText(
    val id: Long,
    val text: String?,
)

/** One stale automatic row and its already-stored OCR text. */
data class ClassificationRefreshCandidate(
    val id: Long,
    val text: String,
)

/** Backs the category chips; only categories with enough matches are shown. */
data class CategoryCount(
    val category: ScreenshotCategory,
    val count: Int,
)

/** Backs the folder chips. Unlike categories, zero-count folders are still shown. */
data class FolderCount(
    val folderId: Long,
    val name: String,
    val icon: String,
    val count: Int,
)
