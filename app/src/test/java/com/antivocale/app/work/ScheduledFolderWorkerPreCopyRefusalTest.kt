package com.antivocale.app.work

import com.antivocale.app.data.FileSnapshot
import com.antivocale.app.service.InferenceEnqueue
import com.antivocale.app.transcription.PreCopyGateResolution
import com.antivocale.app.util.SharedAudioHandler
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * TASK-1129 review F3: the per-file scan policy. A terminal policy pre-copy
 * refusal stamps the planner's never-again fact (a non-null enqueuedAt),
 * exactly like a successful enqueue; a memory-derived duration ceiling and
 * every other transient copy or enqueue failure keep the retry shape. What
 * is terminal vs retryable is
 * [SharedAudioHandler.CopyResult.isTerminalPolicyRefusal]'s call
 * (TASK-1130). Pure: the scan loop's decision is a function of the copy
 * and enqueue outcomes.
 */
class ScheduledFolderWorkerPreCopyRefusalTest {

    private val now = 1_700_000_000_000L
    private val started = InferenceEnqueue.Outcome.Started

    private fun outcome(
        copy: SharedAudioHandler.CopyResult,
        enqueue: InferenceEnqueue.Outcome? = started,
        refusedBy: String? = null,
        refusedByModel: String? = null,
    ) = scanFileOutcome(
        "rec.m4a", 1234L, now, copy, enqueue,
        // The scan's resolution shape: the stamp key mints from this.
        PreCopyGateResolution(gate = null, backendId = refusedBy, modelPath = refusedByModel))

    @Test
    fun `a stable duration refusal stamps the never-again fact`() {
        // Over even the heap-only (per-device constant) bound: no memory
        // recovery can admit the file, so the scan settles it. The old
        // value-equality rule never fired on a real device (it needed a
        // ~5.7GB heap), leaving every duration refusal retrying forever.
        assertEquals(
            ScanFileOutcome.Refused(FileSnapshot("rec.m4a", 1234L, now)),
            outcome(SharedAudioHandler.CopyResult.DurationTooLong(
                600L, exceedsStableCeiling = true)))
    }

    @Test
    fun `a volatile duration refusal demotes to retry`() {
        // Between the RAM-derived ceiling and the heap-only bound: the
        // refusal frees with memory pressure, so the entry keeps its
        // size baseline and the next scan retries it.
        assertEquals(
            ScanFileOutcome.Retry(FileSnapshot("rec.m4a", 1234L, null)),
            outcome(SharedAudioHandler.CopyResult.DurationTooLong(
                600L, exceedsStableCeiling = false)))
    }

    @Test
    fun `a byte-bound refusal stamps the never-again fact too`() {
        assertEquals(
            ScanFileOutcome.Refused(FileSnapshot("rec.m4a", 1234L, now)),
            outcome(SharedAudioHandler.CopyResult.FileTooLarge))
    }

    @Test
    fun `a refusal stamps the refusing backend beside the never-again fact`() {
        // The stamp is backend-scoped: the planner re-arms the entry only
        // under a DIFFERENT selected backend, so the id the gate resolved
        // for must ride the snapshot (every refusal class fires only
        // through a gate, so the id is non-null whenever this arm fires).
        assertEquals(
            ScanFileOutcome.Refused(FileSnapshot("rec.m4a", 1234L, now, refusedBy = "llm")),
            outcome(
                SharedAudioHandler.CopyResult.DurationTooLong(
                    600L, exceedsStableCeiling = true),
                refusedBy = "llm"))
    }

    @Test
    fun `an llm refusal stamps the model its verdict keyed on`() {
        // The llm row's verdict moves with the SELECTED model, so the
        // stamp carries the gate-resolved path beside the id or a
        // model-only flip inside that backend keeps the file settled.
        assertEquals(
            ScanFileOutcome.Refused(FileSnapshot(
                "rec.m4a", 1234L, now, refusedBy = "llm",
                refusedByModel = "/models/gemma-4.litertlm")),
            outcome(
                SharedAudioHandler.CopyResult.DurationTooLong(
                    600L, exceedsStableCeiling = true),
                refusedBy = "llm",
                refusedByModel = "/models/gemma-4.litertlm"))
    }

    @Test
    fun `a byte-bound refusal never stamps the model key`() {
        // The byte bound is model-independent (a row that cannot stream
        // cannot stream under any of its models), so carrying the model
        // key there would re-arm the refusal on every model flip for no
        // reason; only the duration class keys its verdict on the model.
        assertEquals(
            ScanFileOutcome.Refused(
                FileSnapshot("rec.m4a", 1234L, now, refusedBy = "llm")),
            outcome(
                SharedAudioHandler.CopyResult.FileTooLarge,
                refusedBy = "llm",
                refusedByModel = "/models/gemma-4.litertlm"))
    }

    @Test
    fun `a successful enqueue keeps its stamp`() {
        assertEquals(
            ScanFileOutcome.Enqueued(FileSnapshot("rec.m4a", 1234L, now)),
            outcome(SharedAudioHandler.CopyResult.Success("/data/rec.m4a")))
    }

    @Test
    fun `a fallback-notification enqueue still counts as enqueued`() {
        assertEquals(
            ScanFileOutcome.Enqueued(FileSnapshot("rec.m4a", 1234L, now)),
            outcome(
                SharedAudioHandler.CopyResult.Success("/data/rec.m4a"),
                InferenceEnqueue.Outcome.FallbackNotificationPosted))
    }

    @Test
    fun `a failed enqueue after a successful copy demotes to retry`() {
        assertEquals(
            ScanFileOutcome.Retry(FileSnapshot("rec.m4a", 1234L, null)),
            outcome(
                SharedAudioHandler.CopyResult.Success("/data/rec.m4a"),
                InferenceEnqueue.Outcome.Failed(IllegalStateException("fgs refused"))))
    }

    @Test
    fun `an unreadable copy demotes to retry`() {
        assertEquals(
            ScanFileOutcome.Retry(FileSnapshot("rec.m4a", 1234L, null)),
            outcome(SharedAudioHandler.CopyResult.Unreadable))
    }

    @Test
    fun `an out-of-space copy demotes to retry`() {
        assertEquals(
            ScanFileOutcome.Retry(FileSnapshot("rec.m4a", 1234L, null)),
            outcome(SharedAudioHandler.CopyResult.OutOfSpace(999)))
    }
}
