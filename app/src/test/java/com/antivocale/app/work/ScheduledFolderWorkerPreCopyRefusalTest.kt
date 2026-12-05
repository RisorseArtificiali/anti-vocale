package com.antivocale.app.work

import com.antivocale.app.data.FileSnapshot
import com.antivocale.app.service.InferenceEnqueue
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
    ) = scanFileOutcome("rec.m4a", 1234L, now, copy, enqueue)

    @Test
    fun `an absolute-clamp duration refusal stamps the never-again fact`() {
        assertEquals(
            ScanFileOutcome.Refused(FileSnapshot("rec.m4a", 1234L, now)),
            outcome(SharedAudioHandler.CopyResult.DurationTooLong(
                com.antivocale.app.audio.AudioDurationPolicy.SESSION_MAX_SECONDS)))
    }

    @Test
    fun `a memory-derived duration refusal demotes to retry`() {
        // TASK-1130: below the absolute clamp = the memory-derived ceiling,
        // which isTerminalPolicyRefusal keeps off the permanent list.
        assertEquals(
            ScanFileOutcome.Retry(FileSnapshot("rec.m4a", 1234L, null)),
            outcome(SharedAudioHandler.CopyResult.DurationTooLong(
                com.antivocale.app.audio.AudioDurationPolicy.SESSION_MAX_SECONDS - 1)))
    }

    @Test
    fun `a byte-bound refusal stamps the never-again fact too`() {
        assertEquals(
            ScanFileOutcome.Refused(FileSnapshot("rec.m4a", 1234L, now)),
            outcome(SharedAudioHandler.CopyResult.FileTooLarge))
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
