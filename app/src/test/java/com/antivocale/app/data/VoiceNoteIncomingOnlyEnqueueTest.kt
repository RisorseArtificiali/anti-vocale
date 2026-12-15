package com.antivocale.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.antivocale.app.audio.AudioPreprocessor
import com.antivocale.app.receiver.VoiceNoteIdentityCache
import com.antivocale.app.service.InferenceService
import com.antivocale.app.testing.TempDataStoreRule
import com.antivocale.app.testing.incomingDurationProbe
import com.antivocale.app.testing.sightedIdentityCache
import com.antivocale.app.testing.waIdentityNote
import io.mockk.coEvery
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * TASK-1187: the received-only gate's behavior at the CHOKE POINT
 * (VoiceNoteAutoTranscriber.enqueue), on the real preference store (the
 * ledger and the counters), a real identity cache, and a REAL sandbox
 * file (the skip's deletion is asserted on disk). runTest keeps the
 * label pass's 2s race window virtual. The gate's own truth tables are
 * pinned one level down in VoiceNoteIncomingGateTest; the shared
 * fixtures (and the real-clock anchor rule) live in
 * com.antivocale.app.testing.VoiceNoteIncomingTestFixtures.
 */
@RunWith(RobolectricTestRunner::class)
class VoiceNoteIncomingOnlyEnqueueTest {

    @get:Rule
    val dataStore = TempDataStoreRule("incoming-only")

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** The ledger seen by a LATER reader (the cross-instance read the
     *  persistence test in VoiceNoteSkipLedgerTest proves works). */
    private fun ledger() = VoiceNoteSkipLedger(dataStore.prefs)

    /** A REAL sandbox copy the skip path must delete. */
    private val sandbox: File
        get() = File(File(context.filesDir, "shared_audio"), "voicenote_$NOTE_NAME")

    private var resolveCount = 0

    private fun transcriber(cache: VoiceNoteIdentityCache, ap: AudioPreprocessor = incomingDurationProbe()):
        VoiceNoteAutoTranscriber {
        sandbox.parentFile!!.mkdirs()
        sandbox.writeText("opaque")
        val grant = mockk<VoiceNoteTreeGrant> {
            coEvery { resolve(any(), any(), any(), any()) } coAnswers {
                resolveCount++
                VoiceNoteTreeGrant.ResolveOutcome.Resolved(sandbox.absolutePath)
            }
        }
        return VoiceNoteAutoTranscriber(
            context,
            grant,
            ap,
            cache,
            mockk { coEvery { alreadyTranscribed(any()) } returns false },
            VoiceNoteSkipLedger(dataStore.prefs),
        )
    }

    private suspend fun enqueue(
        t: VoiceNoteAutoTranscriber,
        incomingOnly: Boolean,
        catchup: Boolean = false,
        source: VoiceNoteSource = VoiceNoteSource.WHATSAPP,
    ) = t.enqueue(
        "/tree/202435/$NOTE_NAME", System.currentTimeMillis(), treeUri = "content://tree/live", source,
        catchup, preCopyGate = null, incomingOnly = incomingOnly)

    /** AC #1: with the toggle OFF the gate branch is unreachable and the
     *  note transcribes exactly as before (ledger and counter untouched,
     *  the sandbox copy kept). */
    @Test
    fun `toggle off transcribes even when the gate would skip`() = runTest {
        // Counterfactual: sighted, no candidates anywhere: had the gate
        // run, this note is the user's own and would be skipped.
        val t = transcriber(sightedIdentityCache(System.currentTimeMillis()))
        assertEquals(
            VoiceNoteAutoTranscriber.EnqueueOutcome.ENQUEUED,
            enqueue(t, incomingOnly = false))
        assertFalse(ledger().hasSkipped("voicenote_$NOTE_NAME"))
        assertEquals(0, dataStore.prefs.voiceNoteIncomingSkipCount.first())
        assertTrue("the sandbox copy is kept", sandbox.isFile)
    }

    /** AC #3: the label pass's own verdict answers the gate. */
    @Test
    fun `a labeled note is transcribed with its sender`() = runTest {
        val now = System.currentTimeMillis()
        val t = transcriber(sightedIdentityCache(now, notes = arrayOf(waIdentityNote(postedAtMs = now - 10_000))))
        assertEquals(
            VoiceNoteAutoTranscriber.EnqueueOutcome.ENQUEUED,
            enqueue(t, incomingOnly = true))
        assertEquals(
            "Anna",
            shadowOf(context.applicationContext as android.app.Application)
                .nextStartedService.getStringExtra(InferenceService.EXTRA_SENDER_NAME))
    }

    /** AC #3: BLIND fails open. */
    @Test
    fun `blind when the identity feature is off`() = runTest {
        val cache = VoiceNoteIdentityCache().apply { accepting = false }
        val t = transcriber(cache)
        assertEquals(
            VoiceNoteAutoTranscriber.EnqueueOutcome.ENQUEUED,
            enqueue(t, incomingOnly = true))
        assertTrue(sandbox.isFile)
    }

    /** AC #3: a catch-up sweep entry is blind by definition. */
    @Test
    fun `blind for a catch-up sweep entry`() = runTest {
        val t = transcriber(sightedIdentityCache(System.currentTimeMillis()))
        assertEquals(
            VoiceNoteAutoTranscriber.EnqueueOutcome.ENQUEUED,
            enqueue(t, incomingOnly = true, catchup = true))
    }

    /** AC #4/#5: sighted and unmatched: terminal skip, no dispatch, the
     *  sandbox copy deleted, the ledger stamped, the counter bumped for
     *  THIS client only. */
    @Test
    fun `sighted and unmatched skips terminally with full hygiene`() = runTest {
        val t = transcriber(sightedIdentityCache(System.currentTimeMillis()))
        assertEquals(
            VoiceNoteAutoTranscriber.EnqueueOutcome.SKIPPED_INCOMING,
            enqueue(t, incomingOnly = true))
        assertNull(
            "no service may start for a skipped note",
            shadowOf(context.applicationContext as android.app.Application).nextStartedService)
        assertFalse("the skipped note's sandbox copy is deleted", sandbox.isFile)
        assertTrue(ledger().hasSkipped("voicenote_$NOTE_NAME"))
        assertEquals(1, dataStore.prefs.voiceNoteIncomingSkipCount.first())
        assertEquals("the other client's counter is untouched",
            0, dataStore.prefs.voiceNoteBusinessIncomingSkipCount.first())
    }

    /** AC #5/#6: the skip is TERMINAL; the catch-up burst a process death
     *  would trigger never re-resolves (never mind re-transcribes) it. */
    @Test
    fun `a skipped note's redelivery never resolves again`() = runTest {
        val t = transcriber(sightedIdentityCache(System.currentTimeMillis()))
        enqueue(t, incomingOnly = true)
        val resolvesAfterSkip = resolveCount
        assertEquals(
            "the catch-up redelivery (blind, exempt by the plan's own rule) still stops at the ledger",
            VoiceNoteAutoTranscriber.EnqueueOutcome.SKIPPED_INCOMING,
            enqueue(t, incomingOnly = true, catchup = true))
        assertEquals("the redelivery short-circuits BEFORE the SAF resolve", resolvesAfterSkip, resolveCount)
        assertEquals("one skip, one counter bump", 1, dataStore.prefs.voiceNoteIncomingSkipCount.first())
    }

    /** The wide read-only pass's rescue direction (the auto-download-off
     *  class): an unconsumed notification minutes old keeps the note
     *  transcribed, and the gate never marks it consumed. */
    @Test
    fun `the wide pass rescues a deferred-download note without consuming`() = runTest {
        val now = System.currentTimeMillis()
        val cache = sightedIdentityCache(now, notes = arrayOf(waIdentityNote(postedAtMs = now - 5 * 60_000)))
        val t = transcriber(cache)
        assertEquals(
            VoiceNoteAutoTranscriber.EnqueueOutcome.ENQUEUED,
            enqueue(t, incomingOnly = true))
        assertEquals(
            "the wide match stays unconsumed (read-only pass)",
            1, cache.unconsumedForPackage("com.whatsapp").size)
    }

    /** AC #6: per-source isolation at the choke point. */
    @Test
    fun `the other client's notifications never keep this note`() = runTest {
        val now = System.currentTimeMillis()
        val cache = sightedIdentityCache(now, notes = arrayOf(
            waIdentityNote(postedAtMs = now - 10_000, packageName = "com.whatsapp.w4b",
                sender = "Business sender")))
        val t = transcriber(cache)
        assertEquals(
            VoiceNoteAutoTranscriber.EnqueueOutcome.SKIPPED_INCOMING,
            enqueue(t, incomingOnly = true))
    }

    /** The off-behavior contract: turning the toggle off makes previously
     *  skipped notes eligible again (the ledger rides the flag). */
    @Test
    fun `turning the toggle off re-enables a skipped note`() = runTest {
        val t = transcriber(sightedIdentityCache(System.currentTimeMillis()))
        enqueue(t, incomingOnly = true)
        sandbox.writeText("re-copied")
        assertEquals(
            VoiceNoteAutoTranscriber.EnqueueOutcome.ENQUEUED,
            enqueue(t, incomingOnly = false))
    }

    private companion object {
        // Five-digit counter: canonicalNoteName zero-pads to WA%05d, and
        // the ledger/taskId assertions key the CANONICAL name.
        const val NOTE_NAME = "PTT-20261214-WA00001.opus"
    }
}
