package com.shelfie.core.media.backup

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import com.shelfie.core.database.OrganizationRestoreMutation
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.database.entity.newFolderEntity
import com.shelfie.core.datastore.RuleRestoreImport
import com.shelfie.core.datastore.UserRuleStore
import com.shelfie.core.media.ContentDigestResult
import com.shelfie.core.media.ContentDigestService
import com.shelfie.core.media.MAX_USER_NOTE_LENGTH
import com.shelfie.core.media.RuleMutationCoordinator
import com.shelfie.core.model.CategorySource
import com.shelfie.core.model.FolderIcon
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Versioned, local-only backup and non-destructive restore of user organization. */
@Singleton
class OrganizationBackupManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: ScreenshotDao,
    private val ruleStore: UserRuleStore,
    private val digestService: ContentDigestService,
    private val ruleMutationCoordinator: RuleMutationCoordinator,
) : OrganizationRestoreRecovery {
    private val resolver: ContentResolver get() = context.contentResolver
    private val restoreMutex = Mutex()
    private val restoreJournal: File
        get() = File(context.filesDir, RESTORE_JOURNAL_FILE)

    suspend fun backupTo(uri: Uri): OrganizationBackupOperation<OrganizationBackupResult> =
        withContext(Dispatchers.IO) {
            try {
                val (json, result) = buildBackup()
                if (json.toByteArray(Charsets.UTF_8).size > OrganizationBackupJson.MAX_DOCUMENT_BYTES) {
                    throw SizeLimitException()
                }
                val output = resolver.openOutputStream(uri, "wt")
                    ?: return@withContext OrganizationBackupOperation.Failure(
                        OrganizationBackupFailure.CANNOT_WRITE,
                    )
                output.bufferedWriter(Charsets.UTF_8).use { writer ->
                    writer.write(json)
                    writer.flush()
                }
                OrganizationBackupOperation.Success(result)
            } catch (error: CancellationException) {
                throw error
            } catch (_: SizeLimitException) {
                OrganizationBackupOperation.Failure(OrganizationBackupFailure.TOO_LARGE)
            } catch (_: Throwable) {
                OrganizationBackupOperation.Failure(OrganizationBackupFailure.CANNOT_WRITE)
            }
        }

    suspend fun previewRestore(
        uri: Uri,
    ): OrganizationBackupOperation<OrganizationRestorePlan> = withContext(Dispatchers.IO) {
        val json = try {
            readBounded(uri)
        } catch (error: CancellationException) {
            throw error
        } catch (_: SizeLimitException) {
            return@withContext OrganizationBackupOperation.Failure(
                OrganizationBackupFailure.TOO_LARGE,
            )
        } catch (_: Throwable) {
            return@withContext OrganizationBackupOperation.Failure(
                OrganizationBackupFailure.CANNOT_READ,
            )
        }
        val document = try {
            OrganizationBackupJson.decode(json)
        } catch (_: Throwable) {
            return@withContext OrganizationBackupOperation.Failure(
                OrganizationBackupFailure.INVALID_OR_UNSUPPORTED,
            )
        }

        try {
            OrganizationBackupOperation.Success(buildRestorePlan(document, json))
        } catch (error: CancellationException) {
            throw error
        } catch (_: SizeLimitException) {
            OrganizationBackupOperation.Failure(OrganizationBackupFailure.TOO_LARGE)
        } catch (_: Throwable) {
            OrganizationBackupOperation.Failure(OrganizationBackupFailure.CANNOT_READ)
        }
    }

    /**
     * Writes a durable journal before either Room or DataStore changes.
     *
     * Recovery re-parses and re-matches exact bytes, so confirmation cannot apply a
     * stale preview. Both destination merges are idempotent; process death at either
     * store is healed by replaying this journal before indexing resumes.
     */
    suspend fun applyRestore(
        plan: OrganizationRestorePlan,
    ): OrganizationBackupOperation<OrganizationRestoreResult> = withContext(Dispatchers.IO) {
        restoreMutex.withLock {
            val existing = recoverPendingLocked()
            if (existing is OrganizationBackupOperation.Failure) return@withLock existing
            try {
                writeJournal(plan.sourceJson)
            } catch (_: Throwable) {
                return@withLock OrganizationBackupOperation.Failure(
                    OrganizationBackupFailure.CANNOT_WRITE,
                )
            }
            recoverPendingLocked() ?: OrganizationBackupOperation.Failure(
                OrganizationBackupFailure.INVALID_OR_UNSUPPORTED,
            )
        }
    }

    /** Returns null when no interrupted restore exists. */
    suspend fun recoverPendingRestore(): OrganizationBackupOperation<OrganizationRestoreResult>? =
        withContext(Dispatchers.IO) {
            restoreMutex.withLock { recoverPendingLocked() }
        }

    override suspend fun recoverPendingRestoreOrThrow() {
        val result = recoverPendingRestore()
        check(result !is OrganizationBackupOperation.Failure) {
            "Pending organization restore could not be recovered"
        }
    }

    private suspend fun recoverPendingLocked(): OrganizationBackupOperation<OrganizationRestoreResult>? {
        if (!restoreJournal.isFile) return null
        val json = try {
            readBounded(restoreJournal)
        } catch (_: SizeLimitException) {
            return OrganizationBackupOperation.Failure(OrganizationBackupFailure.TOO_LARGE)
        } catch (_: Throwable) {
            return OrganizationBackupOperation.Failure(
                OrganizationBackupFailure.INVALID_OR_UNSUPPORTED,
            )
        }
        val plan = try {
            buildRestorePlan(OrganizationBackupJson.decode(json), json)
        } catch (_: SizeLimitException) {
            return OrganizationBackupOperation.Failure(OrganizationBackupFailure.TOO_LARGE)
        } catch (_: Throwable) {
            return OrganizationBackupOperation.Failure(
                OrganizationBackupFailure.INVALID_OR_UNSUPPORTED,
            )
        }
        val applied = applyFreshPlan(plan)
        if (applied is OrganizationBackupOperation.Success) restoreJournal.delete()
        return applied
    }

    private suspend fun applyFreshPlan(
        plan: OrganizationRestorePlan,
    ): OrganizationBackupOperation<OrganizationRestoreResult> = try {
        val (room, ruleResult) = ruleMutationCoordinator.withRuleLock {
            check(ruleStore.pendingMutation() == null) {
                "Pending rule mutation must be reconciled before restore"
            }
            // Room and DataStore cannot share a transaction. The durable source
            // journal makes these two idempotent commits one replayable operation.
            val restoredRoom = dao.applyOrganizationRestore(plan.folders, plan.mutations)
            val merged = ruleStore.mergeForRestore(plan.rules)
            if (merged.created > 0) ruleMutationCoordinator.markRulesChanged()
            restoredRoom to merged
        }
        OrganizationBackupOperation.Success(
            OrganizationRestoreResult(
                foldersCreated = room.foldersCreated,
                rulesCreated = ruleResult.created,
                itemsUpdated = room.itemsUpdated,
                conflicts = room.conflicts + ruleResult.conflicts,
                unmatched = plan.summary.unmatched,
                ambiguous = plan.summary.ambiguous,
            ),
        )
    } catch (error: CancellationException) {
        throw error
    } catch (_: IllegalStateException) {
        OrganizationBackupOperation.Failure(
            OrganizationBackupFailure.INCOMPLETE_RULE_MUTATION,
        )
    } catch (_: Throwable) {
        OrganizationBackupOperation.Failure(
            OrganizationBackupFailure.INVALID_OR_UNSUPPORTED,
        )
    }

    private suspend fun buildBackup(): Pair<String, OrganizationBackupResult> {
        val folders = dao.foldersForOrganizationBackup()
        val rows = dao.rowsForOrganizationBackup()
        val rules = ruleStore.current()
        if (
            folders.size > OrganizationBackupJson.MAX_FOLDERS ||
            rules.size > OrganizationBackupJson.MAX_RULES ||
            rows.size > OrganizationBackupJson.MAX_ITEMS
        ) {
            throw SizeLimitException()
        }
        val key = ByteArray(FINGERPRINT_KEY_BYTES).also(SecureRandom()::nextBytes)
        val folderRefs = folders.mapIndexed { index, folder -> folder.id to "folder-${index + 1}" }
            .toMap()
        val backupFolders = folders.map { folder ->
            OrganizationBackupFolder(
                ref = checkNotNull(folderRefs[folder.id]),
                name = folder.name,
                icon = folder.icon,
            )
        }
        val provisional = mutableListOf<OrganizationBackupItem>()
        var skipped = 0
        var hashedBytes = 0L
        rows.forEach { row ->
            val fingerprint = fingerprint(row, key)
            hashedBytes += fingerprint.bytesRead
            if (hashedBytes > MAX_BACKUP_HASH_BYTES) throw SizeLimitException()
            if (fingerprint.value == null) {
                skipped++
                return@forEach
            }
            provisional += OrganizationBackupItem(
                fingerprint = fingerprint.value,
                sizeBytes = row.sizeBytes,
                width = row.width,
                height = row.height,
                folderRef = row.folderId?.let(folderRefs::get),
                note = row.userNote?.take(MAX_USER_NOTE_LENGTH)?.takeIf(String::isNotBlank),
                keep = row.isKept,
                manualCategory = row.category.takeIf {
                    row.categorySource == CategorySource.MANUAL
                },
            )
        }
        val uniqueItems = provisional.groupBy(OrganizationBackupItem::fingerprint)
            .values
            .mapNotNull { sameFingerprint ->
                if (sameFingerprint.size == 1) sameFingerprint.single() else {
                    skipped += sameFingerprint.size
                    null
                }
            }
        val document = OrganizationBackupDocument(
            createdAtEpochMillis = System.currentTimeMillis(),
            fingerprintKey = key,
            folders = backupFolders,
            rules = rules.map { rule ->
                OrganizationBackupRule(rule.keyword, rule.category, rule.enabled)
            },
            items = uniqueItems,
        )
        return OrganizationBackupJson.encode(document) to OrganizationBackupResult(
            folders = backupFolders.size,
            rules = rules.size,
            items = uniqueItems.size,
            skippedItems = skipped,
        )
    }

    /** Builds a fingerprint index once: O(rows + items), not O(rows × items). */
    private suspend fun buildRestorePlan(
        document: OrganizationBackupDocument,
        sourceJson: String,
    ): OrganizationRestorePlan {
        val rows = dao.liveRowsForOrganizationRestore()
        if (rows.size > MAX_RESTORE_CANDIDATES) throw SizeLimitException()
        val rowsByFingerprint = linkedMapOf<String, MutableList<ScreenshotEntity>>()
        var hashedBytes = 0L
        rows.forEach { row ->
            val fingerprint = fingerprint(row, document.fingerprintKey)
            hashedBytes += fingerprint.bytesRead
            if (hashedBytes > MAX_RESTORE_HASH_BYTES) throw SizeLimitException()
            fingerprint.value?.let { value ->
                rowsByFingerprint.getOrPut(value, ::mutableListOf).add(row)
            }
        }
        val folderNameByRef = document.folders.associate { folder ->
            folder.ref to folder.name.trim().lowercase()
        }
        val mutations = mutableListOf<OrganizationRestoreMutation>()
        var unmatched = 0
        var ambiguous = 0
        document.items.forEach { item ->
            val matches = rowsByFingerprint[item.fingerprint].orEmpty()
            when (matches.size) {
                1 -> mutations += OrganizationRestoreMutation(
                    screenshotId = matches.single().id,
                    note = item.note,
                    keep = item.keep,
                    folderNameKey = item.folderRef?.let(folderNameByRef::get),
                    manualCategory = item.manualCategory,
                )
                0 -> unmatched++
                else -> ambiguous++
            }
        }
        val now = System.currentTimeMillis() / 1_000
        return OrganizationRestorePlan(
            sourceJson = sourceJson,
            folders = document.folders.map { folder ->
                newFolderEntity(
                    rawName = folder.name,
                    icon = FolderIcon.valueOf(folder.icon),
                    createdAt = now,
                )
            },
            rules = document.rules.map { rule ->
                RuleRestoreImport(rule.keyword, rule.category, rule.enabled)
            },
            mutations = mutations,
            summary = OrganizationRestorePreview(
                matched = mutations.size,
                unmatched = unmatched,
                ambiguous = ambiguous,
                folders = document.folders.size,
                rules = document.rules.size,
            ),
        )
    }

    private suspend fun fingerprint(row: ScreenshotEntity, key: ByteArray): FingerprintAttempt {
        // Stored MediaStore metadata is only descriptive. Identity always hashes the
        // source stream under the same fixed cap, so stale size/dimensions cannot hide
        // an exact duplicate or truncate one candidate differently from another.
        val digest = digestService.sha256(row.uri, MAX_HASH_BYTES)
        val complete = digest as? ContentDigestResult.Complete
            ?: return FingerprintAttempt(null, digest.bytesRead)
        val digestBytes = complete.digest.hexToBytes()
            ?: return FingerprintAttempt(null, complete.bytesRead)
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(SecretKeySpec(key, HMAC_ALGORITHM))
        return FingerprintAttempt(
            value = OrganizationBackupJson.encodeBytes(mac.doFinal(digestBytes)),
            bytesRead = complete.bytesRead,
        )
    }

    private fun writeJournal(json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        if (bytes.size > OrganizationBackupJson.MAX_DOCUMENT_BYTES) throw SizeLimitException()
        val target = restoreJournal
        val temporary = File(target.parentFile, ".${target.name}.tmp")
        FileOutputStream(temporary).use { output ->
            output.write(bytes)
            output.fd.sync()
        }
        try {
            Files.move(
                temporary.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                temporary.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }

    private fun readBounded(uri: Uri): String {
        val input = resolver.openInputStream(uri) ?: error("Cannot open backup")
        return input.use(::readBounded)
    }

    private fun readBounded(file: File): String = file.inputStream().use(::readBounded)

    private fun readBounded(source: java.io.InputStream): String {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(32 * 1024)
        var total = 0L
        while (true) {
            val count = source.read(buffer)
            if (count < 0) break
            if (count == 0) continue
            total += count
            if (total > OrganizationBackupJson.MAX_DOCUMENT_BYTES) throw SizeLimitException()
            output.write(buffer, 0, count)
        }
        return output.toString(Charsets.UTF_8.name())
    }

    private fun String.hexToBytes(): ByteArray? {
        if (length != 64) return null
        return runCatching {
            ByteArray(length / 2) { index ->
                substring(index * 2, index * 2 + 2).toInt(16).toByte()
            }
        }.getOrNull()
    }

    private data class FingerprintAttempt(val value: String?, val bytesRead: Long)
    private class SizeLimitException : Exception()

    private companion object {
        const val FINGERPRINT_KEY_BYTES = 32
        const val HMAC_ALGORITHM = "HmacSHA256"
        const val MAX_HASH_BYTES = 256L * 1024L * 1024L
        const val MAX_BACKUP_HASH_BYTES = 2L * 1024L * 1024L * 1024L
        const val MAX_RESTORE_HASH_BYTES = 2L * 1024L * 1024L * 1024L
        const val MAX_RESTORE_CANDIDATES = 20_000
        const val RESTORE_JOURNAL_FILE = "organization_restore_pending.json"
    }
}
