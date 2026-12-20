package com.shelfie.core.media

import com.shelfie.core.ocr.ThumbnailStore

/**
 * Filesystem boundary for picker-owned copies.
 *
 * Room cannot roll a file deletion back. Returning [RETAINED] explicitly lets the
 * deletion coordinator restore only rows whose file is known to remain usable. An
 * exception is intentionally different: the coordinator treats an unknown result as
 * potentially deleted and keeps the row hidden.
 */
fun interface PickerFileDeletionBoundary {
    fun delete(mediaStoreId: Long): PickerFileDeletionResult
}

enum class PickerFileDeletionResult {
    /** The file is gone, including when it was already absent. */
    DELETED,

    /** Deletion failed and the file is still present. */
    RETAINED,
}

class ThumbnailPickerFileDeletionBoundary(
    private val thumbnailStore: ThumbnailStore,
) : PickerFileDeletionBoundary {
    override fun delete(mediaStoreId: Long): PickerFileDeletionResult =
        if (thumbnailStore.delete(mediaStoreId.toString())) {
            PickerFileDeletionResult.DELETED
        } else {
            PickerFileDeletionResult.RETAINED
        }
}
