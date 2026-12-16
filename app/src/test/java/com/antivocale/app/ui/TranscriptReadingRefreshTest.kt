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
 * re-derives the content only when a probed signal moves; a transient
 * storage failure retries instead of crashing the host.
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
            content("chunk 1", LogEntry.Status.PROCESSING), // unchanged text
            content("chunk 1", LogEntry.Status.PROCESSING), // still unchanged
            content("chunk 1 chunk 2", LogEntry.Status.PROCESSING), // arrives LATE
            content("chunk 1 chunk 2 final", LogEntry.Status.SUCCESS),
        )
        val seen = mutableListOf<String>()
        var i = 0
        // Between loads the probe answers the row's CURRENT snapshot: only
        // when the stored head grows does the loop re-derive. Stagnant
        // stretches of probes, then growth, then the terminal render.
        val probeAnswers = listOf(
            signal(LogEntry.Status.PROCESSING, 7),
            signal(LogEntry.Status.PROCESSING, 7),
            signal(LogEntry.Status.PROCESSING, 15),
            signal(LogEntry.Status.PROCESSING, 15),
            signal(LogEntry.Status.PROCESSING, 15),
            signal(LogEntry.Status.PROCESSING, 21),
        )
        var p = 0
        refreshReadingWhileActive(
            taskId = "t",
            load = { states[i++] },
            probe = { probeAnswers[p++] },
            onUpdate = { seen.add(it.transcript) },
            onRowMissing = { error("row never goes missing in this scenario") },
        )
        // Every state was rendered, including the one that arrived after
        // two stagnant polls (the old loop stopped before it).
        assertEquals(states.map { it.transcript }, seen)
    }

    @Test
    fun `terminal status renders once and stops`() = runTest {
        var loads = 0
        refreshReadingWhileActive(
            taskId = "t",
            load = { loads++; content("done", LogEntry.Status.SUCCESS) },
            probe = { error("the probe is never read on a terminal render") },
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
            probe = { error("the probe is never read on a terminal render") },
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
            probe = { error("the probe is never reached without a row") },
            onUpdate = { updates++ },
            onRowMissing = { missing++ },
        )
        assertEquals(0, updates)
        assertEquals(1, missing)
    }

    @Test
    fun `row disappearing during the probe routes to onRowMissing`() = runTest {
        var missing = 0
        refreshReadingWhileActive(
            taskId = "t",
            load = { content("live", LogEntry.Status.PROCESSING) },
            probe = { null },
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
        refreshReadingWhileActive(
            taskId = "t",
            load = { loads++; if (loads == 1) content("queued text", LogEntry.Status.QUEUED)
                else content("queued text", LogEntry.Status.SUCCESS) },
            probe = { signal(LogEntry.Status.PROCESSING, 11) },
            onUpdate = { },
            onRowMissing = { },
        )
        assertEquals(2, loads)
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun `paused row re-derives only when the probe moves`() = runTest {
        var loads = 0
        val probeAnswers = listOf(
            signal(LogEntry.Status.PAUSED, 6),
            signal(LogEntry.Status.PAUSED, 6),
            signal(LogEntry.Status.PAUSED, 6),
            signal(LogEntry.Status.SUCCESS, 12),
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
        assertEquals(4, p)
        assertEquals(4 * READING_PAUSED_POLL_MS, currentTime)
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun `virtual clock proves the paused probe ticks at 10s`() = runTest {
        var probeReads = 0
        var loads = 0
        refreshReadingWhileActive(
            taskId = "t",
            load = { loads++; if (loads == 1) content("a", LogEntry.Status.PAUSED)
                else content("b", LogEntry.Status.SUCCESS) },
            probe = { probeReads++; signal(LogEntry.Status.PROCESSING, 1) },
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
        refreshReadingWhileActive(
            taskId = "t",
            load = { loads++; if (loads == 1) content("a", LogEntry.Status.PROCESSING)
                else content("b", LogEntry.Status.SUCCESS) },
            probe = { signal(LogEntry.Status.SUCCESS, 1) },
            onUpdate = { },
            onRowMissing = { },
        )
        // One active-interval lean tick between the live load and the
        // terminal one.
        assertEquals(READING_ACTIVE_POLL_MS, currentTime)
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
            probe = { error("the probe is never reached without a row") },
            onUpdate = { },
            onRowMissing = { },
        )
        assertEquals(2, loads)
    }

    @Test
    fun `transient probe failure retries instead of crashing`() = runTest {
        var probeReads = 0
        var loads = 0
        refreshReadingWhileActive(
            taskId = "t",
            load = { loads++; if (loads == 1) content("a", LogEntry.Status.PROCESSING)
                else content("b", LogEntry.Status.SUCCESS) },
            probe = {
                probeReads++
                if (probeReads == 1) throw IllegalStateException("transient IO")
                signal(LogEntry.Status.SUCCESS, 1)
            },
            onUpdate = { },
            onRowMissing = { },
        )
        assertEquals(2, probeReads)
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
