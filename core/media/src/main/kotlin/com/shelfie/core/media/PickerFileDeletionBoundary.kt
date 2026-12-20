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
    private val originalStore: PickerOriginalStore? = null,
) : PickerFileDeletionBoundary {
    override fun delete(mediaStoreId: Long): PickerFileDeletionResult {
        val key = mediaStoreId.toString()
        if (!thumbnailStore.delete(key)) return PickerFileDeletionResult.RETAINED
        if (originalStore?.delete(key) == false) return PickerFileDeletionResult.RETAINED
        return PickerFileDeletionResult.DELETED
    }
}
