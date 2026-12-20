package com.shelfie.core.media

import android.content.ClipData
import android.content.ClipDescription
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.core.net.toUri
import com.shelfie.core.database.dao.SQL_ID_CHUNK
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.model.ScreenshotSource
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Converts an app-private picker original into a temporary read-only content URI. */
fun interface PrivateShareUriFactory {
    fun uriFor(file: File): Uri
}

enum class ImageShareFailureReason {
    MISSING_ROW,
    MISSING_OR_UNREADABLE,
    ORIGINAL_UNAVAILABLE,
    SELECTION_LIMIT,
}

data class ImageShareFailure(
    val screenshotId: Long,
    val reason: ImageShareFailureReason,
)

sealed interface ImageSharePreparation {
    data class Ready(
        val chooserIntent: Intent,
        val sharedIds: Set<Long>,
        val failures: List<ImageShareFailure>,
    ) : ImageSharePreparation {
        val sharedCount: Int get() = sharedIds.size
    }

    data class NothingShareable(
        val failures: List<ImageShareFailure>,
    ) : ImageSharePreparation
}

/** Prepares one or several original images for Android Sharesheet. */
@Singleton
class ScreenshotImageSharer @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: ScreenshotDao,
    private val originalStore: PickerOriginalStore,
    private val privateUriFactory: PrivateShareUriFactory,
) {
    private val contentResolver: ContentResolver get() = context.contentResolver

    suspend fun prepare(ids: Collection<Long>): ImageSharePreparation =
        withContext(Dispatchers.IO) {
            val requested = ids.distinct()
            if (requested.isEmpty()) {
                return@withContext ImageSharePreparation.NothingShareable(emptyList())
            }

            val withinLimit = requested.take(MAX_SHARE_IMAGES)
            val rowsById = withinLimit
                .chunked(SQL_ID_CHUNK)
                .flatMap { dao.byIds(it) }
                .associateBy(ScreenshotEntity::id)
            val failures = mutableListOf<ImageShareFailure>()
            val streams = mutableListOf<ShareStream>()

            withinLimit.forEach { id ->
                val row = rowsById[id]
                if (row == null || row.isDeleted) {
                    failures += ImageShareFailure(id, ImageShareFailureReason.MISSING_ROW)
                } else {
                    prepareRow(row)?.let(streams::add)
                        ?: failures.add(
                            ImageShareFailure(
                                id,
                                if (row.source == ScreenshotSource.PICKER) {
                                    ImageShareFailureReason.ORIGINAL_UNAVAILABLE
                                } else {
                                    ImageShareFailureReason.MISSING_OR_UNREADABLE
                                },
                            ),
                        )
                }
            }
            requested.drop(MAX_SHARE_IMAGES).forEach { id ->
                failures += ImageShareFailure(id, ImageShareFailureReason.SELECTION_LIMIT)
            }

            if (streams.isEmpty()) {
                return@withContext ImageSharePreparation.NothingShareable(failures)
            }
            ImageSharePreparation.Ready(
                chooserIntent = buildChooser(streams),
                sharedIds = streams.mapTo(linkedSetOf(), ShareStream::screenshotId),
                failures = failures,
            )
        }

    private fun prepareRow(row: ScreenshotEntity): ShareStream? = try {
        when (row.source) {
            ScreenshotSource.MEDIA_STORE -> {
                val uri = row.uri.toUri()
                if (uri.scheme != ContentResolver.SCHEME_CONTENT) return null
                contentResolver.openAssetFileDescriptor(uri, "r")?.use {
                    ShareStream(
                        screenshotId = row.id,
                        uri = uri,
                        mimeType = imageMimeType(contentResolver.getType(uri), row.displayName),
                    )
                }
            }

            ScreenshotSource.PICKER -> {
                val file = originalStore.managedFile(row.uri) ?: return null
                val uri = privateUriFactory.uriFor(file)
                ShareStream(
                    screenshotId = row.id,
                    uri = uri,
                    mimeType = imageMimeType(null, file.name),
                )
            }
        }
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }

    private fun buildChooser(streams: List<ShareStream>): Intent {
        val uris = ArrayList(streams.map(ShareStream::uri))
        val mimeTypes = streams.map(ShareStream::mimeType).distinct()
        val commonMime = mimeTypes.singleOrNull() ?: "image/*"
        val action = if (uris.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE
        val clipData = ClipData(
            ClipDescription("Shelfie images", arrayOf(commonMime)),
            ClipData.Item(uris.first()),
        ).also { clip ->
            uris.drop(1).forEach { uri -> clip.addItem(ClipData.Item(uri)) }
        }
        val sendIntent = Intent(action).apply {
            type = commonMime
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            this.clipData = clipData
            if (uris.size == 1) {
                putExtra(Intent.EXTRA_STREAM, uris.first())
            } else {
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            }
        }

        return Intent.createChooser(
            sendIntent,
            context.getString(R.string.share_images_chooser_title),
        ).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putExtra(
                Intent.EXTRA_EXCLUDE_COMPONENTS,
                arrayOf(ComponentName(context.packageName, SHARE_RECEIVER_ACTIVITY_CLASS)),
            )
        }
    }

    private fun imageMimeType(providerType: String?, displayName: String): String {
        providerType?.takeIf { it.startsWith("image/") }?.let { return it }
        val extension = displayName.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(extension)
            ?.takeIf { it.startsWith("image/") }
            ?: "image/*"
    }

    private data class ShareStream(
        val screenshotId: Long,
        val uri: Uri,
        val mimeType: String,
    )

    companion object {
        const val MAX_SHARE_IMAGES = 100
        const val SHARE_RECEIVER_ACTIVITY_CLASS = "com.shelfie.app.ShareReceiverActivity"
    }
}
