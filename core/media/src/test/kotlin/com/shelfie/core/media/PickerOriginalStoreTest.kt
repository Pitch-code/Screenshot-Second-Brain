package com.shelfie.core.media

import android.net.Uri
import com.google.common.truth.Truth.assertThat
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PickerOriginalStoreTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var directory: File
    private lateinit var store: PickerOriginalStore

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        directory = File(context.filesDir, PickerOriginalStore.DIRECTORY)
        directory.deleteRecursively()
        store = PickerOriginalStore(context, context.contentResolver)
    }

    @After
    fun tearDown() {
        directory.deleteRecursively()
    }

    @Test
    fun `save preserves exact bytes and exposes only managed files`() = runTest {
        val bytes = ByteArray(32_000) { index -> (index % 251).toByte() }
        val source = File(temporaryFolder.root, "source.png").apply { writeBytes(bytes) }

        val path = checkNotNull(store.save("-42", Uri.fromFile(source)))
        val saved = File(path)

        assertThat(saved.readBytes()).isEqualTo(bytes)
        assertThat(store.managedFile(path)).isEqualTo(saved.canonicalFile)
        assertThat(store.managedFile(source.absolutePath)).isNull()
        assertThat(store.save("../../escape", Uri.fromFile(source))).isNull()
    }

    @Test
    fun `failed replacement preserves previous exact copy`() = runTest {
        val firstBytes = "first exact bytes".encodeToByteArray()
        val source = File(temporaryFolder.root, "first.png").apply { writeBytes(firstBytes) }
        val path = checkNotNull(store.save("-7", Uri.fromFile(source)))

        val missing = File(temporaryFolder.root, "missing.png")
        assertThat(store.save("-7", Uri.fromFile(missing))).isNull()

        assertThat(File(path).readBytes()).isEqualTo(firstBytes)
    }

    @Test
    fun `staged replacement rolls back or commits without breaking previous file`() = runTest {
        val first = File(temporaryFolder.root, "first.png").apply { writeText("first") }
        val firstPath = checkNotNull(store.save("-8", Uri.fromFile(first), "first.png"))

        val second = File(temporaryFolder.root, "second.png").apply { writeText("second") }
        val rolledBack = checkNotNull(
            store.stage("-8", Uri.fromFile(second), "second.png", retainedPath = firstPath),
        )
        rolledBack.rollback()
        assertThat(File(firstPath).readText()).isEqualTo("first")
        assertThat(File(rolledBack.absolutePath).exists()).isFalse()

        val committed = checkNotNull(
            store.stage("-8", Uri.fromFile(second), "second.png", retainedPath = firstPath),
        )
        committed.commit()
        assertThat(File(committed.absolutePath).readText()).isEqualTo("second")
        assertThat(File(firstPath).exists()).isFalse()
    }

    @Test
    fun `per-file and total quotas bound private storage`() = runTest {
        store.maxOriginalBytes = 5
        val oversized = File(temporaryFolder.root, "large.png").apply { writeText("123456") }
        assertThat(store.save("-10", Uri.fromFile(oversized), "large.png")).isNull()
        assertThat(directory.listFiles().orEmpty()).isEmpty()

        store.maxOriginalBytes = 100
        store.maxTotalOriginalBytes = 8
        val first = File(temporaryFolder.root, "first.png").apply { writeText("12345") }
        val second = File(temporaryFolder.root, "second.png").apply { writeText("67890") }
        val firstPath = checkNotNull(store.save("-11", Uri.fromFile(first), "first.png"))
        assertThat(store.save("-12", Uri.fromFile(second), "second.png")).isNull()

        // Replacement also needs temporary physical headroom for both generations;
        // a crash before Room commit can never exceed the hard cap.
        assertThat(store.save("-11", Uri.fromFile(second), "second.png")).isNull()
        assertThat(File(firstPath).readText()).isEqualTo("12345")
        assertThat(directory.listFiles().orEmpty().sumOf(File::length)).isAtMost(8)

        store.maxTotalOriginalBytes = 10
        assertThat(store.save("-11", Uri.fromFile(second), "second.png")).isNotNull()
        assertThat(directory.listFiles().orEmpty().sumOf(File::length)).isAtMost(10)
    }

    @Test
    fun `crash generations are counted globally and cleaned when key is unreferenced`() = runTest {
        store.maxOriginalBytes = 100
        store.maxTotalOriginalBytes = 8
        val first = File(temporaryFolder.root, "first.png").apply { writeText("12345") }
        val second = File(temporaryFolder.root, "second.png").apply { writeText("67890") }

        val interrupted = checkNotNull(store.stage("-20", Uri.fromFile(first), "first.png"))
        // No commit/rollback simulates process loss after the atomic rename.
        assertThat(store.stage("-21", Uri.fromFile(second), "second.png")).isNull()

        val recovered = checkNotNull(
            store.stage("-20", Uri.fromFile(second), "second.png", retainedPath = null),
        )
        recovered.commit()
        assertThat(File(interrupted.absolutePath).exists()).isFalse()
        assertThat(File(recovered.absolutePath).readText()).isEqualTo("67890")
        assertThat(directory.listFiles().orEmpty().sumOf(File::length)).isAtMost(8)
    }

    @Test
    fun `delete handles present and already absent originals`() = runTest {
        val source = File(temporaryFolder.root, "source.png").apply { writeText("bytes") }
        val path = checkNotNull(store.save("-9", Uri.fromFile(source)))
        assertThat(File(path).exists()).isTrue()

        assertThat(store.delete("-9")).isTrue()
        assertThat(File(path).exists()).isFalse()
        assertThat(store.delete("-9")).isTrue()
    }
}
