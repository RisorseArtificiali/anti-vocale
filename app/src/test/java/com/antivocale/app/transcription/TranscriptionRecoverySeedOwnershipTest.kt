package com.antivocale.app.transcription

import io.mockk.coVerify
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * TASK-1142: the recovery seed's ownership keying. The seed used to be
 * GLOBAL with a caller-policed [settleUserCancel] clearSeed boolean; the
 * arm now records the owning taskId and the clear clears only when the
 * settling taskId owns it, so a client-cancel settle of run B can no
 * longer wipe live run A's armed offer, and a second live arm cannot
 * silently overwrite the first owner's offer (the chosen behavior: the
 * arm is REFUSED with a log line, the first offer survives; a same-owner
 * re-arm, a run refreshing its own partial save, proceeds normally).
 */
class TranscriptionRecoverySeedOwnershipTest : TranscriptionOrchestratorTestBase() {

    @Test
    fun `a cancel of run B does not wipe run A's armed seed`() = runTest {
        orchestrator.armRecoverySeed("task-a", "run A's partial text")

        // The Open Transcribe-shaped settle: a taskId that never armed the
        // seed, cancelling while run A lives.
        orchestrator.settleUserCancel("task-b", errorMessage = "Cancelled by the client", durationMs = 0)

        coVerify(exactly = 0) { transcriptTextStore.clearSeed() }
        coVerify(exactly = 0) { preferencesManager.clearPartialTranscriptionState() }

        // The owner's own settle still clears, exactly once.
        orchestrator.settleUserCancel("task-a", errorMessage = "Transcription cancelled", durationMs = 0)
        coVerify(exactly = 1) { transcriptTextStore.clearSeed() }
        coVerify(exactly = 1) { preferencesManager.clearPartialTranscriptionState() }
    }

    @Test
    fun `a second live arm cannot silently overwrite the first owner's offer`() = runTest {
        orchestrator.armRecoverySeed("task-a", "run A's partial text")

        // Run B arming while A owns the seed is refused, not an overwrite.
        orchestrator.armRecoverySeed("task-b", "run B's partial text")

        coVerify(exactly = 1) { transcriptTextStore.saveSeed("run A's partial text") }
        coVerify(exactly = 0) { transcriptTextStore.saveSeed("run B's partial text") }
        coVerify(exactly = 1) { preferencesManager.refreshPartialTranscriptionTimestamp() }

        // The same owner re-arming (its own throttled partial save) proceeds.
        orchestrator.armRecoverySeed("task-a", "run A's fuller text")
        coVerify(exactly = 1) { transcriptTextStore.saveSeed("run A's fuller text") }

        // Only the owner clears; the refusing run's settle is a no-op.
        orchestrator.clearRecoverySeed("task-b")
        coVerify(exactly = 0) { transcriptTextStore.clearSeed() }
        orchestrator.clearRecoverySeed("task-a")
        coVerify(exactly = 1) { transcriptTextStore.clearSeed() }

        // After the owner's clear the seed is free again: a fresh arm wins.
        orchestrator.armRecoverySeed("task-c", "run C's partial text")
        coVerify(exactly = 1) { transcriptTextStore.saveSeed("run C's partial text") }
    }

    @Test
    fun `a settle with no live owner keeps the legacy unconditional clear`() = runTest {
        // TASK-1142 review fix: a NULL owner means no live run holds the
        // offer, so the settling taskId clears the store's seed rows (the
        // legacy semantics, what a fresh process's settle of a dead run's
        // armed seed needs); only a LIVE foreign owner is protected.
        orchestrator.settleUserCancel("task-a", errorMessage = "Transcription cancelled", durationMs = 0)
        coVerify(exactly = 1) { transcriptTextStore.clearSeed() }
        coVerify(exactly = 1) { preferencesManager.clearPartialTranscriptionState() }
    }
}
