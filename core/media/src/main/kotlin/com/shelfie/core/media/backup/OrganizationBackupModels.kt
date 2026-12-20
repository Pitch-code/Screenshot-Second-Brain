package com.shelfie.core.media.backup

import com.shelfie.core.database.OrganizationRestoreMutation
import com.shelfie.core.database.entity.FolderEntity
import com.shelfie.core.datastore.RuleRestoreImport
import com.shelfie.core.model.ScreenshotCategory

internal data class OrganizationBackupDocument(
    val createdAtEpochMillis: Long,
    val fingerprintKey: ByteArray,
    val folders: List<OrganizationBackupFolder>,
    val rules: List<OrganizationBackupRule>,
    val items: List<OrganizationBackupItem>,
)

internal data class OrganizationBackupFolder(
    val ref: String,
    val name: String,
    val icon: String,
)

internal data class OrganizationBackupRule(
    val keyword: String,
    val category: ScreenshotCategory,
    val enabled: Boolean,
)

internal data class OrganizationBackupItem(
    val fingerprint: String,
    val sizeBytes: Long,
    val width: Int,
    val height: Int,
    val folderRef: String?,
    val note: String?,
    val keep: Boolean,
    val manualCategory: ScreenshotCategory?,
)

class OrganizationRestorePlan internal constructor(
    internal val sourceJson: String,
    internal val folders: List<FolderEntity>,
    internal val rules: List<RuleRestoreImport>,
    internal val mutations: List<OrganizationRestoreMutation>,
    val summary: OrganizationRestorePreview,
)

data class OrganizationRestorePreview(
    val matched: Int,
    val unmatched: Int,
    val ambiguous: Int,
    val folders: Int,
    val rules: Int,
)

data class OrganizationBackupResult(
    val folders: Int,
    val rules: Int,
    val items: Int,
    val skippedItems: Int,
)

data class OrganizationRestoreResult(
    val foldersCreated: Int,
    val rulesCreated: Int,
    val itemsUpdated: Int,
    val conflicts: Int,
    val unmatched: Int,
    val ambiguous: Int,
)

sealed interface OrganizationBackupOperation<out T> {
    data class Success<T>(val value: T) : OrganizationBackupOperation<T>
    data class Failure(val reason: OrganizationBackupFailure) : OrganizationBackupOperation<Nothing>
}

enum class OrganizationBackupFailure {
    CANNOT_READ,
    CANNOT_WRITE,
    INVALID_OR_UNSUPPORTED,
    TOO_LARGE,
    INCOMPLETE_RULE_MUTATION,
}

fun interface OrganizationRestoreRecovery {
    suspend fun recoverPendingRestoreOrThrow()
}
