package com.shelfie.core.media

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.model.ScreenshotSource
import com.shelfie.core.ocr.BitmapDecoder
import com.shelfie.core.ocr.ThumbnailStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.absoluteValue

/**
 * Imports images chosen through the system photo picker.
 *
 * This is the Limited Mode path, which Google Play's Photo and Video Permissions
 * policy requires: an app that asks for broad media access must still be useful
 * when the user declines. Everything downstream — search, categories, actions —
 * works identically on picker-imported screenshots.
 *
 * Each image is copied locally before indexing, because picker grants are
 * temporary and cannot be persisted.
 */
@Singleton
class PickerImporter @Inject constructor(
    private val dao: ScreenshotDao,
    private val contentResolver: ContentResolver,
    private val thumbnailStore: ThumbnailStore,
    private val bitmapDecoder: BitmapDecoder,
    private val coordinator: IndexCoordinator,
) {

    /**
     * Imports and indexes [uris]. Returns how many were successfully added.
     *
     * Copies are created sequentially and only their small database entities are
     * retained. The coordinator then indexes the batch sequentially under its queue
     * lock. Ordinary classifications share one rule snapshot; tentative rule-owned
     * results perform a final guarded read before committing.
     */
    suspend fun import(uris: List<Uri>): Int = withContext(Dispatchers.IO) {
        if (uris.isEmpty()) return@withContext 0

        var imported = 0
        coordinator.prepareAndIndexCandidates(prepare = {
            val candidates = mutableListOf<ScreenshotEntity>()

            // Copying and row reactivation deliberately happen inside the same
            // coordinator lock as OCR. An older owner must finish before these
            // bytes are replaced, and the refreshed row is indexed before another
            // consumer can claim it.
            for (uri in uris) {
                val entity = buildEntity(uri) ?: continue

                val rowId = try {
                    dao.insertDiscovered(entity)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Throwable) {
                    continue
                }

                val candidate = if (rowId > 0L) {
                    entity.copy(id = rowId)
                } else {
                    // Re-picking is an explicit request to use these bytes again.
                    // Reactivation restores visibility/retries, clears stale FTS,
                    // and returns the retained category ownership from Room.
                    try {
                        dao.reactivatePicker(entity) ?: continue
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Throwable) {
                        continue
                    }
                }

                candidates += candidate
                imported++
            }
            candidates
        })
        imported
    }

    private suspend fun buildEntity(uri: Uri): ScreenshotEntity? {
        // Picker URIs are opaque, so derive a stable key from the URI itself.
        val key = stableKey(uri)

        val localPath = thumbnailStore.save(key, uri) ?: return null
        val bounds = bitmapDecoder.readBounds(uri)
        val (name, size) = queryNameAndSize(uri)

        return ScreenshotEntity(
            mediaStoreId = key.toLong(),
            // Point at the durable copy: the picker grant will not outlive this
            // process, so storing the original URI as the display source would
            // leave a blank tile after the next launch.
            uri = localPath,
            displayName = name ?: "Picked image",
            relativePath = "",
            dateAdded = System.currentTimeMillis() / 1000,
            sizeBytes = size ?: 0L,
            width = bounds?.first ?: 0,
            height = bounds?.second ?: 0,
            source = ScreenshotSource.PICKER,
            localThumbnailPath = localPath,
        )
    }

    /**
     * A stable positive id derived from the URI, so re-picking the same image
     * updates its row instead of creating a duplicate.
     *
     * Negated to keep picker ids clearly separate from real MediaStore ids.
     */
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
}
