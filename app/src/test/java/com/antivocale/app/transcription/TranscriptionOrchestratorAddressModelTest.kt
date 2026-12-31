package com.antivocale.app.transcription

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1125 slice 5: the address pass's model adapter on the orchestrator.
 * The pins that matter for a later wiring: the no-Gemma gate fires before
 * any backend read (the ask_probe wording family), a warm LLM backend is
 * handed out WITHOUT a reload (the seam is a method reference over the
 * ACTIVE backend, no second owner), a resident non-LLM backend is swapped
 * through the ONE load door with the LiteRT config the llm lane saves (the
 * same bracket the punctuation and summary passes ride), a load failure
 * propagates as the Result's failure, and the caller's own cancellation
 * rethrows instead of degrading to a failed Result (the house chain).
 */
@kotlin.OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class TranscriptionOrchestratorAddressModelTest : TranscriptionOrchestratorTestBase() {

    private val context = createMockContext()

    @Test
    fun `the no-Gemma gate fails before any backend read`() = runTest {
        every { preferencesManager.modelPath } returns flowOf(null)

        val result = orchestrator.activeAddressModel(context)

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("no Gemma model configured") == true)
        // The gate fires BEFORE the residency evaluation: a refused probe
        // never touches the backend manager.
        verify(exactly = 0) { backendManager.hasActiveBackend() }
    }

    @Test
    fun `a warm llm backend is handed out without a reload and delegates generation`() = runTest {
        val llm = stubStreamingBackend(LlmTranscriptionBackend.BACKEND_ID, "Gemma")
        coEvery { llm.generateText(any()) } returns Result.success("via Roma 1")

        val model = orchestrator.activeAddressModel(context).getOrThrow()

        // The seam is a method reference over the ACTIVE backend: no load,
        // no unload, the generation call is the backend's own.
        verify(exactly = 0) { backendManager.unloadActiveBackend() }
        coVerify(exactly = 0) { backendManager.setActiveBackend(any(), any(), any()) }
        assertEquals(Result.success("via Roma 1"), model.generateText("the prompt"))
    }

    @Test
    fun `a resident non-llm backend is swapped through the one load door`() = runTest {
        stubStreamingBackend("whisper", "Whisper")
        every { preferencesManager.modelPath } returns flowOf("/m/gemma.tasklm")
        every { preferencesManager.keepAliveTimeout } returns flowOf(5)
        val llm = mockk<TranscriptionBackend>(relaxed = true) {
                // TASK-1409 A2: a relaxed mockk fabricates a child mock for the nullable
                // gate; the interface default (no per-file gate) must hold.
                every { fileLanguageGate } returns null

            every { id } returns LlmTranscriptionBackend.BACKEND_ID
            every { isReady() } returns true
        }
        val configSlot = slot<BackendConfig.LiteRTConfig>()
        coEvery {
            backendManager.setActiveBackend(any(), any(), capture(configSlot))
        } answers {
            // The real manager's contract: the loaded backend answers
            // getActiveBackend after a successful setActiveBackend.
            every { backendManager.getActiveBackend() } returns llm
            Result.success(Unit)
        }

        val model = orchestrator.activeAddressModel(context).getOrThrow()

        // The resident ASR engine unloads FIRST (never two engines
        // resident) and the load rides setActiveBackend with the llm
        // lane's saved path, exactly the punctuation pass's bracket.
        verify(exactly = 1) { backendManager.unloadActiveBackend() }
        coVerify(exactly = 1) {
            backendManager.setActiveBackend(
                backendId = LlmTranscriptionBackend.BACKEND_ID, context = any(), config = any())
        }
        assertEquals("/m/gemma.tasklm", configSlot.captured.modelPath)
        assertTrue(model.generateText("p").isSuccess)
    }

    @Test
    fun `a failed load propagates as the Result's failure`() = runTest {
        stubStreamingBackend("whisper", "Whisper")
        every { preferencesManager.modelPath } returns flowOf("/m/gemma.tasklm")
        every { preferencesManager.keepAliveTimeout } returns flowOf(5)
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } returns
            Result.failure(TranscriptionException.ModelLoadError("bad bundle"))

        val result = orchestrator.activeAddressModel(context)

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("bad bundle") == true)
    }

    @Test
    fun `caller cancellation propagates instead of answering a failure`() = runTest {
        every { preferencesManager.modelPath } returns flow { awaitCancellation() }
        var rethrown: Throwable? = null

        val job = launch {
            try {
                orchestrator.activeAddressModel(context)
            } catch (e: CancellationException) {
                rethrown = e
            }
        }
        // Run the coroutine INTO the suspended preference read before
        // cancelling (a TestDispatcher launch is queued, not started).
        advanceUntilIdle()
        job.cancelAndJoin()

        // A swallowed cancellation would answer Result.failure and leave
        // this null; the house chain rethrows the caller's own cancel.
        assertNotNull(rethrown)
    }
}
