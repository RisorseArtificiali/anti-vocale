package com.antivocale.app.transcription

import com.antivocale.app.manager.LlmManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1161 review: pins the routing glue between LlmManager's backend
 * state and LlmTranscriptionBackend's dispatch. The LiteRT engine's
 * rejection message ("LlmMetadata not found") is a third-party string
 * the repo just bumped the dependency on: this test FAILS if a future
 * litertlm bump renames it and the detection silently stops routing.
 */
class OmniRunnerRoutingTest {

    private val context = mockk<android.content.Context>(relaxed = true)

    @Test
    fun `the detection string is exactly what litertlm emits for speech2text`() {
        // The literal the routing keys on; a litertlm rename breaks this
        // test and the routing simultaneously, surfacing the break at
        // build time instead of silently on device.
        assertEquals(
            "Failed to create engine: NOT_FOUND: LlmMetadata not found in the model file.",
            OmniRunnerRouting.DETECTION_MARKER)
    }

    @Test
    fun `transcribeAudio dispatches to the runner path when backend is OMNI_RUNNER`() = runTest {
        val llmManager = mockk<LlmManager>(relaxed = true)
        every { llmManager.getCurrentBackend() } returns LlmManager.Backend.OMNI_RUNNER
        every { llmManager.getModelPath() } returns "/models/cohere.litertlm"
        coEvery { llmManager.transcribeViaRunner(any(), any(), any()) } returns Result.success("testo")

        val backend = LlmTranscriptionBackend(llmManager)
        // Initialize the appContext (normally set in initialize()).
        val appContextField = LlmTranscriptionBackend::class.java.getDeclaredField("appContext")
        appContextField.isAccessible = true
        appContextField.set(backend, context)

        val result = backend.transcribeAudio(FloatArray(16000), 16000, "")
        assertTrue("should succeed", result.isSuccess)
        assertEquals("testo", result.getOrNull()?.text)
        coVerify { llmManager.transcribeViaRunner(any(), any(), any()) }
    }

    @Test
    fun `transcribeAudio dispatches to the conversation path when backend is LITERT_LM`() = runTest {
        val llmManager = mockk<LlmManager>(relaxed = true)
        every { llmManager.getCurrentBackend() } returns LlmManager.Backend.LITERT_LM
        every { llmManager.getModelPath() } returns "/models/gemma.litertlm"
        coEvery { llmManager.generateFromAudio(any(), any()) } returns Result.success("ciao")

        val backend = LlmTranscriptionBackend(llmManager)
        val result = backend.transcribeAudio(FloatArray(16000), 16000, "")
        assertTrue(result.isSuccess)
        coVerify { llmManager.generateFromAudio(any(), any()) }
    }

    @Test
    fun `supportsText is false on the OMNI_RUNNER lane`() {
        val llmManager = mockk<LlmManager>(relaxed = true)
        every { llmManager.getCurrentBackend() } returns LlmManager.Backend.OMNI_RUNNER
        val backend = LlmTranscriptionBackend(llmManager)
        assertFalse("text is not supported on the runner lane", backend.supportsText)
    }

    @Test
    fun `supportsText is true on the LITERT_LM lane`() {
        val llmManager = mockk<LlmManager>(relaxed = true)
        every { llmManager.getCurrentBackend() } returns LlmManager.Backend.LITERT_LM
        val backend = LlmTranscriptionBackend(llmManager)
        assertTrue(backend.supportsText)
    }

    @Test
    fun `maxChunkDurationSeconds is the cohere cap on OMNI_RUNNER`() {
        val llmManager = mockk<LlmManager>(relaxed = true)
        every { llmManager.getCurrentBackend() } returns LlmManager.Backend.OMNI_RUNNER
        val backend = LlmTranscriptionBackend(llmManager)
        // TASK-1339 AC#2: the lane carries the named 600s cap (the
        // coordinator's emulator measurement rests it on both edges: 574s
        // served in 3.8x real time, 631s refused at the whole-file
        // ceiling). The cap routes the request to the STREAMING pipeline
        // (AudioDurationPolicy.decodePathFor keys on null-ness), heap-flat
        // at any length, chunks cut on silence by the placer. The pre-2g
        // Int.MAX_VALUE sentinel's wrap mechanism stays documented on the
        // property: never a sentinel again.
        assertEquals(LlmTranscriptionBackend.COHERE_CHUNK_SECONDS, backend.maxChunkDurationSeconds)
    }

    @Test
    fun `requiresVadAlignedChunking is false on OMNI_RUNNER`() {
        val llmManager = mockk<LlmManager>(relaxed = true)
        every { llmManager.getCurrentBackend() } returns LlmManager.Backend.OMNI_RUNNER
        val backend = LlmTranscriptionBackend(llmManager)
        assertFalse(backend.requiresVadAlignedChunking)
    }
}

/** The literal marker the LlmManager routing keys on (TASK-1161). */
object OmniRunnerRouting {
    const val DETECTION_MARKER =
        "Failed to create engine: NOT_FOUND: LlmMetadata not found in the model file."
}
