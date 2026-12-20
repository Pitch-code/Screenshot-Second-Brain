package com.shelfie.core.media

import android.content.ContentResolver
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/** Reads local image bytes and returns a lowercase SHA-256 digest. */
fun interface ContentDigestService {
    /** Returns null when the local content cannot be read completely. */
    suspend fun sha256(uriOrPath: String): String?
}

/**
 * Local-only digest implementation.
 *
 * MediaStore rows use `content://`, explicit files may use `file://`, and picker
 * copies are persisted as schemeless absolute paths. Other schemes are rejected,
 * so duplicate analysis can never turn a stored value into network I/O.
 */
@Singleton
class LocalSha256ContentDigestService @Inject constructor(
    private val contentResolver: ContentResolver,
) : ContentDigestService {

    override suspend fun sha256(uriOrPath: String): String? = withContext(Dispatchers.IO) {
        try {
            val stream = openLocalStream(uriOrPath) ?: return@withContext null
            stream.use { input -> digest(input) }
        } catch (error: CancellationException) {
            throw error
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun openLocalStream(uriOrPath: String): InputStream? {
        if (uriOrPath.isBlank()) return null
        val uri = uriOrPath.toUri()
        return when (uri.scheme?.lowercase()) {
            null -> File(uriOrPath).inputStream()
            ContentResolver.SCHEME_FILE -> {
                val path = uri.path ?: return null
                File(path).inputStream()
            }
            ContentResolver.SCHEME_CONTENT -> contentResolver.openInputStream(uri)
            else -> null
        }
    }

    private suspend fun digest(input: InputStream): String {
        val messageDigest = MessageDigest.getInstance(ALGORITHM)
        val buffer = ByteArray(BUFFER_SIZE)
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            if (count > 0) messageDigest.update(buffer, 0, count)
        }
        return messageDigest.digest().toHexString()
    }

    private fun ByteArray.toHexString(): String = buildString(size * 2) {
        for (byte in this@toHexString) {
            val value = byte.toInt() and 0xff
            append(HEX[value ushr 4])
            append(HEX[value and 0x0f])
        }
    }

    private companion object {
        const val ALGORITHM = "SHA-256"
        const val BUFFER_SIZE = 32 * 1024
        const val HEX = "0123456789abcdef"
    }
}
