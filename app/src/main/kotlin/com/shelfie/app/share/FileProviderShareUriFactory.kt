package com.shelfie.app.share

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import com.shelfie.core.media.PrivateShareUriFactory
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class FileProviderShareUriFactory @Inject constructor(
    @ApplicationContext private val context: Context,
) : PrivateShareUriFactory {
    override fun uriFor(file: File): Uri = FileProvider.getUriForFile(
        context,
        "${context.packageName}.fileprovider",
        file,
    )
}
