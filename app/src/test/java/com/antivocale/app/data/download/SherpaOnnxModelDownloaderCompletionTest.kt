package com.antivocale.app.data.download

import android.content.Context
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkStatic
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/**
 * TASK-1177 AC#2: the download completion path verifies the catalog pin
 * BEFORE the file is treated as landed. A .litertlm whose bytes do not match
 * the pinned sha (the maintainer's 3,440-byte truncated-bundle class, filed
 * 2026-12-12) must fail the completion with the SHA message and the variant
 * dir deleted, so no corrupt bundle can persist as "downloaded" for days.
 * The HTTP layer is mocked at the shared [downloadWithRetry] seam: the stub
 * "lands" wrong-content bytes and reports success, isolating the completion
 * verification this test exists to pin.
 */
class SherpaOnnxModelDownloaderCompletionTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context = mockk<Context>(relaxed = true)
    private lateinit var storage: File

    @Before
    fun setUp() {
        storage = tmp.newFolder("storage")
        every { context.applicationContext } returns context
        every { context.filesDir } returns tmp.newFolder("files")
        // No network in unit tests: the pin-override channel consults nothing
        // and answers "no overrides" for every verdict.
        PinOverrides.fetcher = { null }
    }

    @After
    fun tearDown() {
        PinOverrides.fetcher = null
        io.mockk.unmockkStatic(::downloadWithRetry)
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun config(dirName: String, pin: String): SherpaOnnxModelConfig<String> =
        SherpaOnnxModelConfig<String>(
            tag = "CompletionTest",
            modelDirNames = mapOf("k" to dirName),
            hfFileNames = mapOf("k" to listOf("bundle.litertlm")),
            estimatedSizeMB = { 1 },
            modelStorageDir = { storage },
            isValidModel = { dir -> File(dir, "bundle.litertlm").isFile },
            expectedSha256 = mapOf("k" to mapOf("bundle.litertlm" to pin)),
            hfRepoNames = mapOf("k" to "example/cohere"),
        )

    private fun stubLanding(bytes: ByteArray) {
        io.mockk.mockkStatic(::downloadWithRetry)
        coEvery {
            downloadWithRetry(any(), any(), any(), any(), any(), any(), any(), any(), any())
        } answers {
            val cfg = firstArg<DownloadConfig>()
            cfg.targetFile.writeBytes(bytes)
            Result.success(cfg.targetFile)
        }
    }

    @Test
    fun `a pin-mismatched litertlm is rejected and the dir deleted at completion`() = runTest {
        val pin = sha256("the good bundle bytes".toByteArray())
        stubLanding("0he good bundle bytes".toByteArray()) // same length, different bytes

        val result = SherpaOnnxModelDownloader(config("cohere-test-v1", pin))
            .downloadModel(context, "k")

        assertTrue("expected failure, got success: ${result.getOrNull()}",
            result.isFailure)
        assertEquals("SHA256 verification failed for: bundle.litertlm. Files may be corrupted.",
            result.exceptionOrNull()?.message)
        // The variant dir is gone: nothing corrupt persists as landed.
        assertFalse(File(storage, "cohere-test-v1").exists())
    }

    @Test
    fun `a pin-valid litertlm completes and stays`() = runTest {
        val good = "the good bundle bytes".toByteArray()
        stubLanding(good)

        val result = SherpaOnnxModelDownloader(config("cohere-test-v2", sha256(good)))
            .downloadModel(context, "k")

        assertTrue("expected success, got: ${result.exceptionOrNull()}",
            result.isSuccess)
        assertTrue(File(storage, "cohere-test-v2/bundle.litertlm").isFile)
    }

    // ==================== TASK-1226 slice 3: the fresh lane's acceptance arm ====================

    /** Isolates the process-wide acceptance store per test. */
    @org.junit.Before
    fun resetAcceptanceStore() {
        RevisionAcceptanceStore.resetForTest(tmp.newFolder())
    }

    @Test
    fun `a hash accepted through the update flow passes the fresh lane without reopening 1222`() = runTest {
        // The user accepted an upstream revision through the update flow,
        // then deleted and re-downloaded the variant: the branch serves the
        // accepted bytes, which no catalog pin knows. The mismatch step must
        // honor the acceptance store like the pin-override channel, or every
        // re-download self-deletes at the pinned-sha check (the TASK-1222
        // class re-opened through the back door).
        val accepted = "the accepted revision bytes".toByteArray()
        RevisionAcceptanceStore.record("cohere-acc-v1", "bundle.litertlm", sha256(accepted))
        stubLanding(accepted)

        val result = SherpaOnnxModelDownloader(config(
            "cohere-acc-v1", sha256("the original pin".toByteArray())))
            .downloadModel(context, "k")

        assertTrue("expected success, got: ${result.exceptionOrNull()}",
            result.isSuccess)
        assertTrue(File(storage, "cohere-acc-v1/bundle.litertlm").isFile)
    }
}
