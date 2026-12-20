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

        assertThat(service.sha256(uri.toString(), CONTENT.size + 1L)).isEqualTo(
            ContentDigestResult.Complete(EXPECTED_SHA_256, CONTENT.size.toLong()),
        )
    }

    @Test
    fun `digests file URI bytes`() = runTest {
        val file = temporaryFolder.newFile("copy with spaces.png").apply {
            writeBytes(CONTENT)
        }

        assertThat(service.sha256(Uri.fromFile(file).toString(), CONTENT.size + 1L)).isEqualTo(
            ContentDigestResult.Complete(EXPECTED_SHA_256, CONTENT.size.toLong()),
        )
    }

    @Test
    fun `digests schemeless picker path bytes`() = runTest {
        val file = temporaryFolder.newFile("picker-copy.jpg").apply {
            writeBytes(CONTENT)
        }

        assertThat(service.sha256(file.absolutePath, CONTENT.size + 1L)).isEqualTo(
            ContentDigestResult.Complete(EXPECTED_SHA_256, CONTENT.size.toLong()),
        )
    }

    @Test
    fun `streaming stops at byte limit without returning exact proof`() = runTest {
        val uri = Uri.parse("content://com.shelfie.test/large-digest")
        var streamedBytes = 0
        shadowOf(context.contentResolver).registerInputStreamSupplier(uri) {
            object : ByteArrayInputStream(ByteArray(100)) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val count = super.read(buffer, offset, length)
                    if (count > 0) streamedBytes += count
                    return count
                }
            }
        }

        val result = service.sha256(uri.toString(), maxBytes = 10)

        assertThat(result).isEqualTo(ContentDigestResult.LimitReached(bytesRead = 10))
        assertThat(streamedBytes).isEqualTo(10)
    }

    @Test
    fun `unchecked stream failure reports bytes already consumed`() = runTest {
        val uri = Uri.parse("content://com.shelfie.test/failing-digest")
        shadowOf(context.contentResolver).registerInputStreamSupplier(uri) {
            object : ByteArrayInputStream(ByteArray(100)) {
                var firstRead = true

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (!firstRead) throw IllegalStateException("forced stream failure")
                    firstRead = false
                    return super.read(buffer, offset, minOf(length, 2))
                }
            }
        }

        val result = service.sha256(uri.toString(), maxBytes = 10)

        assertThat(result).isEqualTo(ContentDigestResult.Unavailable(bytesRead = 2))
    }

    @Test
    fun `file exactly at limit remains unverified without an over-limit probe`() = runTest {
        val file = temporaryFolder.newFile("at-limit.jpg").apply { writeBytes(CONTENT) }

        val result = service.sha256(file.absolutePath, maxBytes = CONTENT.size.toLong())

        assertThat(result).isEqualTo(
            ContentDigestResult.LimitReached(bytesRead = CONTENT.size.toLong()),
        )
    }

    @Test
    fun `missing and non-local locations fail conservatively`() = runTest {
        assertThat(
            service.sha256(
                temporaryFolder.root.resolve("missing.jpg").absolutePath,
                maxBytes = 100,
            ),
        ).isEqualTo(ContentDigestResult.Unavailable())
        assertThat(
            service.sha256("https://example.com/image.jpg", maxBytes = 100),
        ).isEqualTo(ContentDigestResult.Unavailable())
    }

    private companion object {
        val CONTENT = "abc".encodeToByteArray()
        const val EXPECTED_SHA_256 =
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    }
}
