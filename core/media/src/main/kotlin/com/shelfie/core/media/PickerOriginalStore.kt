package com.shelfie.core.media

import android.content.ContentResolver
import android.net.Uri
import androidx.core.net.toUri
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Exact private copies of images imported through Photo Picker or Android sharing.
 *
 * The source grant may disappear with the sending process. Keeping the original bytes
 * lets Shelfie index them later and hand those same bytes to a user-chosen Sharesheet
 * target. Files are excluded from Android backup by the app's include-only rules.
 */
@Singleton
class PickerOriginalStore @Inject constructor(
    @ApplicationContext private val context: android.content.Context,
    private val contentResolver: ContentResolver,
) {
    private val operationMutex = Mutex()

    internal var maxOriginalBytes: Long = MAX_ORIGINAL_BYTES
    internal var maxTotalOriginalBytes: Long = MAX_TOTAL_ORIGINAL_BYTES

    private val directory: File
        get() = File(context.filesDir, DIRECTORY).apply { mkdirs() }

    /**
     * A completed exact copy waiting for its Room row to commit.
     *
     * The new file has a generation-specific name, so the previous live file remains
     * usable until [commit]. DAO failure calls [rollback] and cannot orphan a new row.
     */
    class PendingOriginal internal constructor(
        val absolutePath: String,
        val bytesCopied: Long,
        private val commitAction: () -> Unit,
        private val rollbackAction: () -> Unit,
    ) {
        private var finished = false

        @Synchronized
        fun commit() {
            if (finished) return
            finished = true
            commitAction()
        }

        @Synchronized
        fun rollback() {
            if (finished) return
            finished = true
            rollbackAction()
        }
    }

    /** Copies [uri] without replacing the previous generation until Room succeeds. */
    suspend fun stage(
        key: String,
        uri: Uri,
        displayName: String,
        retainedPath: String? = null,
    ): PendingOriginal? = withContext(Dispatchers.IO) {
        operationMutex.withLock {
            if (!VALID_KEY.matches(key)) return@withLock null

            // Remove only generations that no current Room row can reference. A
            // crash before Room commit leaves a normal file here; the next attempt
            // recognizes it as unreferenced and cleans it before spending quota.
            directory.listFiles().orEmpty()
                .filter { it.name.endsWith(".part") }
                .forEach(File::delete)
            val retainedFile = retainedPath
                ?.let(::managedFile)
                ?.takeIf { it.name.startsWith("$key--") }
            committedFiles(key)
                .filterNot { it == retainedFile }
                .forEach(File::delete)
            val priorFiles = listOfNotNull(retainedFile?.takeIf(File::exists))

            val committedBytes = directory.listFiles()
                .orEmpty()
                .filter(::isCommittedFile)
                .sumOf(File::length)
            // The staged generation must fit alongside the retained one. This is
            // intentionally conservative: a process can die before Room commits,
            // and physical private storage must still remain within the hard cap.
            val remainingTotal = (maxTotalOriginalBytes - committedBytes).coerceAtLeast(0L)
            val remainingDevice = (directory.usableSpace - MIN_DEVICE_FREE_BYTES)
                .coerceAtLeast(0L)
            val byteLimit = minOf(maxOriginalBytes, remainingTotal, remainingDevice)
            if (byteLimit == 0L) return@withLock null

            val safeName = safeDisplayName(displayName)
            val target = File(directory, "$key--${UUID.randomUUID()}--$safeName")
            val temporary = File(directory, ".${target.name}.part")
            try {
                val input = contentResolver.openInputStream(uri) ?: return@withLock null
                var copied = 0L
                input.use { source ->
                    FileOutputStream(temporary).use { output ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = source.read(buffer)
                            if (count < 0) break
                            if (count == 0) continue
                            copied += count
                            if (copied > byteLimit) return@withLock null
                            output.write(buffer, 0, count)
                        }
                        output.fd.sync()
                    }
                }
                moveReplacing(temporary, target)
                PendingOriginal(
                    absolutePath = target.absolutePath,
                    bytesCopied = copied,
                    commitAction = {
                        priorFiles.forEach { old ->
                            if (old != target && old.exists()) old.delete()
                        }
                    },
                    rollbackAction = {
                        if (target.exists()) target.delete()
                    },
                )
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            } finally {
                if (temporary.exists()) temporary.delete()
            }
        }
    }

    /** Convenience for tests and callers without a second durable store. */
    suspend fun save(key: String, uri: Uri, displayName: String = "$key.image"): String? {
        val retainedPath = committedFiles(key)
            .maxByOrNull(File::lastModified)
            ?.absolutePath
        val pending = stage(key, uri, displayName, retainedPath) ?: return null
        pending.commit()
        return pending.absolutePath
    }

    /** Returns only readable files owned by Shelfie's exact-original directory. */
    fun managedFile(uriOrPath: String): File? {
        if (uriOrPath.isBlank()) return null
        val uri = uriOrPath.toUri()
        val path = when (uri.scheme?.lowercase()) {
            null -> uriOrPath
            ContentResolver.SCHEME_FILE -> uri.path
            else -> null
        } ?: return null

        return runCatching {
            val file = File(path).canonicalFile
            val root = directory.canonicalFile
            file.takeIf {
                it.parentFile == root &&
                    isCommittedFile(it) &&
                    it.isFile &&
                    it.canRead()
            }
        }.getOrNull()
    }

    /** Deletes exactly the file referenced by a live row. */
    fun deleteReferenced(uriOrPath: String): Boolean {
        val file = managedFile(uriOrPath) ?: return true
        return !file.exists() || file.delete() || !file.exists()
    }

    /** Best-effort cleanup for generations no row references. */
    fun deleteUnreferenced(key: String, retainedPath: String? = null) {
        if (!VALID_KEY.matches(key)) return
        val retained = retainedPath?.let(::managedFile)
        committedFiles(key)
            .filterNot { it == retained }
            .forEach { file -> if (file.exists()) file.delete() }
    }

    /** Deletes every generation for one imported image. */
    fun delete(key: String): Boolean {
        if (!VALID_KEY.matches(key)) return false
        var referencedDeleted = true
        committedFiles(key).forEach { file ->
            if (file.exists() && !file.delete() && file.exists()) referencedDeleted = false
        }
        return referencedDeleted
    }

    private fun committedFiles(key: String): List<File> = directory.listFiles()
        .orEmpty()
        .filter { file -> file.name.startsWith("$key--") && isCommittedFile(file) }

    private fun isCommittedFile(file: File): Boolean =
        file.isFile && !file.name.startsWith('.') && !file.name.endsWith(".part")

    private fun safeDisplayName(raw: String): String {
        val leaf = raw.substringAfterLast('/').substringAfterLast('\\').trim()
        val extension = leaf.substringAfterLast('.', "")
            .lowercase()
            .takeIf { it.matches(SAFE_EXTENSION) }
            ?: "bin"
        val rawBase = if (leaf.contains('.')) leaf.substringBeforeLast('.') else leaf
        val base = rawBase
            .map { character ->
                if (character.isLetterOrDigit() || character in SAFE_NAME_CHARACTERS) {
                    character
                } else {
                    '_'
                }
            }
            .joinToString("")
            .trim('.', ' ')
            .take(MAX_DISPLAY_NAME_LENGTH - extension.length - 1)
            .ifBlank { "image" }
        return "$base.$extension"
    }

    private fun moveReplacing(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    companion object {
        const val DIRECTORY = "picked_originals"
        const val MAX_ORIGINAL_BYTES = 128L * 1024L * 1024L
        const val MAX_TOTAL_ORIGINAL_BYTES = 512L * 1024L * 1024L
        const val MIN_DEVICE_FREE_BYTES = 128L * 1024L * 1024L
        private const val MAX_DISPLAY_NAME_LENGTH = 96
        private const val BUFFER_SIZE = 32 * 1024
        private val VALID_KEY = Regex("-?[0-9]+")
        private val SAFE_EXTENSION = Regex("[a-z0-9]{1,10}")
        private val SAFE_NAME_CHARACTERS = setOf('.', '-', '_', ' ')
    }
}
