package com.antivocale.app.transcription

import android.content.Context
import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.data.catalog.CatalogDisplay
import com.antivocale.app.data.catalog.CatalogEntry
import com.antivocale.app.data.catalog.CatalogFile
import com.antivocale.app.data.catalog.CatalogPin
import com.antivocale.app.data.catalog.CatalogSource
import com.antivocale.app.data.catalog.CatalogVariant
import com.antivocale.app.manager.LlmManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/**
 * TASK-1177: the llm/exec lane under the TASK-661 integrity contract. A
 * catalog-pinned variant directory (every Cohere bundle is one) must pass the
 * sha-pin gate at initialize BEFORE the native lane is touched; a corrupt
 * bundle yields the typed [TranscriptionException.CorruptModelFiles] the
 * orchestrator heals on, with the files left on disk so the verdict is
 * repeatable. Dirs that name no catalog variant (the legacy flat Gemma
 * files/ dir, external imports) keep today's ungated path.
 */
class LlmTranscriptionBackendIntegrityTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val llmManager = mockk<LlmManager>()
    private val context = mockk<Context>(relaxed = true)
    private val appContext = mockk<Context>(relaxed = true)

    private val bundleName = "cohere-test.litertlm"
    private val goodBytes = "pin-valid bundle payload".toByteArray()
    private val pin = sha256(goodBytes)

    @Before
    fun setUp() {
        every { context.applicationContext } returns appContext
        every { context.filesDir } returns tmp.newFolder("files")
        coEvery { llmManager.initialize(any(), any()) } returns Result.success(Unit)
    }

    @After
    fun tearDown() {
        // BundledCatalog's cache is process-global; a seeded catalog must not
        // leak into other tests (they re-seed or parse the real asset).
        BundledCatalog.seed(emptyList())
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** A catalog whose single entry pins [bundleName] under dirName
     *  [dirName]; [pinHistory] rides the file (TASK-1226's post-repin
     *  fixture shape, empty for the plain-pin tests). */
    private fun seedCatalog(dirName: String, pinHistory: List<CatalogPin> = emptyList()) {
        val entry = CatalogEntry(
            id = "test-cohere",
            runtime = "litertlm",
            modelType = "",
            family = "",
            display = CatalogDisplay.Literal("Test Cohere"),
            variants = listOf(CatalogVariant(
                name = "v1",
                dirName = dirName,
                estimatedSizeMB = 1L,
                source = CatalogSource(kind = "huggingface", repo = "test/cohere"),
                files = listOf(CatalogFile(name = bundleName, sha256 = pin, pinHistory = pinHistory)),
            )),
        )
        BundledCatalog.seed(listOf(entry))
    }

    private fun backend() = LlmTranscriptionBackend(llmManager)

    @Test
    fun `a corrupt pinned bundle fails CorruptModelFiles before the native lane`() = runTest {
        val dir = tmp.newFolder("cohere-dir")
        seedCatalog(dir.name)
        // Same length as the good payload, different bytes: only a content
        // check catches it (the truncation class the task was filed on).
        File(dir, bundleName).writeBytes("0in-valid bundle payload".toByteArray())

        val result = backend().initialize(context, BackendConfig.LiteRTConfig(
            modelPath = File(dir, bundleName).absolutePath))

        assertTrue(result.isFailure)
        val e = result.exceptionOrNull()
        assertTrue("expected CorruptModelFiles, got: $e",
            e is TranscriptionException.CorruptModelFiles)
        // The failed files STAY on disk (TASK-660 F1: the verdict must stay
        // repeatable; the orchestrator's heal owns the deletion).
        assertTrue(File(dir, bundleName).isFile)
        // The native lane is never touched with corrupt bytes.
        coVerify(exactly = 0) { llmManager.initialize(any(), any()) }
    }

    @Test
    fun `a pin-valid bundle proceeds to the engine`() = runTest {
        val dir = tmp.newFolder("cohere-dir")
        seedCatalog(dir.name)
        File(dir, bundleName).writeBytes(goodBytes)

        val result = backend().initialize(context, BackendConfig.LiteRTConfig(
            modelPath = File(dir, bundleName).absolutePath))

        assertTrue(result.isSuccess)
        coVerify(exactly = 1) { llmManager.initialize(any(), File(dir, bundleName).absolutePath) }
    }

    @Test
    fun `a dir naming no catalog variant keeps the ungated path`() = runTest {
        // The legacy flat Gemma layout: files/ as the parent "dir".
        val modelsDir = tmp.newFolder("models")
        val bundle = File(modelsDir, "gemma-x.litertlm").apply { writeText("gemma bytes") }
        BundledCatalog.seed(emptyList())

        val result = backend().initialize(context, BackendConfig.LiteRTConfig(
            modelPath = bundle.absolutePath))

        assertTrue(result.isSuccess)
        coVerify(exactly = 1) { llmManager.initialize(any(), bundle.absolutePath) }
    }

    @Test
    fun `an effectively empty variant dir is the healable corrupt verdict`() = runTest {
        // A pin target that is a directory (not a regular file) leaves the dir
        // without any file: the STRUCTURAL half answers "directory is empty",
        // which the gate types as the healable CorruptModelFiles (the verdict
        // the heal deletes on). The pin pass itself skips non-files (an EIO on
        // a real file is the unreadable arm, pinned by ModelDirIntegrity's own
        // tests).
        val dir = tmp.newFolder("cohere-dir")
        seedCatalog(dir.name)
        File(dir, bundleName).mkdirs()

        val result = backend().initialize(context, BackendConfig.LiteRTConfig(
            modelPath = File(dir, bundleName).absolutePath))

        assertTrue(result.isFailure)
        assertTrue("expected CorruptModelFiles, got: ${result.exceptionOrNull()}",
            result.exceptionOrNull() is TranscriptionException.CorruptModelFiles)
        coVerify(exactly = 0) { llmManager.initialize(any(), any()) }
    }

    @Test
    fun `a retired gemma-3n directory keeps the ungated path`() = runTest {
        // TASK-1223 AC2's test leg: the gate self-selects on a catalog
        // dirName match, and the 3n variants left the bundled catalog, so a
        // dir named gemma-3n-e2b answers null (ungated) exactly like the
        // legacy flat layout: an installed copy loads after the upgrade.
        seedCatalogForTest()
        val dir = File(tmp.getRoot(), "gemma-3n-e2b").apply { mkdirs() }
        val bundle = File(dir, "gemma-3n-E2B-it-int4.litertlm").apply { writeText("staged stand-in") }
        // Precondition the gate reads: the dir name matches NO litertlm
        // catalog variant's dirName anymore.
        assertTrue(BundledCatalog.entries().filter { it.runtime == "litertlm" }
            .none { e -> e.variants.any { it.dirName == dir.name } })

        val result = backend().initialize(context, BackendConfig.LiteRTConfig(
            modelPath = bundle.absolutePath))

        assertTrue(result.isSuccess)
        coVerify(exactly = 1) { llmManager.initialize(any(), bundle.absolutePath) }
    }

    // ---- shipped-pin history (TASK-1226 slice 1) ----

    /** The pre-repin revision's bytes, superseded by [goodBytes]. */
    private val oldBytes = "old-revision bundle payload".toByteArray()

    @Test
    fun `a bundle whose bytes match an older shipped pin initializes through the history`() = runTest {
        // The catalog re-pinned to newBytes, the install holds the OLD
        // shipped revision (the gemma-4 transition class, TASK-1222): the
        // load gate accepts the history row, so the native lane runs.
        val dir = tmp.newFolder("cohere-dir")
        seedCatalog(dir.name, listOf(CatalogPin(bundleName, sha256(oldBytes))))
        File(dir, bundleName).writeBytes(oldBytes)

        val result = backend().initialize(context, BackendConfig.LiteRTConfig(
            modelPath = File(dir, bundleName).absolutePath))

        assertTrue("an old-pin install must keep loading, got: ${result.exceptionOrNull()}",
            result.isSuccess)
        coVerify(exactly = 1) { llmManager.initialize(any(), File(dir, bundleName).absolutePath) }
    }

    @Test
    fun `bytes matching no shipped revision still fail CorruptModelFiles with the history present`() = runTest {
        val dir = tmp.newFolder("cohere-dir")
        seedCatalog(dir.name, listOf(CatalogPin(bundleName, sha256(oldBytes))))
        File(dir, bundleName).writeBytes("0nknown-revision payload".toByteArray())

        val result = backend().initialize(context, BackendConfig.LiteRTConfig(
            modelPath = File(dir, bundleName).absolutePath))

        assertTrue(result.isFailure)
        assertTrue("expected CorruptModelFiles, got: ${result.exceptionOrNull()}",
            result.exceptionOrNull() is TranscriptionException.CorruptModelFiles)
        coVerify(exactly = 0) { llmManager.initialize(any(), any()) }
    }
}
