package com.shelfie.core.database

import com.shelfie.core.model.ScreenshotCategory

data class OrganizationRestoreMutation(
    val screenshotId: Long,
    val note: String?,
    val keep: Boolean,
    val folderNameKey: String?,
    val manualCategory: ScreenshotCategory?,
)

data class OrganizationRoomRestoreResult(
    val foldersCreated: Int,
    val itemsUpdated: Int,
    val conflicts: Int,
)
