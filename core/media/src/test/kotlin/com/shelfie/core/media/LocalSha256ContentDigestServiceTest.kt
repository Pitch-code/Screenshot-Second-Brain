package com.shelfie.core.media

import android.content.Context
import android.net.Uri
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LocalSha256ContentDigestServiceTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var service: LocalSha256ContentDigestService

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        service = LocalSha256ContentDigestService(context.contentResolver)
    }

    @Test
    fun `digests content URI bytes`() = runTest {
        val uri = Uri.parse("content://com.shelfie.test/digest")
        shadowOf(context.contentResolver).registerInputStreamSupplier(uri) {
            ByteArrayInputStream(CONTENT)
        }

        assertThat(service.sha256(uri.toString())).isEqualTo(EXPECTED_SHA_256)
    }

    @Test
    fun `digests file URI bytes`() = runTest {
        val file = temporaryFolder.newFile("copy with spaces.png").apply {
            writeBytes(CONTENT)
        }

        assertThat(service.sha256(Uri.fromFile(file).toString())).isEqualTo(EXPECTED_SHA_256)
    }

    @Test
    fun `digests schemeless picker path bytes`() = runTest {
        val file = temporaryFolder.newFile("picker-copy.jpg").apply {
            writeBytes(CONTENT)
        }

        assertThat(service.sha256(file.absolutePath)).isEqualTo(EXPECTED_SHA_256)
    }

    @Test
    fun `missing and non-local locations fail conservatively`() = runTest {
        assertThat(service.sha256(temporaryFolder.root.resolve("missing.jpg").absolutePath)).isNull()
        assertThat(service.sha256("https://example.com/image.jpg")).isNull()
    }

    private companion object {
        val CONTENT = "abc".encodeToByteArray()
        const val EXPECTED_SHA_256 =
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    }
}
