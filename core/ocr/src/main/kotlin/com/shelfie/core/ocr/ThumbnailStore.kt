package com.shelfie.core.ocr

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Legacy downscaled copies from picker imports created before exact-original sharing.
 *
 * New imports use `PickerOriginalStore`; this store remains so upgrades can render and
 * delete existing private JPEGs safely. It lives in app-private storage and is excluded
 * from Android backup.
 */
@Singleton
class ThumbnailStore @Inject constructor(
    @ApplicationContext private val context: Context,
    private val bitmapDecoder: BitmapDecoder,
) {

    private val directory: File
        get() = File(context.filesDir, DIRECTORY).apply { mkdirs() }

    /**
     * Saves a downscaled copy of [uri], returning its absolute path, or null if
     * the image could not be read.
     */
    suspend fun save(key: String, uri: Uri): String? = withContext(Dispatchers.IO) {
        var bitmap: Bitmap? = null
        try {
            bitmap = bitmapDecoder.decodeDownsampled(uri) ?: return@withContext null

            val target = File(directory, "$key.jpg")
            target.outputStream().use { stream ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, QUALITY, stream)
            }
            target.absolutePath
        } catch (_: Exception) {
            // A single unreadable image must never break a bulk import.
            null
        } finally {
            bitmap?.recycle()
        }
    }

    /**
     * Removes the private copy for [key]. An already-missing file is success: there
     * is no local data left to retain, so its database row can be finalized safely.
     * The final existence check closes the race between the first check and delete;
     * a false result therefore means the file is still present and safe to restore.
     */
    fun delete(key: String): Boolean = File(directory, "$key.jpg").let { file ->
        !file.exists() || file.delete() || !file.exists()
    }

    // pathFor, totalBytes and pruneExcept lived here and had no callers.
    //
    // pathFor was redundant: PickerImporter writes the saved path straight into the
    // row, so nothing ever needs to reconstruct it. Cleanup's storage figures come
    // from the size recorded per screenshot rather than from this directory. Orphaned
    // copies are removed one at a time by ScreenshotDeleter during permanent
    // deletion or expiry, so a sweep had nothing to sweep. A sweep keyed on a set
    // of ids is dangerous to keep untested, since being handed an incomplete set
    // deletes every thumbnail the caller forgot to mention.

    private companion object {
        const val DIRECTORY = "picked_thumbnails"

        /**
         * 80 is visually indistinguishable at tile size while roughly halving the
         * file compared with 95.
         */
        const val QUALITY = 80
    }
}
