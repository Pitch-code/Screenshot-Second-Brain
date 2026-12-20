package com.shelfie.core.media

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.net.toUri
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.model.ScreenshotSource
import com.shelfie.core.ocr.BitmapDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.absoluteValue

/**
 * Imports images chosen through Photo Picker or sent to Shelfie through Android sharing.
 *
 * Each accepted URI is copied byte-for-byte into bounded private storage before its
 * temporary grant can disappear. The exact bytes support offline indexing and explicit
 * outbound sharing without ever requesting network access.
 */
@Singleton
class PickerImporter @Inject constructor(
    private val dao: ScreenshotDao,
    private val contentResolver: ContentResolver,
    private val originalStore: PickerOriginalStore,
    private val bitmapDecoder: BitmapDecoder,
    private val indexCoordinator: IndexCoordinator,
    private val mediaMutationCoordinator: MediaMutationCoordinator,
) {

    /** Imports at most [MAX_IMPORT_IMAGES] and returns the number committed to Room. */
    suspend fun import(uris: List<Uri>): Int = withContext(Dispatchers.IO) {
        val requested = uris.distinct().take(MAX_IMPORT_IMAGES)
        if (requested.isEmpty()) return@withContext 0

        mediaMutationCoordinator.withMutationLock {
            var imported = 0
            indexCoordinator.prepareAndIndexCandidates(prepare = {
                val candidates = mutableListOf<ScreenshotEntity>()

                // The media-mutation lock covers staging the exact file, committing
                // its Room row, and indexing. Expiry therefore sees the old complete
                // item or the new complete item, never a partially replaced pair.
                for (uri in requested) {
                    val prepared = prepareImport(uri) ?: continue
                    val candidate = try {
                        val rowId = dao.insertDiscovered(prepared.entity)
                        if (rowId > 0L) {
                            prepared.entity.copy(id = rowId)
                        } else {
                            // Re-picking explicitly replaces the private bytes while
                            // retaining folder/category ownership in the existing row.
                            dao.reactivatePicker(prepared.entity)
                        }
                    } catch (error: CancellationException) {
                        prepared.original.rollback()
                        throw error
                    } catch (_: Throwable) {
                        prepared.original.rollback()
                        null
                    }

                    if (candidate == null) {
                        prepared.original.rollback()
                        continue
                    }
                    prepared.original.commit()
                    candidates += candidate
                    imported++
                }
                candidates
            })
            imported
        }
    }

    private suspend fun prepareImport(uri: Uri): PreparedImport? {
        var pending: PickerOriginalStore.PendingOriginal? = null
        try {
            // Picker URIs are opaque, so retain the existing deterministic local key.
            val key = stableKey(uri)
            val (queriedName, _) = queryNameAndSize(uri)
            val displayName = queriedName?.takeIf(String::isNotBlank) ?: "Picked image"
            val sourceInfo = bitmapDecoder.readImageInfo(uri) ?: return null
            val decoderType = sourceInfo.mimeType ?: return null
            val storedName = storedDisplayName(
                displayName = displayName,
                decoderType = decoderType,
            ) ?: return null
            val retainedPath = dao.idForMediaStoreId(key.toLong())
                ?.let { id -> dao.entityById(id)?.uri }
            val staged = originalStore.stage(
                key = key,
                uri = uri,
                displayName = storedName,
                retainedPath = retainedPath,
            ) ?: return null
            pending = staged

            val copiedInfo = bitmapDecoder.readImageInfo(staged.absolutePath.toUri())
            if (copiedInfo == null) {
                staged.rollback()
                return null
            }
            if (copiedInfo.mimeType != decoderType) {
                staged.rollback()
                return null
            }
            return PreparedImport(
                entity = ScreenshotEntity(
                    mediaStoreId = key.toLong(),
                    uri = staged.absolutePath,
                    displayName = displayName,
                    relativePath = "",
                    dateAdded = System.currentTimeMillis() / 1000,
                    sizeBytes = staged.bytesCopied,
                    width = copiedInfo.width,
                    height = copiedInfo.height,
                    source = ScreenshotSource.PICKER,
                    localThumbnailPath = staged.absolutePath,
                ),
                original = staged,
            )
        } catch (error: CancellationException) {
            pending?.rollback()
            throw error
        } catch (_: Throwable) {
            pending?.rollback()
            return null
        }
    }

    private fun storedDisplayName(
        displayName: String,
        decoderType: String,
    ): String? {
        val extension = displayName.substringAfterLast('.', "").lowercase()
        val extensionMime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
        if (extensionMime == decoderType) return displayName

        val confirmedExtension = MimeTypeMap.getSingleton()
            .getExtensionFromMimeType(decoderType)
            ?.takeIf(String::isNotBlank)
            ?: return null
        return "$displayName.$confirmedExtension"
    }

    private fun stableKey(uri: Uri): String =
        "-${uri.toString().hashCode().toLong().absoluteValue}"

    private fun queryNameAndSize(uri: Uri): Pair<String?, Long?> = runCatching {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null to null

            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
            val name = if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
                cursor.getString(nameIndex)
            } else {
                null
            }
            val size = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                cursor.getLong(sizeIndex)
            } else {
                null
            }
            name to size
        } ?: (null to null)
    }.getOrDefault(null to null)

    private data class PreparedImport(
        val entity: ScreenshotEntity,
        val original: PickerOriginalStore.PendingOriginal,
    )

    companion object {
        const val MAX_IMPORT_IMAGES = 100
    }
}
