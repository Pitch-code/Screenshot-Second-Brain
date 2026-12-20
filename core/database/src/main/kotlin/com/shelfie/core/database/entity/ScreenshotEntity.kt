package com.shelfie.core.database.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.shelfie.core.model.CategorySource
import com.shelfie.core.model.IndexState
import com.shelfie.core.model.Screenshot
import com.shelfie.core.model.ScreenshotAction
import com.shelfie.core.model.ScreenshotCategory
import com.shelfie.core.model.ScreenshotSource

/**
 * The main screenshot row. Kept deliberately narrow — the extracted OCR text
 * lives in a separate table so that listing the shelf never pulls kilobytes of
 * text per row into memory.
 */
@Entity(
    tableName = "screenshots",
    indices = [
        Index(value = ["media_store_id"], unique = true),
        // The shelf is always newest-first, and Cleanup filters on state.
        Index(value = ["date_added"]),
        Index(value = ["index_state"]),
        Index(value = ["category"]),
        Index(value = ["is_deleted"]),
        // Added in v4 so sorting by size does not full-scan plus temp-sort.
        Index(value = ["size_bytes"]),
        Index(value = ["folder_id"]),
    ],
)
data class ScreenshotEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0,

    @ColumnInfo(name = "media_store_id")
    val mediaStoreId: Long,

    @ColumnInfo(name = "uri")
    val uri: String,

    @ColumnInfo(name = "display_name")
    val displayName: String,

    @ColumnInfo(name = "relative_path")
    val relativePath: String,

    /** Epoch seconds from MediaStore. Drives the newest-first ordering. */
    @ColumnInfo(name = "date_added")
    val dateAdded: Long,

    @ColumnInfo(name = "size_bytes")
    val sizeBytes: Long,

    @ColumnInfo(name = "width")
    val width: Int,

    @ColumnInfo(name = "height")
    val height: Int,

    @ColumnInfo(name = "index_state")
    val indexState: IndexState = IndexState.PENDING,

    @ColumnInfo(name = "category")
    val category: ScreenshotCategory = ScreenshotCategory.NOT_SORTED,

    @ColumnInfo(name = "category_confidence")
    val categoryConfidence: Float = 0f,

    /**
     * Durable owner of [category]. The SQL default is automatic for legacy/direct
     * inserts; newly discovered Kotlin entities explicitly start UNSORTED.
     */
    @ColumnInfo(name = "category_source", defaultValue = "AUTOMATIC_TEXT")
    val categorySource: CategorySource = CategorySource.UNSORTED,

    @ColumnInfo(name = "matched_rule_id")
    val matchedRuleId: Long? = null,

    /** Zero means the category predates versioned classification. */
    @ColumnInfo(name = "classifier_version", defaultValue = "0")
    val classifierVersion: Int = 0,

    @ColumnInfo(name = "category_score", defaultValue = "0")
    val categoryScore: Float = 0f,

    @ColumnInfo(name = "category_margin", defaultValue = "0")
    val categoryMargin: Float = 0f,

    @ColumnInfo(name = "primary_value")
    val primaryValue: String? = null,

    @ColumnInfo(name = "primary_action")
    val primaryAction: ScreenshotAction? = null,

    /** Perceptual hash, for duplicate detection in Cleanup. */
    @ColumnInfo(name = "perceptual_hash")
    val perceptualHash: String? = null,

    /** Laplacian variance; low values indicate an unreadable capture. */
    @ColumnInfo(name = "blur_score")
    val blurScore: Float? = null,

    @ColumnInfo(name = "indexed_at")
    val indexedAt: Long? = null,

    /** Number of failed OCR attempts, used to back off retries. */
    @ColumnInfo(name = "attempt_count")
    val attemptCount: Int = 0,

    /** Hidden retention for shelf/Find undo and later expiry. */
    @ColumnInfo(name = "is_deleted")
    val isDeleted: Boolean = false,

    @ColumnInfo(name = "deleted_at")
    val deletedAt: Long? = null,

    /** MEDIA_STORE or PICKER. Added in schema v2 for Limited Mode. */
    @ColumnInfo(name = "source", defaultValue = "MEDIA_STORE")
    val source: ScreenshotSource = ScreenshotSource.MEDIA_STORE,

    /** Path to a durable downscaled copy, for picker-imported screenshots. */
    @ColumnInfo(name = "local_thumbnail_path")
    val localThumbnailPath: String? = null,

    /**
     * Why the last indexing attempt failed. Added in schema v3.
     *
     * Without this, a systematic OCR failure is invisible: every screenshot just
     * shows "no text recognised" and there is no way to tell whether decoding,
     * the model, or permissions were at fault.
     */
    @ColumnInfo(name = "last_error")
    val lastError: String? = null,

    /**
     * The user-created folder this screenshot was filed into, if any. Schema v4.
     *
     * Deliberately not a foreign key with a cascade: deleting a folder must return
     * its screenshots to their owned category, never delete them. The repository
     * clears this column explicitly instead.
     */
    @ColumnInfo(name = "folder_id")
    val folderId: Long? = null,

    /** User-authored note, stored locally and included in user-initiated export. Schema v6. */
    @ColumnInfo(name = "user_note")
    val userNote: String? = null,

    /** Most recent full-screen viewer presentation after schema v6, in epoch seconds. */
    @ColumnInfo(name = "last_opened_at")
    val lastOpenedAt: Long? = null,

    /** Viewer presentations recorded after schema v6. This is not a lifetime count. */
    @ColumnInfo(name = "open_count", defaultValue = "0")
    val openCount: Long = 0,

    /** Excludes this row only from age-based cleanup suggestions. */
    @ColumnInfo(name = "is_kept", defaultValue = "0")
    val isKept: Boolean = false,

    /** One-time local reminder time in epoch seconds. */
    @ColumnInfo(name = "reminder_at")
    val reminderAt: Long? = null,
)

fun ScreenshotEntity.toDomain(): Screenshot = Screenshot(
    id = id,
    mediaStoreId = mediaStoreId,
    uri = uri,
    displayName = displayName,
    dateAdded = dateAdded,
    sizeBytes = sizeBytes,
    width = width,
    height = height,
    indexState = indexState,
    category = category,
    categorySource = categorySource,
    matchedRuleId = matchedRuleId,
    classifierVersion = classifierVersion,
    categoryScore = categoryScore,
    categoryMargin = categoryMargin,
    primaryValue = primaryValue,
    primaryAction = primaryAction,
    indexedAt = indexedAt,
    isDeleted = isDeleted,
    source = source,
    localThumbnailPath = localThumbnailPath,
    folderId = folderId,
    userNote = userNote,
    lastOpenedAt = lastOpenedAt,
    openCount = openCount,
    isKept = isKept,
    reminderAt = reminderAt,
)
