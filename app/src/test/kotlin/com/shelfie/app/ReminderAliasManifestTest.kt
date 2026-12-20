package com.shelfie.app

import android.content.ComponentName
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.media.PickerOriginalStore
import com.shelfie.core.media.REMINDER_ACTIVITY_ALIAS_CLASS_NAME
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReminderAliasManifestTest {

    @Suppress("DEPRECATION")
    @Test
    fun `reminder alias targets MainActivity but is not exported`() {
        val context = RuntimeEnvironment.getApplication()
        val packageManager: PackageManager = context.packageManager
        val alias = packageManager.getActivityInfo(
            ComponentName(context.packageName, REMINDER_ACTIVITY_ALIAS_CLASS_NAME),
            0,
        )
        val launcher = packageManager.getActivityInfo(
            ComponentName(context, MainActivity::class.java),
            0,
        )

        assertThat(alias.exported).isFalse()
        assertThat(alias.targetActivity).isEqualTo(MainActivity::class.java.name)
        assertThat(launcher.exported).isTrue()
    }

    @Suppress("DEPRECATION")
    @Test
    fun `share provider exposes only picked originals with temporary grants`() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val authority = "${context.packageName}.fileprovider"
        val provider = context.packageManager.getProviderInfo(
            ComponentName(context, FileProvider::class.java),
            0,
        )
        assertThat(provider.authority).isEqualTo(authority)
        assertThat(provider.exported).isFalse()
        assertThat(provider.grantUriPermissions).isTrue()

        val root = File(context.filesDir, PickerOriginalStore.DIRECTORY).apply {
            deleteRecursively()
            mkdirs()
        }
        val source = File(context.cacheDir, "provider-source.jpg").apply {
            writeText("exact private bytes")
        }
        val original = File(
            checkNotNull(
                PickerOriginalStore(context, context.contentResolver).save(
                    key = "-1",
                    uri = Uri.fromFile(source),
                    displayName = "Screenshot.jpg",
                ),
            ),
        )
        val uri = FileProvider.getUriForFile(context, authority, original)
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        assertThat(bytes).isEqualTo(original.readBytes())
        assertThat(context.contentResolver.getType(uri)).isEqualTo("image/jpeg")
        val displayedName = context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            cursor.takeIf { it.moveToFirst() }?.getString(0)
        }
        assertThat(displayedName).endsWith("Screenshot.jpg")

        var outsideRejected = false
        try {
            FileProvider.getUriForFile(
                context,
                authority,
                File(context.filesDir, "not-shareable.txt").apply { writeText("private") },
            )
        } catch (_: IllegalArgumentException) {
            outsideRejected = true
        }
        assertThat(outsideRejected).isTrue()
        root.deleteRecursively()
    }
}
