package com.antivocale.app.transcription

import android.content.Context
import com.antivocale.app.data.TranscriptionCalibrator
import com.antivocale.app.data.local.LogEntity
import io.mockk.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TranscriptionOrchestratorTest : TranscriptionOrchestratorTestBase() {

    // --- Pure Utility Tests ---

    @Test
    fun `ceilDiv computes ceiling division correctly`() {
        assertEquals(1, orchestrator.ceilDiv(1, 2))
        assertEquals(2, orchestrator.ceilDiv(3, 2))
        assertEquals(3, orchestrator.ceilDiv(5, 2))
        assertEquals(1, orchestrator.ceilDiv(2, 2))
    }

    @Test
    fun `isNoModelConfiguredError detects model config errors`() {
        val error = TranscriptionException.NotInitialized()
        assertTrue(TranscriptionOrchestrator.isNoModelConfiguredError(error))
    }

    @Test
    fun `isNoModelConfiguredError rejects non-config errors`() {
        val error = IllegalStateException("Audio preprocessing failed")
        assertFalse(TranscriptionOrchestrator.isNoModelConfiguredError(error))
    }

    @Test
    fun `isNoModelConfiguredError handles null message`() {
        val error = RuntimeException(null as String?)
        assertFalse(TranscriptionOrchestrator.isNoModelConfiguredError(error))
    }

    @Test
    fun `formatEta shows seconds for short durations with HIGH confidence`() {
        val profile = TranscriptionCalibrator.CalibrationProfile.Confidence.HIGH
        assertEquals("30s remaining", orchestrator.formatEta(30, profile))
    }

    @Test
    fun `formatEta shows minutes and seconds for medium durations`() {
        val profile = TranscriptionCalibrator.CalibrationProfile.Confidence.HIGH
        val result = orchestrator.formatEta(125, profile)
        assertEquals("~2m 5s remaining", result)
    }

    @Test
    fun `formatEta shows hours for long durations`() {
        val profile = TranscriptionCalibrator.CalibrationProfile.Confidence.HIGH
        val result = orchestrator.formatEta(3725, profile)
        assertEquals("~1h 2m remaining", result)
    }

    @Test
    fun `formatEta returns empty for NONE confidence`() {
        val profile = TranscriptionCalibrator.CalibrationProfile.Confidence.NONE
        assertEquals("", orchestrator.formatEta(60, profile))
    }

    @Test
    fun `formatEta returns empty for zero remaining`() {
        val profile = TranscriptionCalibrator.CalibrationProfile.Confidence.HIGH
        assertEquals("", orchestrator.formatEta(0, profile))
    }

    @Test
    fun `queueAwareAudioLabel shows position when multiple items`() {
        assertEquals("Processing audio (2 of 5)…", orchestrator.queueAwareAudioLabel(2, 5))
    }

    @Test
    fun `queueAwareAudioLabel omits position when single item`() {
        assertEquals("Processing audio…", orchestrator.queueAwareAudioLabel(1, 1))
    }

    @Test
    fun `queueAwareChunkLabel shows chunk and queue position`() {
        val result = orchestrator.queueAwareChunkLabel(3, 5, 2, 4)
        assertEquals("Processing chunk 3/5 (2 of 4)…", result)
    }

    @Test
    fun `queueAwareChunkLabel omits queue position when single item`() {
        val result = orchestrator.queueAwareChunkLabel(2, 3, 1, 1)
        assertEquals("Processing chunk 2/3…", result)
    }

    // --- processRequest Tests ---

    @Test
    fun `processRequest returns error when no backend configured`() = runTest {
        every { preferencesManager.modelPath } returns flowOf(null)
        every { preferencesManager.transcriptionBackend } returns flowOf("llm")
        every { backendManager.hasActiveBackend() } returns false

        val context = mockk<Context>(relaxed = true)
        val result = orchestrator.processRequest(
            taskId = "test-1",
            requestType = "audio",
            filePath = "/path/to/audio.wav",
            overrides = RequestOverrides(source = null, sourcePackage = null),
            queuePosition = 1,
            queueTotal = 1,
            context = context,
            cacheDir = java.io.File("/cache"),
            listener = listener,
            coroutineScope = this
        )

        assertTrue(result.isFailure)
        verify { listener.onError(eq("test-1"), eq("BACKEND_LOAD_FAILED"), any(), eq(false), eq(true), any()) }
    }

    @Test
    fun `processRequest returns error for empty text prompt`() = runTest {
        val backend = mockk<TranscriptionBackend>(relaxed = true) {
            every { id } returns "llm"
            every { isReady() } returns true
        }
        every { backendManager.hasActiveBackend() } returns true
        every { backendManager.getActiveBackend() } returns backend
        every { preferencesManager.transcriptionBackend } returns flowOf("llm")

        val context = mockk<Context>(relaxed = true)
        val result = orchestrator.processRequest(
            taskId = "test-2",
            requestType = "text",
            filePath = null,
            overrides = RequestOverrides(source = null, sourcePackage = null),
            queuePosition = 1,
            queueTotal = 1,
            context = context,
            cacheDir = java.io.File("/cache"),
            listener = listener,
            coroutineScope = this
        )

        assertTrue(result.isFailure)
        verify { listener.onError(eq("test-2"), eq("INFERENCE_ERROR"), any(), eq(false), eq(false), any()) }
    }

    @Test
    fun `processRequest returns error for null file path on audio request`() = runTest {
        val backend = mockk<TranscriptionBackend>(relaxed = true) {
            every { id } returns "whisper"
            every { isReady() } returns true
        }
        every { backendManager.hasActiveBackend() } returns true
        every { backendManager.getActiveBackend() } returns backend
        every { preferencesManager.transcriptionBackend } returns flowOf("whisper")

        val context = mockk<Context>(relaxed = true)
        val result = orchestrator.processRequest(
            taskId = "test-3",
            requestType = "audio",
            filePath = null,
            overrides = RequestOverrides(source = null, sourcePackage = null),
            queuePosition = 1,
            queueTotal = 1,
            context = context,
            cacheDir = java.io.File("/cache"),
            listener = listener,
            coroutineScope = this
        )

        assertTrue(result.isFailure)
        verify { listener.onError(eq("test-3"), eq("INFERENCE_ERROR"), any(), eq(false), eq(false), any()) }
    }

    @Test
    fun `processRequest calls onSuccess on text generation success`() = runTest {
        val backend = mockk<TranscriptionBackend>(relaxed = true) {
            every { id } returns "llm"
            every { isReady() } returns true
            every { supportsText } returns true
        }
        coEvery { backend.generateText("Hello") } returns Result.success("World")

        every { backendManager.hasActiveBackend() } returns true
        every { backendManager.getActiveBackend() } returns backend
        every { preferencesManager.transcriptionBackend } returns flowOf("llm")

        val context = mockk<Context>(relaxed = true)
        val result = orchestrator.processRequest(
            taskId = "test-4",
            requestType = "text",
            filePath = null,
            overrides = RequestOverrides(
                prompt = "Hello",
                source = "share",
                sourcePackage = "com.whatsapp",
            ),
            queuePosition = 1,
            queueTotal = 1,
            context = context,
            cacheDir = java.io.File("/cache"),
            listener = listener,
            coroutineScope = this
        )

        assertTrue(result.isSuccess)
        assertEquals("World", result.getOrNull())
        verify { listener.onSuccess(eq("test-4"), eq("World"), eq(true), eq("com.whatsapp"), any()) }
    }

    @Test
    fun `processRequest returns error when backend does not support text`() = runTest {
        val backend = mockk<TranscriptionBackend>(relaxed = true) {
            every { id } returns "whisper"
            every { isReady() } returns true
            every { supportsText } returns false
            every { displayName } returns "Whisper"
        }
        every { backendManager.hasActiveBackend() } returns true
        every { backendManager.getActiveBackend() } returns backend
        every { preferencesManager.transcriptionBackend } returns flowOf("whisper")

        val context = mockk<Context>(relaxed = true)
        val result = orchestrator.processRequest(
            taskId = "test-5",
            requestType = "text",
            filePath = null,
            overrides = RequestOverrides(prompt = "Hello", source = null, sourcePackage = null),
            queuePosition = 1,
            queueTotal = 1,
            context = context,
            cacheDir = java.io.File("/cache"),
            listener = listener,
            coroutineScope = this
        )

        assertTrue(result.isFailure)
    }

    @Test
    fun `processRequest logs request to DB`() = runTest {
        val backend = mockk<TranscriptionBackend>(relaxed = true) {
            every { id } returns "llm"
            every { isReady() } returns true
            every { supportsText } returns true
        }
        coEvery { backend.generateText(any()) } returns Result.success("OK")

        every { backendManager.hasActiveBackend() } returns true
        every { backendManager.getActiveBackend() } returns backend
        every { preferencesManager.transcriptionBackend } returns flowOf("llm")

        val context = mockk<Context>(relaxed = true)
        orchestrator.processRequest(
            taskId = "test-log",
            requestType = "text",
            filePath = null,
            overrides = RequestOverrides(prompt = "test", source = null, sourcePackage = null),
            queuePosition = 1,
            queueTotal = 1,
            context = context,
            cacheDir = java.io.File("/cache"),
            listener = listener,
            coroutineScope = this
        )

        // GH #51: processRequest no longer inserts; it promotes the enqueue-time
        // QUEUED row (logQueued) to PROCESSING via the DAO transition.
        coVerify { logDao.promoteToProcessing("test-log") }
    }

    // --- Backend Loading Tests ---

    @Test
    fun `ensureBackendLoaded unloads mismatched backend`() = runTest {
        val oldBackend = mockk<TranscriptionBackend>(relaxed = true) {
            every { id } returns "whisper"
            every { isReady() } returns true
        }
        every { backendManager.hasActiveBackend() } returns true
        every { backendManager.getActiveBackend() } returns oldBackend
        every { preferencesManager.transcriptionBackend } returns flowOf(BuiltInBackendIds.PARAKEET)
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.PARAKEET) } returns flowOf("/models/parakeet")
        every { preferencesManager.threadCount } returns flowOf(4)

        coEvery { backendManager.setActiveBackend(any(), any(), any()) } returns Result.success(Unit)

        val context = mockk<Context>(relaxed = true)
        orchestrator.processRequest(
            taskId = "test-backend",
            requestType = "text",
            filePath = null,
            overrides = RequestOverrides(prompt = "hi", source = null, sourcePackage = null),
            queuePosition = 1,
            queueTotal = 1,
            context = context,
            cacheDir = java.io.File("/cache"),
            listener = listener,
            coroutineScope = this
        )

        verify { backendManager.unloadActiveBackend() }
    }

    // Lead review F1: the headless shortcut trampoline writes ONLY the keyed
    // sherpa path (the variant DIRECTORY); the load must resolve the litertlm
    // file from it, never serve the generic (Gemma) bundle as Cohere.
    @get:Rule
    val cohereTmp = org.junit.rules.TemporaryFolder()

    @Test
    fun `ensureBackendLoaded resolves the cohere bundle from the keyed dir a headless activation writes`() = runTest {
        val bundleDir = cohereTmp.newFolder("cohere-transcribe-nano-it")
        val bundle = java.io.File(bundleDir, "cohere-transcribe-2.0-nano_it_int8.litertlm").apply { writeText("x") }
        every { preferencesManager.transcriptionBackend } returns flowOf(BuiltInBackendIds.COHERE_TRANSCRIBE)
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE) } returns flowOf(bundleDir.absolutePath)
        // A DIFFERENT bundle sits on the generic preference: the headless
        // shape's regression is this file being served as Cohere.
        every { preferencesManager.modelPath } returns flowOf("/models/gemma.litertlm")
        val configSlot = slot<BackendConfig>()
        coEvery {
            backendManager.setActiveBackend(any(), any(), capture(configSlot))
        } returns Result.success(Unit)

        orchestrator.processRequest(
            taskId = "test-cohere-keyed",
            requestType = "text",
            filePath = null,
            overrides = RequestOverrides(prompt = "hi", source = null, sourcePackage = null),
            queuePosition = 1,
            queueTotal = 1,
            context = mockk(relaxed = true),
            cacheDir = java.io.File("/cache"),
            listener = listener,
            coroutineScope = this
        )

        coVerify {
            backendManager.setActiveBackend(
                LlmTranscriptionBackend.BACKEND_ID,
                any(),
                configSlot.captured)
        }
        assertEquals(bundle.absolutePath,
            (configSlot.captured as BackendConfig.LiteRTConfig).modelPath)
    }

    // Lead review F2: the churn regression. Two consecutive requests with
    // the cohere id preferred over a warm llm engine: no unload, no reload,
    // for either of them.
    @Test
    fun `ensureBackendLoaded serves two cohere-preferred requests from the warm llm engine without churn`() = runTest {
        val warmLlm = mockk<TranscriptionBackend>(relaxed = true) {
            every { id } returns LlmTranscriptionBackend.BACKEND_ID
            every { isReady() } returns true
            every { getModelPath() } returns "/models/cohere.litertlm"
        }
        every { backendManager.hasActiveBackend() } returns true
        every { backendManager.getActiveBackend() } returns warmLlm
        every { preferencesManager.transcriptionBackend } returns flowOf(BuiltInBackendIds.COHERE_TRANSCRIBE)
        every { preferencesManager.modelPath } returns flowOf("/models/cohere.litertlm")
        every { llmManager.getModelPath() } returns "/models/cohere.litertlm"

        repeat(2) { i ->
            orchestrator.processRequest(
                taskId = "test-cohere-churn-$i",
                requestType = "text",
                filePath = null,
                overrides = RequestOverrides(prompt = "hi", source = null, sourcePackage = null),
                queuePosition = 1,
                queueTotal = 1,
                context = mockk(relaxed = true),
                cacheDir = java.io.File("/cache"),
                listener = listener,
                coroutineScope = this
            )
        }

        coVerify(exactly = 0) { backendManager.unloadActiveBackend() }
        coVerify(exactly = 0) { backendManager.setActiveBackend(any(), any(), any()) }
    }

    // --- TASK-1164-interim (TASK-1176): the Cohere id rides the llm lane ---

    @Test
    fun `ensureBackendLoaded routes the cohere id to the llm backend with a LiteRTConfig`() = runTest {
        // The UI-activation shape: the generic preference names a real file
        // (loadCohereBackend disk-checks it; no keyed dir is written).
        val bundle = java.io.File(cohereTmp.root, "ui-activated.litertlm").apply { writeText("x") }
        every { preferencesManager.transcriptionBackend } returns flowOf(BuiltInBackendIds.COHERE_TRANSCRIBE)
        // Explicit null keyed path: the relaxed default's Flow answer is not
        // relied on for the load's preference reads.
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE) } returns flowOf(null)
        every { preferencesManager.modelPath } returns flowOf(bundle.absolutePath)
        val configSlot = slot<BackendConfig>()
        coEvery {
            backendManager.setActiveBackend(any(), any(), capture(configSlot))
        } returns Result.success(Unit)

        orchestrator.processRequest(
            taskId = "test-cohere-load",
            requestType = "text",
            filePath = null,
            overrides = RequestOverrides(prompt = "hi", source = null, sourcePackage = null),
            queuePosition = 1,
            queueTotal = 1,
            context = mockk(relaxed = true),
            cacheDir = java.io.File("/cache"),
            listener = listener,
            coroutineScope = this
        )

        coVerify {
            backendManager.setActiveBackend(
                LlmTranscriptionBackend.BACKEND_ID,
                any(),
                configSlot.captured)
        }
        assertEquals(bundle.absolutePath,
            (configSlot.captured as BackendConfig.LiteRTConfig).modelPath)
    }

    @Test
    fun `ensureBackendLoaded keeps a warm llm engine while the cohere id is preferred`() = runTest {
        val warmLlm = mockk<TranscriptionBackend>(relaxed = true) {
            every { id } returns LlmTranscriptionBackend.BACKEND_ID
            every { isReady() } returns true
            every { getModelPath() } returns "/models/cohere.litertlm"
        }
        every { backendManager.hasActiveBackend() } returns true
        every { backendManager.getActiveBackend() } returns warmLlm
        every { preferencesManager.transcriptionBackend } returns flowOf(BuiltInBackendIds.COHERE_TRANSCRIBE)
        every { preferencesManager.modelPath } returns flowOf("/models/cohere.litertlm")
        // Review F2: the seam vouches only when the warm engine HOLDS the
        // preferred bundle (llmManager.getModelPath mirrors the loaded path).
        every { llmManager.getModelPath() } returns "/models/cohere.litertlm"

        orchestrator.processRequest(
            taskId = "test-cohere-warm",
            requestType = "text",
            filePath = null,
            overrides = RequestOverrides(prompt = "hi", source = null, sourcePackage = null),
            queuePosition = 1,
            queueTotal = 1,
            context = mockk(relaxed = true),
            cacheDir = java.io.File("/cache"),
            listener = listener,
            coroutineScope = this
        )

        // The entry id and the instance id are ONE lane: no unload, no reload.
        coVerify(exactly = 0) { backendManager.unloadActiveBackend() }
        coVerify(exactly = 0) { backendManager.setActiveBackend(any(), any(), any()) }
    }

    // --- TASK-626: variant-switch residency ---

    @get:Rule
    val variantTmp = org.junit.rules.TemporaryFolder()

    /** A warm whisper engine resident at [path]; also wires the manager stubs. */
    private fun warmWhisperAt(path: String): TranscriptionBackend =
        mockk<TranscriptionBackend>(relaxed = true) {
            every { id } returns "whisper"
            every { isReady() } returns true
            every { getModelPath() } returns path
        }.also { backend ->
            every { backendManager.hasActiveBackend() } returns true
            every { backendManager.getActiveBackend() } returns backend
        }

    private suspend fun kotlinx.coroutines.test.TestScope.driveTextRequest(taskId: String) {
        orchestrator.processRequest(
            taskId = taskId,
            requestType = "text",
            filePath = null,
            overrides = RequestOverrides(prompt = "hi", source = null, sourcePackage = null),
            queuePosition = 1,
            queueTotal = 1,
            context = mockk<Context>(relaxed = true),
            cacheDir = java.io.File("/cache"),
            listener = listener,
            coroutineScope = this,
        )
    }

    // Same backend id, different saved variant path. The id-keyed check
    // passes, so only the path identity can force the reload; the re-load
    // must also configure the NEW variant, not re-assert the old one.
    @Test
    fun `ensureBackendLoaded reloads warm backend when the saved variant path changes within one entry`() = runTest {
        // Only the SAVED variant must exist on disk (loadCatalogBackend's
        // isDirectory check); the warm one is just an identity string.
        val variantA = "/models/whisper-a"
        val variantB = variantTmp.newFolder("whisper-b")
        warmWhisperAt(variantA)
        every { preferencesManager.transcriptionBackend } returns flowOf("whisper")
        every { preferencesManager.sherpaModelPath("whisper") } returns flowOf(variantB.absolutePath)
        every { preferencesManager.threadCount } returns flowOf(4)
        every { preferencesManager.inferenceProvider } returns flowOf("cpu")
        every { preferencesManager.keepAliveTimeout } returns flowOf(5)

        val configSlot = slot<BackendConfig>()
        coEvery { backendManager.setActiveBackend(any(), any(), capture(configSlot)) } returns Result.success(Unit)

        driveTextRequest("test-variant-switch")

        verify { backendManager.unloadActiveBackend() }
        val config = configSlot.captured as BackendConfig.SherpaOnnxConfig
        assertEquals(variantB.absolutePath, config.modelDir)
    }

    // Negative: same id and the path the backend was loaded with. Residency
    // holds, no unload, and the warm backend keeps serving.
    @Test
    fun `ensureBackendLoaded keeps warm backend when the saved variant path is unchanged`() = runTest {
        warmWhisperAt("/models/whisper-a")
        every { preferencesManager.transcriptionBackend } returns flowOf("whisper")
        every { preferencesManager.sherpaModelPath("whisper") } returns flowOf("/models/whisper-a")

        driveTextRequest("test-variant-hold")

        verify(exactly = 0) { backendManager.unloadActiveBackend() }
        coVerify(exactly = 0) { backendManager.setActiveBackend(any(), any(), any()) }
    }

    // A saved path whose directory is GONE still names a different variant:
    // the stale resident engine must not serve it. The reload itself then
    // fails on the mock context (no resolvable dir), which is fine: the
    // assertion is that the unload was forced, not that the request served.
    @Test
    fun `ensureBackendLoaded does not serve a warm variant when the saved path points to a deleted directory`() = runTest {
        warmWhisperAt("/models/whisper-gone-a")
        every { preferencesManager.transcriptionBackend } returns flowOf("whisper")
        every { preferencesManager.sherpaModelPath("whisper") } returns flowOf("/models/whisper-gone-b")

        driveTextRequest("test-variant-dangling")

        verify { backendManager.unloadActiveBackend() }
    }
}
