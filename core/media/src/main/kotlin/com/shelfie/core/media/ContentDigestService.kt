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

/** Result of a bounded attempt to read and hash local content. */
sealed interface ContentDigestResult {
    /** Bytes actually pulled from the stream during this attempt. */
    val bytesRead: Long

    /** The stream reached EOF within its byte limit, so [digest] proves full content. */
    data class Complete(
        val digest: String,
        override val bytesRead: Long,
    ) : ContentDigestResult {
        init {
            require(bytesRead >= 0) { "Bytes read must be non-negative" }
        }
    }

    /** The stream could not be opened or read completely. */
    data class Unavailable(
        override val bytesRead: Long = 0,
    ) : ContentDigestResult {
        init {
            require(bytesRead >= 0) { "Bytes read must be non-negative" }
        }
    }

    /** More bytes may exist, but reading stopped at the caller's hard limit. */
    data class LimitReached(
        override val bytesRead: Long,
    ) : ContentDigestResult {
        init {
            require(bytesRead >= 0) { "Bytes read must be non-negative" }
        }
    }
}

/** Reads local image bytes and returns a bounded SHA-256 attempt. */
fun interface ContentDigestService {
    /**
     * Reads at most [maxBytes] bytes. [ContentDigestResult.Complete] is returned
     * only after EOF is observed, never for a prefix of a larger file.
     */
    suspend fun sha256(uriOrPath: String, maxBytes: Long): ContentDigestResult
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

    override suspend fun sha256(
        uriOrPath: String,
        maxBytes: Long,
    ): ContentDigestResult {
        require(maxBytes >= 0) { "Digest byte limit must be non-negative" }
        return withContext(Dispatchers.IO) {
            var bytesRead = 0L
            try {
                val stream = openLocalStream(uriOrPath)
                    ?: return@withContext ContentDigestResult.Unavailable()
                stream.use { input ->
                    digest(
                        input = input,
                        maxBytes = maxBytes,
                        onBytesRead = { count -> bytesRead += count },
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: IOException) {
                ContentDigestResult.Unavailable(bytesRead)
            } catch (_: SecurityException) {
                ContentDigestResult.Unavailable(bytesRead)
            } catch (_: IllegalArgumentException) {
                ContentDigestResult.Unavailable(bytesRead)
            } catch (_: Exception) {
                // Preserve bytes already consumed for any other non-fatal stream
                // failure so the analysis-wide budget cannot be reused.
                ContentDigestResult.Unavailable(bytesRead)
            }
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

    private suspend fun digest(
        input: InputStream,
        maxBytes: Long,
        onBytesRead: (Long) -> Unit,
    ): ContentDigestResult {
        val messageDigest = MessageDigest.getInstance(ALGORITHM)
        val buffer = ByteArray(BUFFER_SIZE)
        var bytesRead = 0L
        while (bytesRead < maxBytes) {
            currentCoroutineContext().ensureActive()
            val requested = minOf(buffer.size.toLong(), maxBytes - bytesRead).toInt()
            val count = input.read(buffer, 0, requested)
            if (count < 0) {
                return ContentDigestResult.Complete(
                    digest = messageDigest.digest().toHexString(),
                    bytesRead = bytesRead,
                )
            }
            if (count == 0) {
                // A legal but non-progressing stream must not spin forever. Fall
                // back to one bounded byte so each iteration reaches EOF or spends
                // part of the same byte allowance.
                val value = input.read()
                if (value < 0) {
                    return ContentDigestResult.Complete(
                        digest = messageDigest.digest().toHexString(),
                        bytesRead = bytesRead,
                    )
                }
                messageDigest.update(value.toByte())
                bytesRead++
                onBytesRead(1)
                continue
            }

            messageDigest.update(buffer, 0, count)
            bytesRead += count
            onBytesRead(count.toLong())
        }

        // No extra byte is read to probe EOF. This keeps the byte cap hard; a file
        // whose size exactly equals the cap conservatively remains unverified.
        return ContentDigestResult.LimitReached(bytesRead)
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
