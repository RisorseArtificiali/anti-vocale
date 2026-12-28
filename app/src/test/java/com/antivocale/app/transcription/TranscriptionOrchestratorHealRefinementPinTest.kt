package com.antivocale.app.transcription

import android.app.ActivityManager
import android.content.Context
import com.antivocale.app.data.catalog.BundledCatalog
import io.mockk.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * TASK-1320: the no-sibling heal arms own the same dangling-pin scrub the
 * delete arms carry (ModelViewModel's no-fallback delete, deleteGemmaVariant,
 * ExternalModelDeleter). An entry whose LAST loadable variant heals away is
 * not-installed from that moment, and a refinement pin naming it keeps
 * resolving the two-pass accurate side to a load nothing can satisfy
 * (DanglingBackendCleaner nets EXTERNAL pins only, so nothing else scrubs a
 * built-in pin on this path). Both arms here (the sherpa catalog lane
 * through healModelDir and the Cohere keyed lane through loadCohereBackend)
 * must reset the pin when, and only when, it names the healed entry.
 */
class TranscriptionOrchestratorHealRefinementPinTest : TranscriptionOrchestratorTestBase() {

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

    /**
     * The corrupt turbo fixture from TranscriptionOrchestratorCorruptModelTest:
     * healthy files around an all-zeros encoder, the typed verdict's exact
     * shape. The dir sits OUTSIDE the manager's storage root, so the heal's
     * sibling resolution finds nothing: the no-sibling arm.
     */
    private fun createCorruptTurboDir(): File {
        val entry = BundledCatalog.byId(BuiltInBackendIds.WHISPER)!!
        val variant = entry.variant("turbo")!!
        val parent = File(System.getProperty("java.io.tmpdir"), "heal-pin-${System.nanoTime()}")
        parent.mkdirs()
        tempDirs.add(parent)
        val variantDir = File(parent, variant.dirName)
        variantDir.mkdirs()
        variant.files.forEach { f ->
            val file = File(variantDir, f.name)
            when {
                f.name.endsWith(".onnx") && f.name.contains("encoder") ->
                    file.writeBytes(ByteArray(2048))
                f.name.endsWith(".onnx") ->
                    file.writeBytes(ByteArray(2048).also { it[0] = 0x08 })
                else -> file.writeText((1..100).joinToString("\n") { "tok$it $it" })
            }
        }
        return variantDir
    }

    private fun createMockContext(): Context =
        mockk<Context>(relaxed = true) {
            every { getSystemService(ActivityManager::class.java) } returns null
            every { filesDir } returns File(System.getProperty("java.io.tmpdir"), "ctx-${System.nanoTime()}").apply {
                mkdirs()
                tempDirs.add(this)
            }
        }

    private suspend fun runTextRequest(context: Context, scope: CoroutineScope): Result<String> =
        orchestrator.processRequest(
            taskId = "heal-refinement-pin-test",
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
    fun `sherpa no-sibling heal resets a refinement pin naming the entry`() = runTest {
        val dir = createCorruptTurboDir()
        every { preferencesManager.transcriptionBackend } returns flowOf(BuiltInBackendIds.WHISPER)
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.WHISPER) } returns flowOf(dir.absolutePath)
        every { preferencesManager.threadCount } returns flowOf(4)
        every { preferencesManager.keepAliveTimeout } returns flowOf(5)
        every { preferencesManager.refinementModelBackendId } returns flowOf(BuiltInBackendIds.WHISPER)
        // TASK-1329: the scrub is the manager's one-step member now; the
        // matching-pin answer the real store would give is stubbed here so
        // the verify below proves the arm ROUTES through it.
        coEvery { preferencesManager.clearRefinementPinIfNaming(BuiltInBackendIds.WHISPER) } returns true
        every { backendManager.hasActiveBackend() } returns false
        delegateSetActiveBackendToRealBackend()

        val result = runTextRequest(createMockContext(), this)

        assertTrue("the heal must run to its no-sibling end, got: ${result.exceptionOrNull()}",
            result.exceptionOrNull() is TranscriptionException.CorruptModelFiles)
        assertFalse("the corrupt model dir must be deleted", dir.exists())
        coVerify(exactly = 1) {
            preferencesManager.clearSherpaModelPath(BuiltInBackendIds.WHISPER)
        }
        coVerify(exactly = 1) { preferencesManager.clearRefinementPinIfNaming(BuiltInBackendIds.WHISPER) }
    }

    @Test
    fun `cohere no-sibling heal resets a refinement pin naming the entry`() = runTest {
        val context = createMockContext()
        val entry = BundledCatalog.byId(BuiltInBackendIds.COHERE_TRANSCRIBE)!!
        val variant = entry.variants.first()
        val corruptDir = File(context.filesDir, "${entry.storageDir}/${variant.dirName}")
            .apply { mkdirs() }
        tempDirs.add(corruptDir.parentFile!!)
        File(corruptDir, variant.files.first().name).writeBytes("corrupt bytes".toByteArray())

        every { preferencesManager.transcriptionBackend } returns
            flowOf(BuiltInBackendIds.COHERE_TRANSCRIBE)
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE) } returns
            flowOf(corruptDir.absolutePath)
        every { preferencesManager.modelPath } returns
            flowOf(File(corruptDir, variant.files.first().name).absolutePath)
        every { preferencesManager.refinementModelBackendId } returns
            flowOf(BuiltInBackendIds.COHERE_TRANSCRIBE)
        // TASK-1329: same as the sherpa arm's stub; see there.
        coEvery { preferencesManager.clearRefinementPinIfNaming(BuiltInBackendIds.COHERE_TRANSCRIBE) } returns true
        every { backendManager.hasActiveBackend() } returns false
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } returns
            Result.failure(TranscriptionException.CorruptModelFiles("corrupt bundle (test)"))

        val result = runTextRequest(context, this)

        assertTrue("the heal must run to its no-sibling end, got: ${result.exceptionOrNull()}",
            result.exceptionOrNull() is TranscriptionException.CorruptModelFiles)
        assertFalse("the corrupt variant dir must be deleted", corruptDir.exists())
        coVerify(exactly = 1) {
            preferencesManager.clearSherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE)
        }
        coVerify(exactly = 1) { preferencesManager.clearRefinementPinIfNaming(BuiltInBackendIds.COHERE_TRANSCRIBE) }
    }

    @Test
    fun `a refinement pin naming another entry survives the heal untouched`() = runTest {
        val dir = createCorruptTurboDir()
        every { preferencesManager.transcriptionBackend } returns flowOf(BuiltInBackendIds.WHISPER)
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.WHISPER) } returns flowOf(dir.absolutePath)
        every { preferencesManager.threadCount } returns flowOf(4)
        every { preferencesManager.keepAliveTimeout } returns flowOf(5)
        // The pin names Parakeet, not the healed entry: the scrub must not
        // touch it (the guard keys on the healed entry id alone). The
        // scrub member answers false to the healed id and no pin write may
        // happen anywhere in the request.
        every { preferencesManager.refinementModelBackendId } returns flowOf(BuiltInBackendIds.PARAKEET)
        coEvery { preferencesManager.clearRefinementPinIfNaming(BuiltInBackendIds.WHISPER) } returns false
        every { backendManager.hasActiveBackend() } returns false
        delegateSetActiveBackendToRealBackend()

        val result = runTextRequest(createMockContext(), this)

        assertTrue("the heal must run to its no-sibling end, got: ${result.exceptionOrNull()}",
            result.exceptionOrNull() is TranscriptionException.CorruptModelFiles)
        assertFalse("the corrupt model dir must be deleted", dir.exists())
        coVerify(exactly = 1) { preferencesManager.clearRefinementPinIfNaming(BuiltInBackendIds.WHISPER) }
        coVerify(exactly = 0) { preferencesManager.saveRefinementModelBackendId(any()) }
    }
}
