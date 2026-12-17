package com.antivocale.app.ui

import com.antivocale.app.ui.viewmodel.LogEntry
import com.antivocale.app.ui.viewmodel.hasCompletedResult
import com.antivocale.app.ui.viewmodel.hasCopyableResult
import com.antivocale.app.util.TranscriptSignature
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1207: fable refuted the text-stagnation stop on device (chunks
 * arrive every 20-50s, so the sheet froze after ~4s). These tests pin the
 * replacement law: the refresh renders the row's live state, waits on the
 * LEAN probe (status + stored length only, never a payload re-read), and
 * re-derives the content only when a probed signal moves; the baseline is
 * PROBE TO PROBE (fable's follow-up: the loaded transcript's length is the
 * annotated reassembled text and legitimately disagrees with
 * length(result) on cued or spilled rows, which must NOT trigger a
 * re-derive every cycle); a transient storage failure retries instead of
 * crashing the host.
 */
class TranscriptReadingRefreshTest {

    private fun content(text: String, status: LogEntry.Status) =
        TranscriptReadingContent(
            transcript = text,
            summary = null,
            audioDurationSeconds = 1.0,
            senderName = null,
            signature = TranscriptSignature.Spec("sig", "SUFFIX"),
            status = status,
        )

    /** The probe signal for a stored row state. */
    private fun signal(status: LogEntry.Status, textLength: Long) = status to textLength

    @Test
    fun `stagnant text does not stop the refresh while processing`() = runTest {
        val states = listOf(
            content("chunk 1", LogEntry.Status.PROCESSING),
            content("chunk 1 chunk 2", LogEntry.Status.PROCESSING),
            content("chunk 1 chunk 2 final", LogEntry.Status.SUCCESS),
        )
        val seen = mutableListOf<String>()
        var i = 0
        // One baseline probe per cycle, then wait probes that answer the
        // row's CURRENT snapshot: only growth breaks a wait. Three stagnant
        // probes (the old loop died after two) then growth, twice.
        val probeAnswers = listOf(
            signal(LogEntry.Status.PROCESSING, 7), // cycle 1 baseline
            signal(LogEntry.Status.PROCESSING, 7),
            signal(LogEntry.Status.PROCESSING, 7),
            signal(LogEntry.Status.PROCESSING, 7),
            signal(LogEntry.Status.PROCESSING, 15), // growth breaks the wait
            signal(LogEntry.Status.PROCESSING, 15), // cycle 2 baseline
            signal(LogEntry.Status.PROCESSING, 15),
            signal(LogEntry.Status.PROCESSING, 15),
            signal(LogEntry.Status.PROCESSING, 21), // growth breaks the wait
            signal(LogEntry.Status.PROCESSING, 21), // cycle 3 baseline
        )
        var p = 0
        refreshReadingWhileActive(
            taskId = "t",
            load = { states[i++] },
            probe = { probeAnswers[p++] },
            onUpdate = { seen.add(it.transcript) },
            onRowMissing = { error("row never goes missing in this scenario") },
        )
        // Every state was rendered, including the ones that arrived after
        // stagnant probes (the old loop stopped before it).
        assertEquals(states.map { it.transcript }, seen)
        assertEquals(10, p)
    }

    @Test
    fun `terminal status renders once and stops`() = runTest {
        var loads = 0
        refreshReadingWhileActive(
            taskId = "t",
            load = { loads++; content("done", LogEntry.Status.SUCCESS) },
            probe = { signal(LogEntry.Status.SUCCESS, 4) },
            onUpdate = { },
            onRowMissing = { },
        )
        assertEquals(1, loads)
    }

    @Test
    fun `error is terminal`() = runTest {
        var loads = 0
        refreshReadingWhileActive(
            taskId = "t",
            load = { loads++; content("", LogEntry.Status.ERROR) },
            probe = { signal(LogEntry.Status.ERROR, 0) },
            onUpdate = { },
            onRowMissing = { },
        )
        assertEquals(1, loads)
    }

    @Test
    fun `missing row routes to onRowMissing and never updates`() = runTest {
        var updates = 0
        var missing = 0
        refreshReadingWhileActive(
            taskId = "t",
            load = { null },
            probe = { signal(LogEntry.Status.PROCESSING, 0) },
            onUpdate = { updates++ },
            onRowMissing = { missing++ },
        )
        assertEquals(0, updates)
        assertEquals(1, missing)
    }

    @Test
    fun `row disappearing during the probe wait routes to onRowMissing`() = runTest {
        var missing = 0
        val probeAnswers = listOf(
            signal(LogEntry.Status.PROCESSING, 4), // baseline
            null, // row gone
        )
        var p = 0
        refreshReadingWhileActive(
            taskId = "t",
            load = { content("live", LogEntry.Status.PROCESSING) },
            probe = { probeAnswers[p++] },
            onUpdate = { },
            onRowMissing = { missing++ },
        )
        assertEquals(1, missing)
    }

    @Test
    fun `probe-only change of status re-derives without a length move`() = runTest {
        // A queued row promotes to PROCESSING with the same stored length:
        // the status signal alone must trigger the re-derive.
        var loads = 0
        var probeReads2 = 0
        refreshReadingWhileActive(
            taskId = "t",
            load = { loads++; if (loads == 1) content("queued text", LogEntry.Status.QUEUED)
                else content("queued text", LogEntry.Status.SUCCESS) },
            probe = { listOf(
                signal(LogEntry.Status.QUEUED, 11), // baseline
                signal(LogEntry.Status.PROCESSING, 11), // status-only move
                signal(LogEntry.Status.PROCESSING, 11), // post-move baseline
            )[probeReads2++] },
            onUpdate = { },
            onRowMissing = { },
        )
        assertEquals(2, loads)
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun `length disagreement between probe and transcript never forces a re-derive`() = runTest {
        // Fable's follow-up finding: on a cued or spilled row the ANNOTATED
        // transcript's length (25) disagrees with length(result) (20). The
        // probe-to-probe baseline must keep waiting; only real growth (30)
        // breaks it. The pre-fix probe-vs-load baseline broke on the first
        // tick and re-derived every cycle.
        var loads = 0
        var probeReads = 0
        val probeAnswers = listOf(
            signal(LogEntry.Status.PROCESSING, 20), // baseline
            signal(LogEntry.Status.PROCESSING, 20),
            signal(LogEntry.Status.PROCESSING, 20),
            signal(LogEntry.Status.PROCESSING, 30), // real growth
            signal(LogEntry.Status.SUCCESS, 30), // post-move baseline
        )
        refreshReadingWhileActive(
            taskId = "t",
            load = { loads++; if (loads == 1)
                content("annotated text of 25 chars", LogEntry.Status.PROCESSING)
                else content("grown to 30", LogEntry.Status.SUCCESS) },
            probe = { probeAnswers[probeReads++] },
            onUpdate = { },
            onRowMissing = { },
        )
        // Three lean ticks survived the length mismatch before real growth;
        // the old baseline would have re-derived on the very first one.
        assertEquals(5, probeReads)
        assertEquals(2, loads)
        assertEquals(3 * READING_ACTIVE_POLL_MS, currentTime)
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun `paused row re-derives only when the probe moves`() = runTest {
        var loads = 0
        val probeAnswers = listOf(
            signal(LogEntry.Status.PAUSED, 6), // baseline
            signal(LogEntry.Status.PAUSED, 6),
            signal(LogEntry.Status.PAUSED, 6),
            signal(LogEntry.Status.PAUSED, 6),
            signal(LogEntry.Status.SUCCESS, 12),
            signal(LogEntry.Status.SUCCESS, 12), // post-move baseline
        )
        var p = 0
        refreshReadingWhileActive(
            taskId = "t",
            load = { loads++; if (loads == 1) content("parked", LogEntry.Status.PAUSED)
                else content("parked final", LogEntry.Status.SUCCESS) },
            probe = { probeAnswers[p++] },
            onUpdate = { },
            onRowMissing = { },
        )
        assertEquals(2, loads)
        assertEquals(6, p)
        assertEquals(4 * READING_PAUSED_POLL_MS, currentTime)
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun `virtual clock proves the paused probe ticks at 10s`() = runTest {
        var probeReads = 0
        var loads = 0
        val probeAnswers = listOf(
            signal(LogEntry.Status.PAUSED, 1), // baseline
            signal(LogEntry.Status.PROCESSING, 1), // move
            signal(LogEntry.Status.PROCESSING, 1), // post-move baseline
        )
        refreshReadingWhileActive(
            taskId = "t",
            load = { loads++; if (loads == 1) content("a", LogEntry.Status.PAUSED)
                else content("b", LogEntry.Status.SUCCESS) },
            probe = { probeAnswers[probeReads++] },
            onUpdate = { },
            onRowMissing = { },
        )
        // Exactly one 10s lean tick before the movement broke the wait.
        assertEquals(READING_PAUSED_POLL_MS, currentTime)
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun `active probe interval is 2s`() = runTest {
        var loads = 0
        val probeAnswers = listOf(
            signal(LogEntry.Status.PROCESSING, 1), // baseline
            signal(LogEntry.Status.SUCCESS, 1), // move
            signal(LogEntry.Status.SUCCESS, 1), // post-move baseline
        )
        var p = 0
        refreshReadingWhileActive(
            taskId = "t",
            load = { loads++; if (loads == 1) content("a", LogEntry.Status.PROCESSING)
                else content("b", LogEntry.Status.SUCCESS) },
            probe = { probeAnswers[p++] },
            onUpdate = { },
            onRowMissing = { },
        )
        // One active-interval lean tick between the live load and the
        // terminal one.
        assertEquals(READING_ACTIVE_POLL_MS, currentTime)
    }

    @Test
    fun `persistent probe failures are bounded, not retried forever`() = runTest {
        // Code review: a corrupted row (unknown status string) must not spin
        // the loading state with Log.w spam every 2s; after the bound the
        // host is routed to the visible exit. The probe fails first in the
        // cycle, so the load never runs.
        var loads = 0
        var missing = 0
        refreshReadingWhileActive(
            taskId = "t",
            load = { loads++; content("never", LogEntry.Status.PROCESSING) },
            probe = { throw IllegalArgumentException("unknown status FINISHED") },
            onUpdate = { },
            onRowMissing = { missing++ },
        )
        assertEquals(0, loads)
        assertEquals(1, missing)
    }

    @Test
    fun `persistent load failures are bounded even with a healthy probe`() = runTest {
        // Code review round 2: the baseline probe SUCCEEDS every cycle, so a
        // reset keyed on it would restart the load's failure streak forever;
        // the reset must key on real progress (a successful load) only.
        var loads = 0
        var missing = 0
        refreshReadingWhileActive(
            taskId = "t",
            load = { loads++; throw IllegalStateException("storage gone") },
            probe = { signal(LogEntry.Status.PROCESSING, 4) },
            onUpdate = { },
            onRowMissing = { missing++ },
        )
        assertEquals(READING_MAX_CONSECUTIVE_FAILURES, loads)
        assertEquals(1, missing)
    }

    @Test
    fun `a successful load between failures resets the consecutive-failure count`() = runTest {
        // Four load failures, one successful render, then a clean terminal:
        // the streak never reaches the bound and the loop ends normally.
        var loads = 0
        var missing = 0
        // Positional answers: each failed load's retry re-probes its own
        // baseline, so the four failures consume five identical baselines
        // before the successful render's wait sees the terminal move.
        val probeAnswers = listOf(
            signal(LogEntry.Status.PROCESSING, 1), // cycle-1 baseline
            signal(LogEntry.Status.PROCESSING, 1), // retry baselines x4
            signal(LogEntry.Status.PROCESSING, 1),
            signal(LogEntry.Status.PROCESSING, 1),
            signal(LogEntry.Status.PROCESSING, 1),
            signal(LogEntry.Status.SUCCESS, 1), // the move that breaks the wait
            signal(LogEntry.Status.SUCCESS, 1), // terminal cycle baseline
        )
        var p = 0
        refreshReadingWhileActive(
            taskId = "t",
            load = {
                loads++
                if (loads <= 4) throw IllegalStateException("transient")
                if (loads == 5) content("live", LogEntry.Status.PROCESSING)
                else content("done", LogEntry.Status.SUCCESS)
            },
            probe = { probeAnswers[p++] },
            onUpdate = { },
            onRowMissing = { missing++ },
        )
        assertEquals(0, missing)
        assertEquals(6, loads)
        assertEquals(7, p)
    }

    @Test
    fun `transient load failure retries instead of crashing`() = runTest {
        var loads = 0
        refreshReadingWhileActive(
            taskId = "t",
            load = {
                loads++
                if (loads == 1) throw IllegalStateException("transient SQLiteBusy")
                content("recovered", LogEntry.Status.SUCCESS)
            },
            probe = { signal(LogEntry.Status.PROCESSING, 0) },
            onUpdate = { },
            onRowMissing = { },
        )
        assertEquals(2, loads)
    }

    @Test
    fun `transient baseline probe failure retries instead of crashing`() = runTest {
        var probeReads = 0
        var loads = 0
        refreshReadingWhileActive(
            taskId = "t",
            load = { loads++; if (loads == 1) content("a", LogEntry.Status.PROCESSING)
                else content("b", LogEntry.Status.SUCCESS) },
            probe = {
                probeReads++
                when (probeReads) {
                    1 -> throw IllegalStateException("transient IO")
                    2 -> signal(LogEntry.Status.PROCESSING, 1) // baseline sticks
                    3 -> signal(LogEntry.Status.SUCCESS, 1) // move
                    else -> signal(LogEntry.Status.SUCCESS, 1) // post-move baseline
                }
            },
            onUpdate = { },
            onRowMissing = { },
        )
        // Baseline throw -> retry; second baseline sticks; the live load
        // runs; the wait probe moves to terminal; the post-move baseline
        // rides the terminal load's cycle.
        assertEquals(4, probeReads)
        assertEquals(2, loads)
    }

    @Test
    fun `isReadingTerminal law`() {
        assertTrue(isReadingTerminal(LogEntry.Status.SUCCESS))
        assertTrue(isReadingTerminal(LogEntry.Status.ERROR))
        assertEquals(
            listOf(false, false, false),
            listOf(LogEntry.Status.QUEUED, LogEntry.Status.PROCESSING, LogEntry.Status.PAUSED)
                .map { isReadingTerminal(it) },
        )
    }

    @Test
    fun `blur gate needs api 31 and device blur support`() {
        assertEquals(false, shouldBlurBehind(30, true))
        assertEquals(false, shouldBlurBehind(31, false))
        assertEquals(true, shouldBlurBehind(31, true))
        assertEquals(true, shouldBlurBehind(36, true))
    }

    @Test
    fun `reading surface is fully opaque, immune to skin translucency`() {
        assertEquals(1.0f, com.antivocale.app.ui.components.READING_SURFACE_ALPHA)
    }

    @Test
    fun `sheet gates ride the shared History laws`() {
        // Share: final only (the hasCompletedResult law over the annotated text).
        assertTrue(hasCompletedResult(LogEntry.Status.SUCCESS, "text"))
        assertEquals(
            listOf(false, false, false, false),
            listOf(LogEntry.Status.QUEUED, LogEntry.Status.PROCESSING,
                LogEntry.Status.PAUSED, LogEntry.Status.ERROR)
                .map { hasCompletedResult(it, "text") },
        )
        assertEquals(false, hasCompletedResult(LogEntry.Status.SUCCESS, ""))
        // Copy: TASK-711 interim allowed, ERROR salvage excluded.
        assertEquals(
            listOf(true, true, true, false),
            listOf(LogEntry.Status.SUCCESS, LogEntry.Status.PROCESSING,
                LogEntry.Status.PAUSED, LogEntry.Status.ERROR)
                .map { hasCopyableResult(it, "text") },
        )
        assertEquals(false, hasCopyableResult(LogEntry.Status.PROCESSING, ""))
    }
}
