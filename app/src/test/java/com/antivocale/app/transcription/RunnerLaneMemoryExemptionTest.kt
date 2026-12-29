package com.antivocale.app.transcription

import com.antivocale.app.manager.LlmManager
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1339 review round (coordinator PUNTO 2): the omni_runner lane is
 * EXEMPT from TranscriptionMemoryPolicy's RAM tightening (the policy prices
 * the in-process ONNX attention graph this lane never allocates; its decode
 * runs in the subprocess). Without the exemption the generic floor
 * min(30, cap) hands a CONSTRAINED device 30-second chunks, one subprocess
 * spawn and bundle load per piece. The predicate is the exemption's one
 * home; every other lane stays subject to the tightening.
 */
class RunnerLaneMemoryExemptionTest : TranscriptionOrchestratorTestBase() {

    @Test
    fun `the omni_runner lane is exempt from the tightening`() {
        // A REAL backend instance: the predicate dispatches on the type and
        // the lane getter, not on an id string (the review's one-copy rule).
        val llm = mockk<LlmTranscriptionBackend>()
        every { llm.runsDecodeInSubprocess } returns true

        assertTrue(orchestrator.runnerLaneExemptFromMemoryTightening(llm))
    }

    @Test
    fun `the llm lane off the runner stays subject to the tightening`() {
        val llm = mockk<LlmTranscriptionBackend>()
        every { llm.runsDecodeInSubprocess } returns false

        assertFalse(orchestrator.runnerLaneExemptFromMemoryTightening(llm))
    }

    @Test
    fun `a sherpa lane stays subject to the tightening`() {
        val backend = stubStreamingBackend("whisper", "Whisper")

        assertFalse(orchestrator.runnerLaneExemptFromMemoryTightening(backend))
    }
}
