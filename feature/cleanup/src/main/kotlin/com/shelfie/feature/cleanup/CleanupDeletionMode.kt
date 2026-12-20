package com.shelfie.feature.cleanup

import com.shelfie.core.model.Screenshot
import com.shelfie.core.model.ScreenshotSource

/** The truthful confirmation copy for the currently selected ownership mix. */
internal enum class CleanupDeletionMode {
    SYSTEM_CONFIRMATION,
    PICKER_ONLY,
    INDEX_ONLY,
    MIXED_LEGACY,
}

internal fun cleanupDeletionMode(
    screenshots: List<Screenshot>,
    canDeleteMediaStoreFiles: Boolean,
): CleanupDeletionMode {
    val hasPicker = screenshots.any { it.source == ScreenshotSource.PICKER }
    val hasMediaStore = screenshots.any { it.source == ScreenshotSource.MEDIA_STORE }

    return when {
        !hasMediaStore -> CleanupDeletionMode.PICKER_ONLY
        canDeleteMediaStoreFiles -> CleanupDeletionMode.SYSTEM_CONFIRMATION
        hasPicker -> CleanupDeletionMode.MIXED_LEGACY
        else -> CleanupDeletionMode.INDEX_ONLY
    }
}
