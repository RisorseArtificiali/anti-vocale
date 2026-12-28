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
 * built-in pin on this path). All three arms here (the sherpa catalog lane
 * through healModelDir, the Cohere keyed lane through loadCohereBackend and
 * TASK-1323's llm catalog lane through loadLlmBackend) must reset the pin
 * when, and only when, it names the healed entry.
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

    /**
     * TASK-1323: the gemma no-sibling fixture, mirroring
     * TranscriptionOrchestratorCorruptModelTest's corrupt catalog bundle
     * (the entry's only variant dir under files/models/; the heal deletes it
     * and the sibling resolution finds nothing).
     */
    private fun createCorruptGemmaBundle(context: Context): File {
        val entry = BundledCatalog.byId(LlmTranscriptionBackend.BACKEND_ID)!!
        val variant = entry.variants.first()
        val variantDir = File(context.filesDir, "models/${variant.dirName}").apply { mkdirs() }
        tempDirs.add(variantDir.parentFile!!)
        return File(variantDir, variant.files.first().name).apply { writeBytes("corrupt".toByteArray()) }
    }

    @Test
    fun `llm no-sibling heal resets a refinement pin naming the entry`() = runTest {
        val context = createMockContext()
        val bundle = createCorruptGemmaBundle(context)

        every { preferencesManager.transcriptionBackend } returns
            flowOf(LlmTranscriptionBackend.BACKEND_ID)
        every { preferencesManager.modelPath } returns flowOf(bundle.absolutePath)
        every { preferencesManager.refinementModelBackendId } returns
            flowOf(LlmTranscriptionBackend.BACKEND_ID)
        // TASK-1329: same as the sherpa arm's stub; see there.
        coEvery { preferencesManager.clearRefinementPinIfNaming(LlmTranscriptionBackend.BACKEND_ID) } returns true
        every { backendManager.hasActiveBackend() } returns false
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } returns
            Result.failure(TranscriptionException.CorruptModelFiles("corrupt bundle (test)"))

        val result = runTextRequest(context, this)

        assertTrue("the heal must run to its no-sibling end, got: ${result.exceptionOrNull()}",
            result.exceptionOrNull() is TranscriptionException.CorruptModelFiles)
        assertFalse("the corrupt variant dir must be deleted", bundle.parentFile!!.exists())
        coVerify(exactly = 1) { preferencesManager.clearModelPath() }
        coVerify(exactly = 1) { preferencesManager.clearRefinementPinIfNaming(LlmTranscriptionBackend.BACKEND_ID) }
    }

    @Test
    fun `a refinement pin naming another entry survives the llm heal untouched`() = runTest {
        val context = createMockContext()
        val bundle = createCorruptGemmaBundle(context)

        every { preferencesManager.transcriptionBackend } returns
            flowOf(LlmTranscriptionBackend.BACKEND_ID)
        every { preferencesManager.modelPath } returns flowOf(bundle.absolutePath)
        // The pin names Parakeet, not the healed llm entry: the scrub member
        // answers false to the healed id and no pin write may happen
        // anywhere in the request.
        every { preferencesManager.refinementModelBackendId } returns flowOf(BuiltInBackendIds.PARAKEET)
        coEvery { preferencesManager.clearRefinementPinIfNaming(LlmTranscriptionBackend.BACKEND_ID) } returns false
        every { backendManager.hasActiveBackend() } returns false
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } returns
            Result.failure(TranscriptionException.CorruptModelFiles("corrupt bundle (test)"))

        val result = runTextRequest(context, this)

        assertTrue("the heal must run to its no-sibling end, got: ${result.exceptionOrNull()}",
            result.exceptionOrNull() is TranscriptionException.CorruptModelFiles)
        assertFalse("the corrupt variant dir must be deleted", bundle.parentFile!!.exists())
        coVerify(exactly = 1) { preferencesManager.clearRefinementPinIfNaming(LlmTranscriptionBackend.BACKEND_ID) }
        coVerify(exactly = 0) { preferencesManager.saveRefinementModelBackendId(any()) }
    }

    /**
     * TASK-1323 review: the KDoc's "only when" half, sibling arm. A
     * validating sibling keeps the entry INSTALLED, so a pin naming the
     * healed entry must survive the heal: the scrub belongs to the
     * no-sibling branch alone, and hoisting it above the branch (a
     * plausible cleanup once three arms carry it) would wipe a live pin
     * with every existing test green.
     */
    @Test
    fun `a pin naming the entry survives the llm heal when a sibling takes over`() = runTest {
        val context = createMockContext()
        val entry = BundledCatalog.byId(LlmTranscriptionBackend.BACKEND_ID)!!
        val corruptVariant = entry.variants[0]
        val siblingVariant = entry.variants[1]
        val storageRoot = File(context.filesDir, "models").apply { mkdirs() }
        tempDirs.add(storageRoot)
        val corruptDir = File(storageRoot, corruptVariant.dirName).apply { mkdirs() }
        val corruptBundle = File(corruptDir, corruptVariant.files.first().name)
            .apply { writeBytes("corrupt".toByteArray()) }
        val siblingDir = File(storageRoot, siblingVariant.dirName).apply { mkdirs() }
        val siblingBundle = File(siblingDir, siblingVariant.files.first().name)
            .apply { writeBytes("sibling".toByteArray()) }

        every { preferencesManager.transcriptionBackend } returns
            flowOf(LlmTranscriptionBackend.BACKEND_ID)
        every { preferencesManager.modelPath } returns flowOf(corruptBundle.absolutePath)
        every { preferencesManager.refinementModelBackendId } returns
            flowOf(LlmTranscriptionBackend.BACKEND_ID)
        every { preferencesManager.threadCount } returns flowOf(4)
        every { preferencesManager.keepAliveTimeout } returns flowOf(5)
        every { backendManager.hasActiveBackend() } returns false
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } answers {
            if (calls.getAndIncrement() == 0) {
                Result.failure(TranscriptionException.CorruptModelFiles("corrupt bundle (test)"))
            } else {
                Result.success(Unit)
            }
        }

        val result = runTextRequest(context, this)

        assertTrue(result.isFailure) // downstream mock text-capability failure, out of scope
        assertEquals("exactly the corrupt attempt plus one sibling retry", 2, calls.get())
        assertFalse("the corrupt variant dir must be deleted", corruptDir.exists())
        assertTrue("the sibling dir survives", siblingDir.exists())
        coVerify(exactly = 1) { preferencesManager.saveModelPath(siblingBundle.absolutePath) }
        coVerify(exactly = 0) { preferencesManager.clearRefinementPinIfNaming(LlmTranscriptionBackend.BACKEND_ID) }
    }
}
