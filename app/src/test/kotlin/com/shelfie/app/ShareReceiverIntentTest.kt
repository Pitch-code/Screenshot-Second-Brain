package com.shelfie.app

import android.content.ClipData
import android.content.ClipDescription
import android.content.Intent
import android.net.Uri
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.media.PickerImporter
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShareReceiverIntentTest {

    @Test
    fun `multiple inbound streams merge ClipData deduplicate and enforce count cap`() {
        val extras = ArrayList((0 until 80).map { Uri.parse("content://sender/$it") })
        val clip = ClipData(
            ClipDescription("images", arrayOf("image/png")),
            ClipData.Item(extras.first()),
        ).also { data ->
            (80 until 150).forEach { index ->
                data.addItem(ClipData.Item(Uri.parse("content://sender/$index")))
            }
        }
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, extras)
            clipData = clip
        }

        val extracted = extractSharedImageUris(intent)

        assertThat(extracted).hasSize(PickerImporter.MAX_IMPORT_IMAGES)
        assertThat(extracted.first()).isEqualTo(Uri.parse("content://sender/0"))
        assertThat(extracted.last()).isEqualTo(Uri.parse("content://sender/99"))
    }

    @Test
    fun `unrelated actions cannot import ClipData`() {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            clipData = ClipData.newPlainText("not an image share", "private")
        }

        assertThat(extractSharedImageUris(intent)).isEmpty()
    }
}
