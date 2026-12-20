package com.shelfie.core.media

import android.content.ContentResolver
import android.content.IntentSender
import android.net.Uri
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Creates Android's system-owned media mutation confirmations.
 *
 * Kept behind this small boundary so deletion orchestration can be exercised with
 * real Room and files without trying to fake static MediaStore APIs.
 */
interface MediaStoreRequestFactory {
    fun createPermanentDeleteRequest(uris: List<Uri>): IntentSender
    fun createTrashRequest(uris: List<Uri>, trash: Boolean): IntentSender
}

@Singleton
class AndroidMediaStoreRequestFactory @Inject constructor(
    private val contentResolver: ContentResolver,
) : MediaStoreRequestFactory {

    @RequiresApi(30)
    override fun createPermanentDeleteRequest(uris: List<Uri>): IntentSender =
        MediaStore.createDeleteRequest(contentResolver, uris).intentSender

    @RequiresApi(30)
    override fun createTrashRequest(uris: List<Uri>, trash: Boolean): IntentSender =
        MediaStore.createTrashRequest(contentResolver, uris, trash).intentSender
}
