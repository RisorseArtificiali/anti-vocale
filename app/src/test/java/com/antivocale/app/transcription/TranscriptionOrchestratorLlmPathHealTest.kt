package com.antivocale.app.transcription

import android.app.ActivityManager
import android.content.Context
import com.antivocale.app.data.catalog.BundledCatalog
import io.mockk.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * TASK-1241: the stored-directory heal. The 1.19.x download-completion bug
 * stored the variant DIRECTORY in the generic llm model path; the bundle
 * file is intact inside it. Both llm-lane loaders must resolve such a
 * value to its bundle FILE through the shared
 * [LlmTranscriptionBackend.litertlmBundleIn] walk and heal the preference
 * ONCE, so a user who hit the bug recovers at the next load with no
 * re-download. A stored value that resolves to nothing passes through
 * untouched: the backend keeps its honest verdict (file not found /
 * empty or truncated), never a silent no-model.
 *
 * The load gate stubs [TranscriptionBackendManager.setActiveBackend] to a
 * typed failure so the request aborts exactly at the load (the
 * MissingModelTest shape): every assertion below the fold proves what the
 * loader resolved BEFORE any downstream pipeline ran.
 */
class TranscriptionOrchestratorLlmPathHealTest : TranscriptionOrchestratorTestBase() {

    private val tempDirs = mutableListOf<File>()

    override fun baseSetUp() {
        super.baseSetUp()
        every { preferencesManager.inferenceProvider } returns flowOf("auto")
        every { preferencesManager.transcriptionLanguage } returns flowOf("auto")
    }

    @After
    fun tearDown() {
        tempDirs.forEach { it.deleteRecursively() }
        tempDirs.clear()
    }

    /** A cohere nano-de variant dir carrying its real catalog bundle file. */
    private fun variantDirWithBundle(): File {
        val variant = BundledCatalog.byId(BuiltInBackendIds.COHERE_TRANSCRIBE)!!.variant("nano-de")!!
        val parent = File(System.getProperty("java.io.tmpdir"), "llm-path-heal-${System.nanoTime()}")
        parent.mkdirs()
        tempDirs.add(parent)
        val dir = File(parent, variant.dirName)
        dir.mkdirs()
        variant.files.forEach { File(dir, it.name).writeText("fixture-bundle") }
        return dir
    }

    private fun variantDirWithoutBundle(): File {
        val parent = File(System.getProperty("java.io.tmpdir"), "llm-path-heal-empty-${System.nanoTime()}")
        parent.mkdirs()
        tempDirs.add(parent)
        val dir = File(parent, "cohere-transcribe-nano-fr")
        dir.mkdirs()
        return dir
    }

    private fun createMockContext(): Context =
        mockk<Context>(relaxed = true) {
            every { getSystemService(ActivityManager::class.java) } returns null
            every { filesDir } returns File(System.getProperty("java.io.tmpdir"), "ctx-${System.nanoTime()}").apply {
                mkdirs()
                tempDirs.add(this)
            }
        }

    /** The load gate: the load itself fails AFTER its path resolution, so
     *  every captured value below is the loader's own resolution. */
    private fun stubLoadFailsAtTheEngine() {
        every { preferencesManager.keepAliveTimeout } returns flowOf(5)
        every { preferencesManager.threadCount } returns flowOf(4)
        every { backendManager.hasActiveBackend() } returns false
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } answers {
            Result.failure(TranscriptionException.ModelLoadError("stubbed post-resolution failure"))
        }
    }

    private suspend fun runTextRequest(context: Context, scope: CoroutineScope): Result<String> =
        orchestrator.processRequest(
            taskId = "llm-path-heal-test",
            requestType = "text",
            filePath = null,
            overrides = RequestOverrides(prompt = "hi", source = null, sourcePackage = null),
            queuePosition = 1,
            queueTotal = 1,
            context = context,
            cacheDir = File("/cache"),
            listener = listener,
            coroutineScope = scope
        )

    @Test
    fun `loadLlmBackend heals a stored variant directory to its bundle file and persists it`() = runTest {
        val dir = variantDirWithBundle()
        val bundle = LlmTranscriptionBackend.litertlmBundleIn(dir)!!
        every { preferencesManager.transcriptionBackend } returns flowOf(LlmTranscriptionBackend.BACKEND_ID)
        every { preferencesManager.modelPath } returns flowOf(dir.absolutePath)
        stubLoadFailsAtTheEngine()

        val result = runTextRequest(createMockContext(), this)

        val configs = mutableListOf<BackendConfig>()
        coVerify { backendManager.setActiveBackend(LlmTranscriptionBackend.BACKEND_ID, any(), capture(configs)) }
        assertEquals("the engine must receive the bundle FILE, not the stored directory",
            bundle.absolutePath, (configs.first() as BackendConfig.LiteRTConfig).modelPath)
        coVerify { preferencesManager.saveModelPath(bundle.absolutePath) }
        assertTrue("the request aborts at the stubbed load gate",
            result.exceptionOrNull() is TranscriptionException.ModelLoadError)
    }

    @Test
    fun `loadCohereBackend resolves a stored directory instead of answering no-model`() = runTest {
        val dir = variantDirWithBundle()
        val bundle = LlmTranscriptionBackend.litertlmBundleIn(dir)!!
        every { preferencesManager.transcriptionBackend } returns flowOf(BuiltInBackendIds.COHERE_TRANSCRIBE)
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE) } returns flowOf(null)
        every { preferencesManager.modelPath } returns flowOf(dir.absolutePath)
        stubLoadFailsAtTheEngine()

        val result = runTextRequest(createMockContext(), this)

        val configs = mutableListOf<BackendConfig>()
        coVerify { backendManager.setActiveBackend(LlmTranscriptionBackend.BACKEND_ID, any(), capture(configs)) }
        assertEquals("the cohere lane must fall back to the generic directory RESOLVED to its bundle",
            bundle.absolutePath, (configs.first() as BackendConfig.LiteRTConfig).modelPath)
        coVerify { preferencesManager.saveModelPath(bundle.absolutePath) }
        assertTrue("the request aborts at the stubbed load gate",
            result.exceptionOrNull() is TranscriptionException.ModelLoadError)
    }

    @Test
    fun `a stored directory without a bundle passes through untouched and stays unhealed`() = runTest {
        val dir = variantDirWithoutBundle()
        every { preferencesManager.transcriptionBackend } returns flowOf(LlmTranscriptionBackend.BACKEND_ID)
        every { preferencesManager.modelPath } returns flowOf(dir.absolutePath)
        stubLoadFailsAtTheEngine()

        val result = runTextRequest(createMockContext(), this)

        val configs = mutableListOf<BackendConfig>()
        coVerify { backendManager.setActiveBackend(LlmTranscriptionBackend.BACKEND_ID, any(), capture(configs)) }
        assertEquals("an unresolvable value keeps the backend's honest verdict, not a silent no-model",
            dir.absolutePath, (configs.first() as BackendConfig.LiteRTConfig).modelPath)
        coVerify(exactly = 0) { preferencesManager.saveModelPath(any()) }
        assertTrue("the request aborts at the stubbed load gate",
            result.exceptionOrNull() is TranscriptionException.ModelLoadError)
    }
}
