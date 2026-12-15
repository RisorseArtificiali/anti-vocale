package com.antivocale.app.receiver

import com.antivocale.app.audio.AudioPreprocessor
import com.antivocale.app.testing.incomingDurationProbe
import com.antivocale.app.testing.sightedIdentityCache
import com.antivocale.app.testing.waIdentityNote
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * TASK-1187 (GH #222): the received-only gate's JVM truth tables. The
 * label pass ([VoiceNoteSenderResolution.matchForDetection]) stays pinned
 * in its own file, untouched; these tables pin the NEW read-only verdict
 * only: the blind-vs-sighted matrix, the one-sided window's edges, the
 * unconsumed-only rule, the no-markConsumed contract, and the per-source
 * isolation. The shared fixtures (and the real-clock anchor rule) live
 * in com.antivocale.app.testing.VoiceNoteIncomingTestFixtures; each test
 * reads ONE anchor so the edge assertions stay exact.
 */
class VoiceNoteIncomingGateTest {

    private val ap = incomingDurationProbe()

    private fun evaluate(
        cache: VoiceNoteIdentityCache,
        detectedAtMs: Long,
        senderName: String? = null,
        catchup: Boolean = false,
        sourcePackage: String? = "com.whatsapp",
    ) = VoiceNoteIncomingGate.evaluate(
        cache, ap, sourcePackage, "/local/n.opus", detectedAtMs, senderName, catchup)

    /** The label pass's verdict answers the gate for free, cache untouched. */
    @Test
    fun `a labeled note is incoming without a second cache read`() {
        val t0 = System.currentTimeMillis()
        val cache = mockk<VoiceNoteIdentityCache>()
        every { cache.accepting } returns true
        assertEquals(
            VoiceNoteIncomingGate.Verdict.Incoming,
            evaluate(cache, detectedAtMs = t0, senderName = "Anna"))
        verify(exactly = 0) { cache.unconsumedForPackage(any()) }
    }

    // ---- the blind-vs-sighted matrix ----

    @Test
    fun `blind when the identity feature is off, even with a matching candidate`() {
        // accepting=false is also the label pass's own early return, so
        // this is the state every pre-1187 unlabeled note already had.
        val t0 = System.currentTimeMillis()
        // Accept FIRST (remember refuses entries while off), then flip
        // accepting off: the candidate is really in the cache, so the
        // blind short-circuit is proven to fire despite a matchable
        // candidate (code review: the accept-while-off shape tested
        // nothing but the empty cache).
        val cache = VoiceNoteIdentityCache().apply {
            accepting = true
            listenerConnectedAtMs = t0 - 60 * 60_000L
            remember(waIdentityNote(postedAtMs = t0))
            accepting = false
        }
        assertEquals(VoiceNoteIncomingGate.Verdict.Blind, evaluate(cache, t0))
    }

    @Test
    fun `blind for a catch-up sweep entry, even sighted and matching`() {
        val t0 = System.currentTimeMillis()
        val cache = sightedIdentityCache(t0, notes = arrayOf(waIdentityNote(postedAtMs = t0)))
        assertEquals(VoiceNoteIncomingGate.Verdict.Blind, evaluate(cache, t0, catchup = true))
    }

    @Test
    fun `blind when the listener never connected in this process`() {
        val cache = VoiceNoteIdentityCache().apply { accepting = true }
        assertEquals(VoiceNoteIncomingGate.Verdict.Blind, evaluate(cache, System.currentTimeMillis()))
    }

    @Test
    fun `blind while the listener connected inside the lookback, sighted past it`() {
        // The edge: exactly LOOKBACK before the detection is SIGHTED (the
        // window's oldest reachable notification was posted while
        // connected); one millisecond later is blind.
        val t0 = System.currentTimeMillis()
        run {
            val cache = sightedIdentityCache(t0, connectedBeforeAnchorMs = VoiceNoteIncomingGate.LOOKBACK_MS)
            assertEquals(VoiceNoteIncomingGate.Verdict.SightedSkip, evaluate(cache, t0))
        }
        run {
            val cache = sightedIdentityCache(t0, connectedBeforeAnchorMs = VoiceNoteIncomingGate.LOOKBACK_MS - 1)
            assertEquals(VoiceNoteIncomingGate.Verdict.Blind, evaluate(cache, t0))
        }
    }

    // ---- the one-sided window's edges (sighted) ----

    @Test
    fun `an unconsumed candidate at the lookback edge is incoming`() {
        val t0 = System.currentTimeMillis()
        val cache = sightedIdentityCache(t0, notes = arrayOf(
            waIdentityNote(postedAtMs = t0 - VoiceNoteIncomingGate.LOOKBACK_MS)))
        assertEquals(VoiceNoteIncomingGate.Verdict.Incoming, evaluate(cache, t0))
    }

    @Test
    fun `a candidate one millisecond past the lookback does not count`() {
        val t0 = System.currentTimeMillis()
        val cache = sightedIdentityCache(t0, notes = arrayOf(
            waIdentityNote(postedAtMs = t0 - VoiceNoteIncomingGate.LOOKBACK_MS - 1)))
        assertEquals(VoiceNoteIncomingGate.Verdict.SightedSkip, evaluate(cache, t0))
    }

    @Test
    fun `a candidate inside the forward race window is incoming, one past it is not`() {
        val t0 = System.currentTimeMillis()
        run {
            val cache = sightedIdentityCache(t0, notes = arrayOf(
                waIdentityNote(postedAtMs = t0 + VoiceNoteSenderResolution.RACE_WINDOW_MS)))
            assertEquals(VoiceNoteIncomingGate.Verdict.Incoming, evaluate(cache, t0))
        }
        run {
            val cache = sightedIdentityCache(t0, notes = arrayOf(
                waIdentityNote(postedAtMs = t0 + VoiceNoteSenderResolution.RACE_WINDOW_MS + 1)))
            assertEquals(VoiceNoteIncomingGate.Verdict.SightedSkip, evaluate(cache, t0))
        }
    }

    // ---- the unconsumed-only and no-markConsumed contracts ----

    @Test
    fun `a consumed candidate never justifies a later note`() {
        // The label pass consumed this entry for ANOTHER note; the wide
        // pass must not let it answer for this one too.
        val t0 = System.currentTimeMillis()
        val cache = sightedIdentityCache(t0, notes = arrayOf(waIdentityNote(postedAtMs = t0 - 30_000)))
        cache.markConsumed(cache.unconsumedForPackage("com.whatsapp").single())
        assertEquals(VoiceNoteIncomingGate.Verdict.SightedSkip, evaluate(cache, t0))
    }

    @Test
    fun `the gate never marks its wide match consumed`() {
        // READ-ONLY: the wide pass's match is existence evidence, not
        // identity; the notification stays available to label the note
        // it actually belongs to (the TASK-833 reasoning).
        val t0 = System.currentTimeMillis()
        val cache = sightedIdentityCache(t0, notes = arrayOf(waIdentityNote(postedAtMs = t0 - 5 * 60_000)))
        assertEquals(VoiceNoteIncomingGate.Verdict.Incoming, evaluate(cache, t0))
        assertEquals(
            "the wide match stays unconsumed",
            1,
            cache.unconsumedForPackage("com.whatsapp").size)
    }

    // ---- per-source isolation and the matcher's own rule ----

    @Test
    fun `the other client's notifications never justify this client's note`() {
        // The exact-package filter the label pass already pins, on the
        // wide window: a Business notification must not keep a WhatsApp
        // note from its skip.
        val t0 = System.currentTimeMillis()
        val cache = sightedIdentityCache(t0, notes = arrayOf(
            waIdentityNote(postedAtMs = t0 - 30_000, packageName = "com.whatsapp.w4b")))
        assertEquals(VoiceNoteIncomingGate.Verdict.SightedSkip, evaluate(cache, t0))
    }

    @Test
    fun `a duration disagreement is a sighted skip, not incoming`() {
        val t0 = System.currentTimeMillis()
        val cache = sightedIdentityCache(t0, notes = arrayOf(
            waIdentityNote(postedAtMs = t0 - 30_000, durationSeconds = 42)))
        assertEquals(VoiceNoteIncomingGate.Verdict.SightedSkip, evaluate(cache, t0))
    }

    @Test
    fun `TASK-1202 a duration probe failure fails open to Blind, not SightedSkip`() {
        val t0 = System.currentTimeMillis()
        val cache = sightedIdentityCache(t0, notes = arrayOf(
            waIdentityNote(postedAtMs = t0 - 30_000, durationSeconds = 6)))
        val failingProbe = mockk<AudioPreprocessor> {
            every { getAudioDuration(any()) } throws java.io.IOException("unreadable")
        }
        assertEquals(
            VoiceNoteIncomingGate.Verdict.Blind,
            VoiceNoteIncomingGate.evaluate(
                cache, failingProbe, "com.whatsapp", "/local/n.opus", t0, null, false))
    }
}
