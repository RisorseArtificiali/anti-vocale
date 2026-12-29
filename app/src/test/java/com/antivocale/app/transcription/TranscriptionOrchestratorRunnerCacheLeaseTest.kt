package com.antivocale.app.transcription

import android.content.Context
import com.antivocale.app.audio.AudioPreprocessor
import com.antivocale.app.manager.LlmManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * TASK-1363: the request scope that brackets the runner chunks owns the
 * compile cache's lifetime. [TranscriptionOrchestrator.processPipelinedAudio]
 * arms OmniRunnerExecutor's request lease through
 * LlmTranscriptionBackend.openRunnerRequestCache and closes it in a
 * finally, so EVERY arm of the request (success, failure, cancellation,
 * timeout) removes the cache; the lease never survives the request
 * (processRequest's runMutex serializes requests, so a queued second
 * request can never hold a closing lease).
 *
 * The executor-level pins live in OmniRunnerExecutorTest; these four pin
 * the BRACKET, one test per arm: a real LlmTranscriptionBackend on the
 * OMNI_RUNNER lane over the base's mocked LlmManager, whose
 * beginRunnerRequestCache returns a recording lease the assertions count
 * closes on.
 */
class TranscriptionOrchestratorRunnerCacheLeaseTest : TranscriptionOrchestratorTestBase() {

    @get:Rule val temporaryFolder = TemporaryFolder()

    private lateinit var llmBackend: LlmTranscriptionBackend
    private val closeCount = AtomicInteger()

    private companion object {
        /** A model path whose parent dir matches no litertlm catalog variant, so the pin gate stays ungated. */
        private const val BUNDLE_PATH = "/models/cohere-test-lane/bundle.litertlm"
    }

    override fun baseSetUp() {
        super.baseSetUp()
        llmBackend = LlmTranscriptionBackend(llmManager)
        val recordingLease = mockk<OmniRunnerExecutor.RunnerRequestCache> {
            every { close() } answers { closeCount.incrementAndGet() }
        }
        every { backendManager.hasActiveBackend() } returns true
        every { backendManager.getActiveBackend() } returns llmBackend
        // The runner-lane getters read the loaded backend's state.
        every { llmManager.getCurrentBackend() } returns LlmManager.Backend.OMNI_RUNNER
        every { llmManager.getModelPath() } returns BUNDLE_PATH
        every { llmManager.isReady() } returns true
        every { llmManager.isAudioSupported() } returns true
        every { llmManager.beginRunnerRequestCache() } returns recordingLease
        coEvery { llmManager.initialize(any(), any()) } returns Result.success(Unit)

        every { preferencesManager.transcriptionBackend } returns flowOf(LlmTranscriptionBackend.BACKEND_ID)
        // The saved-path identity must agree with the lane's model path, or
        // variantChanged forces a reload through backendManager.setActiveBackend,
        // whose relaxed mock cannot fabricate Result<Unit> (the Object-to-Unit CCE).
        every { preferencesManager.modelPath } returns flowOf(BUNDLE_PATH)
        every { preferencesManager.transcriptionLanguage } returns flowOf("auto")
        every { preferencesManager.vadEnabled } returns flowOf(false)
        every { preferencesManager.threadCount } returns flowOf(4)
        every { preferencesManager.defaultPrompt } returns flowOf("")
        every { preferencesManager.keepAliveTimeout } returns flowOf(5)
        every { preferencesManager.sherpaModelPath(LlmTranscriptionBackend.BACKEND_ID) } returns flowOf("/models/cohere-test-lane")
        every { preferencesManager.inferenceProvider } returns flowOf("auto")
        every { preferencesManager.progressiveTranscription } returns flowOf(false)
        coEvery { transcriptionCalibrator.getEstimate(any(), any()) } returns null
        stubPipelineStream(chunkCount = 1)
    }

    /** The exec lane needs the captured app context: initialize the real backend once per test. */
    private suspend fun initializeBackend() {
        val context = createMockContext()
        assertTrue(llmBackend.initialize(context, BackendConfig.LiteRTConfig(modelPath = BUNDLE_PATH)).isSuccess)
    }

    private suspend fun CoroutineScope.runAudioRequest(): Result<String> {
        val audioFile = File(temporaryFolder.root, "audio.wav")
        audioFile.writeBytes(byteArrayOf(1, 2, 3, 4))
        return orchestrator.processRequest(
            taskId = "runner-cache-lease",
            requestType = "audio",
            filePath = audioFile.absolutePath,
            overrides = RequestOverrides(source = null, sourcePackage = null),
            queuePosition = 1, queueTotal = 1,
            context = createMockContext(), cacheDir = temporaryFolder.root,
            listener = listener, coroutineScope = this
        )
    }

    // ---- AC#2, arm 1: success ----

    @Test
    fun `the success arm opens the lease once and closes it`() = runTest {
        initializeBackend()
        coEvery { llmManager.transcribeViaRunner(any(), any(), any()) } returns Result.success("trascrizione")

        val result = runAudioRequest()

        assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
        verify(exactly = 1) { llmManager.beginRunnerRequestCache() }
        assertEquals("the lease closed exactly once at the request's end", 1, closeCount.get())
    }

    // ---- AC#2, arm 2: failure ----

    @Test
    fun `the failure arm closes the lease`() = runTest {
        initializeBackend()
        coEvery { llmManager.transcribeViaRunner(any(), any(), any()) } returns
            Result.failure(IllegalStateException("omni_runner exited with code 1"))

        val result = runAudioRequest()

        assertTrue("expected the failed request: ${result.getOrNull()}", result.isFailure)
        verify(exactly = 1) { llmManager.beginRunnerRequestCache() }
        assertEquals("the lease closed on the failure arm too", 1, closeCount.get())
    }

    // ---- AC#2, arm 3: cancellation ----

    @Test
    fun `the cancellation arm closes the lease`() = runTest {
        initializeBackend()
        val decodeStarted = CompletableDeferred<Unit>()
        coEvery { llmManager.transcribeViaRunner(any(), any(), any()) } coAnswers {
            decodeStarted.complete(Unit)
            awaitCancellation()
        }

        val job = launch { runAudioRequest() }
        decodeStarted.await()
        job.cancelAndJoin()

        assertEquals("the lease closed while the cancelled request unwound", 1, closeCount.get())
    }

    // ---- AC#2, arm 4: timeout ----

    @Test
    fun `the timeout arm closes the lease`() = runTest {
        initializeBackend()
        // The executor's watchdog deadline arm, message-shaped: the chunk
        // fails with the timeout diagnostics and the request ends.
        coEvery { llmManager.transcribeViaRunner(any(), any(), any()) } returns
            Result.failure(IllegalStateException(
                "omni_runner did not finish in 600s (audio 600000ms); process destroyed"))

        val result = runAudioRequest()

        // The chunk's timeout cause is what the executor's watchdog arm
        // produces (pinned message-side in OmniRunnerExecutorTest); at the
        // request level the pipeline wraps it, so the pin here is only that
        // the fed timeout cause still ends the request with the lease closed.
        assertTrue("expected the timeout arm's failure: ${result.getOrNull()}", result.isFailure)
        verify(exactly = 1) { llmManager.beginRunnerRequestCache() }
        assertEquals("the lease closed on the timeout arm", 1, closeCount.get())
    }
}
