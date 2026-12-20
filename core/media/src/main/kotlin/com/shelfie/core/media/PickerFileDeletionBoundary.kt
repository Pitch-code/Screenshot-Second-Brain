package com.shelfie.core.media

import com.shelfie.core.ocr.ThumbnailStore

/**
 * Filesystem boundary for picker-owned copies.
 *
 * [referencedPath] identifies the file whose row may be restored after [RETAINED].
 * Orphan cleanup is best effort and can never turn a successfully removed referenced
 * file into RETAINED, which would expose a row whose bytes are already gone.
 */
fun interface PickerFileDeletionBoundary {
    fun delete(mediaStoreId: Long, referencedPath: String?): PickerFileDeletionResult
}

enum class PickerFileDeletionResult {
    /** The referenced file is gone, including when it was already absent. */
    DELETED,

    /** Deletion failed and the row's referenced file is still present. */
    RETAINED,
}

class ThumbnailPickerFileDeletionBoundary(
    private val thumbnailStore: ThumbnailStore,
    private val originalStore: PickerOriginalStore? = null,
) : PickerFileDeletionBoundary {
    override fun delete(mediaStoreId: Long, referencedPath: String?): PickerFileDeletionResult {
        val key = mediaStoreId.toString()
        val referencedOriginal = referencedPath
            ?.let { path -> originalStore?.managedFile(path) }

        return if (referencedOriginal != null) {
            if (originalStore?.deleteReferenced(referencedOriginal.absolutePath) != true) {
                PickerFileDeletionResult.RETAINED
            } else {
                // The row's bytes are gone. Legacy thumbnail/orphan failures must not
                // restore that row; maintenance can retry those unreferenced files.
                runCatching { thumbnailStore.delete(key) }
                runCatching { originalStore?.deleteUnreferenced(key) }
                PickerFileDeletionResult.DELETED
            }
        } else {
            // Legacy rows point at picked_thumbnails. Delete that referenced copy
            // first, and touch unrelated exact generations only after it succeeds.
            if (!thumbnailStore.delete(key)) {
                PickerFileDeletionResult.RETAINED
            } else {
                runCatching { originalStore?.deleteUnreferenced(key) }
                PickerFileDeletionResult.DELETED
            }
        }
    }
}
