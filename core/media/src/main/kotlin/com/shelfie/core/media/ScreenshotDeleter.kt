package com.shelfie.core.media

import android.content.IntentSender
import android.os.Build
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.core.net.toUri
import com.shelfie.core.database.dao.SQL_ID_CHUNK
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.model.ScreenshotSource
import com.shelfie.core.ocr.ThumbnailStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Owns deletion policy across Room, MediaStore, and picker-owned local files.
 *
 * Shelf and Find deletion stays reversible: rows are hidden, MediaStore files are
 * moved to the system bin, and the snackbar can restore both. Cleanup is different:
 * it permanently reclaims storage after Android confirms. Picker copies need no
 * system dialog, but their private files must be removed before their Room rows.
 */
@Singleton
class ScreenshotDeleter @Inject constructor(
    private val dao: ScreenshotDao,
    private val requestFactory: MediaStoreRequestFactory,
    private val thumbnailStore: ThumbnailStore,
) {

    /** Serialises filesystem and row mutations, which cannot share one SQL transaction. */
    private val mutationMutex = Mutex()

    /** Hides rows for the shelf/Find undo flow and later expiry. */
    suspend fun moveToRecentlyDeleted(ids: List<Long>) = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            softDeleteRows(ids, System.currentTimeMillis() / 1000)
        }
    }

    suspend fun restore(ids: List<Long>) = withContext(Dispatchers.IO) {
        mutationMutex.withLock { restoreRows(ids) }
    }

    /**
     * Starts Cleanup's permanent deletion policy.
     *
     * Every selected row is hidden before Android's dialog opens. If that dialog is
     * cancelled, [restore] puts the complete selection back and neither FTS nor local
     * files have been touched. Picker-only cleanup completes here because Shelfie owns
     * those files. On Android 10 and below, picker rows are permanently removed while
     * MediaStore rows remain hidden in Shelfie and their inaccessible files stay put.
     */
    suspend fun beginCleanup(
        ids: List<Long>,
        nowSeconds: Long = System.currentTimeMillis() / 1000,
    ): CleanupDeletionStart = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            val rows = rowsByIds(ids)
            if (rows.isEmpty()) return@withLock CleanupDeletionStart.NothingToDelete

            val rowIds = rows.map { it.id }
            softDeleteRows(rowIds, nowSeconds)

            when (val preparation = preparePermanentDeletion(rows)) {
                is PermanentDeletionPreparation.ConfirmationRequired ->
                    CleanupDeletionStart.ConfirmationRequired(
                        intentSender = preparation.intentSender,
                        rowIds = preparation.rowIds,
                    )

                is PermanentDeletionPreparation.NoConfirmationRequired -> {
                    try {
                        val pickerRows = rows.filter { it.id in preparation.pickerRowIds }
                        val pickerDeleted = permanentlyDeleteRows(pickerRows)
                        CleanupDeletionStart.Completed(
                            pickerDeleted = pickerDeleted,
                            indexOnlyRemoved = preparation.mediaStoreRowIds.size,
                        )
                    } catch (error: kotlinx.coroutines.CancellationException) {
                        restoreRows(rowIds)
                        throw error
                    } catch (error: Throwable) {
                        // No external file was deleted in this branch. Restore the
                        // complete selection so a local-file failure cannot silently
                        // hide screenshots or crash the ViewModel coroutine.
                        restoreRows(rowIds)
                        CleanupDeletionStart.Failed(error.message)
                    }
                }

                is PermanentDeletionPreparation.Unavailable -> {
                    restoreRows(rowIds)
                    CleanupDeletionStart.ConfirmationUnavailable
                }

                PermanentDeletionPreparation.NothingToDelete -> {
                    restoreRows(rowIds)
                    CleanupDeletionStart.NothingToDelete
                }
            }
        }
    }

    /**
     * Describes whether a permanent operation needs Android's confirmation.
     *
     * This does not mutate rows or files. It is used by destructive folder deletion,
     * whose cancellation contract is "nothing changed" rather than Cleanup's
     * hide-while-confirming behavior.
     */
    suspend fun preparePermanentDeletion(ids: List<Long>): PermanentDeletionPreparation =
        withContext(Dispatchers.IO) {
            mutationMutex.withLock { preparePermanentDeletion(rowsByIds(ids)) }
        }

    private fun preparePermanentDeletion(
        rows: List<ScreenshotEntity>,
    ): PermanentDeletionPreparation {
        if (rows.isEmpty()) return PermanentDeletionPreparation.NothingToDelete

        val mediaRows = rows.filter { it.source == ScreenshotSource.MEDIA_STORE }
        val pickerIds = rows.filter { it.source == ScreenshotSource.PICKER }.map { it.id }
        val mediaIds = mediaRows.map { it.id }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || mediaRows.isEmpty()) {
            return PermanentDeletionPreparation.NoConfirmationRequired(
                pickerRowIds = pickerIds,
                mediaStoreRowIds = mediaIds,
            )
        }

        return try {
            val sender = requestFactory.createPermanentDeleteRequest(
                mediaRows.map { it.uri.toUri() },
            )
            PermanentDeletionPreparation.ConfirmationRequired(
                intentSender = sender,
                rowIds = rows.map { it.id },
            )
        } catch (_: Exception) {
            PermanentDeletionPreparation.Unavailable(rows.map { it.id })
        }
    }

    /**
     * Builds a request to move MediaStore files to the system bin, or restore them.
     *
     * Used only by shelf/Find trash and undo. Picker-owned files stay local and the
     * rows stay soft-deleted until undo or expiry.
     */
    suspend fun buildTrashRequest(ids: List<Long>, trash: Boolean): IntentSender? =
        withContext(Dispatchers.IO) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return@withContext null

            val uris = rowsByIds(ids)
                .filter { it.source == ScreenshotSource.MEDIA_STORE }
                .map { it.uri.toUri() }
            if (uris.isEmpty()) return@withContext null

            runCatching { requestFactory.createTrashRequest(uris, trash) }.getOrNull()
        }

    /**
     * Permanently removes rows from Shelfie, deleting picker-owned files first.
     *
     * For MediaStore rows, callers either invoke this after Android confirms the
     * permanent file deletion or deliberately apply the legacy index-only policy.
     * The returned count is SQLite's actual affected-row count.
     */
    suspend fun finalizeDeletion(ids: List<Long>): Int = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            val rows = rowsByIds(ids)
            if (rows.isEmpty()) return@withLock 0

            // Some callers (destructive folder deletion) do not pre-hide rows. Hide
            // them before crossing the filesystem/Room boundary so a later failure
            // cannot leave a visible tile pointing at a file already removed.
            softDeleteRows(rows.map { it.id }, System.currentTimeMillis() / 1000)
            permanentlyDeleteRows(rows)
        }
    }

    /**
     * Expires hidden rows after the recovery period.
     *
     * Picker files are removed before the DAO's FTS-plus-row transaction. A failed
     * file deletion therefore retains the database row for a later retry rather than
     * orphaning private data with no owner.
     */
    suspend fun purgeExpired(threshold: Long): Int = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            val expired = dao.deletedBefore(threshold)
            deletePickerFiles(expired)
            dao.purgeDeletedBefore(threshold)
        }
    }

    private suspend fun permanentlyDeleteRows(rows: List<ScreenshotEntity>): Int {
        if (rows.isEmpty()) return 0
        deletePickerFiles(rows)
        return dao.hardDelete(rows.map { it.id })
    }

    private fun deletePickerFiles(rows: List<ScreenshotEntity>) {
        rows.asSequence()
            .filter { it.source == ScreenshotSource.PICKER }
            .forEach { row ->
                check(thumbnailStore.delete(row.mediaStoreId.toString())) {
                    "Could not delete picker-owned file for screenshot ${row.id}"
                }
            }
    }

    private suspend fun rowsByIds(ids: List<Long>): List<ScreenshotEntity> =
        ids.distinct()
            .chunked(SQL_ID_CHUNK)
            .flatMap { chunk -> dao.byIds(chunk) }

    private suspend fun softDeleteRows(ids: List<Long>, deletedAt: Long) {
        ids.distinct().chunked(SQL_ID_CHUNK).forEach { chunk ->
            dao.softDelete(chunk, deletedAt)
        }
    }

    private suspend fun restoreRows(ids: List<Long>) {
        ids.distinct().chunked(SQL_ID_CHUNK).forEach { chunk -> dao.restore(chunk) }
    }

    /** True when Android can permanently delete MediaStore files after confirmation. */
    @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.R)
    fun canDeleteFiles(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    companion object {
        const val RECOVERY_WINDOW_DAYS = 30
    }
}

sealed interface CleanupDeletionStart {
    data class ConfirmationRequired(
        val intentSender: IntentSender,
        val rowIds: List<Long>,
    ) : CleanupDeletionStart

    data class Completed(
        /** Picker-owned local files and rows permanently removed. */
        val pickerDeleted: Int,
        /** MediaStore rows hidden while files remain on Android 10 and below. */
        val indexOnlyRemoved: Int,
    ) : CleanupDeletionStart

    data class Failed(val reason: String?) : CleanupDeletionStart
    data object ConfirmationUnavailable : CleanupDeletionStart
    data object NothingToDelete : CleanupDeletionStart
}

sealed interface PermanentDeletionPreparation {
    data class ConfirmationRequired(
        val intentSender: IntentSender,
        /** Includes picker rows deferred until the MediaStore confirmation succeeds. */
        val rowIds: List<Long>,
    ) : PermanentDeletionPreparation

    data class NoConfirmationRequired(
        val pickerRowIds: List<Long>,
        val mediaStoreRowIds: List<Long>,
    ) : PermanentDeletionPreparation {
        val rowIds: List<Long> get() = pickerRowIds + mediaStoreRowIds
    }

    data class Unavailable(val rowIds: List<Long>) : PermanentDeletionPreparation
    data object NothingToDelete : PermanentDeletionPreparation
}
