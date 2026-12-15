package com.antivocale.app.receiver

import android.util.Log
import com.antivocale.app.audio.AudioPreprocessor

/**
 * TASK-1187 (GH #222, the smartwatch workflow): decides whether a detected
 * voice note carries INCOMING evidence, so the caller can skip the notes
 * the user sent themselves. This is a READ-ONLY second opinion that runs
 * only when the label pass ([VoiceNoteSenderResolution.matchForDetection])
 * already answered null: the label pass stays the one writer of consumed
 * marks and the one source of names, and its verdict (a non-null
 * senderName) answers this gate for free.
 *
 * THE CONTRACT (fail open when blind, skip only when sighted):
 * BLIND means the cache provably cannot know about older notifications:
 * the identity feature is off (the cache not accepting), the listener
 * connected more recently than the lookback before the detection
 * (everything posted earlier is missing), or this is a catch-up sweep
 * entry (the process was not alive to see anything). A blind note is
 * TRANSCRIBED (today's behavior): a miss with missing evidence is not
 * evidence of outgoing. SIGHTED means the listener was up and accepting
 * through the whole lookback; only then does "no incoming evidence
 * anywhere" mean the note is (almost certainly) the user's own, and the
 * note is skipped.
 *
 * The wide pass deliberately REUSES the matcher but NEVER marks consumed:
 * a wide match only says "an unconsumed incoming notification of this
 * length exists", not "this note is that notification" (that certainty is
 * the label pass's alone). Its error direction is safe: a false ACCEPT
 * transcribes an outgoing note (today's behavior, wrist noise once), and
 * a received note is never lost to it.
 */
object VoiceNoteIncomingGate {

    /** The verdict for one detected note. */
    sealed interface Verdict {
        /** Incoming evidence exists (a label, or a wide unconsumed match). */
        data object Incoming : Verdict

        /** The cache could not have seen the relevant notifications. */
        data object Blind : Verdict

        /** Sighted, and nothing in the window matches: the user's own note. */
        data object SightedSkip : Verdict
    }

    /**
     * @param senderName the LABEL PASS's verdict for the same note (null
     *  when it labeled nothing). Non-null answers [Verdict.Incoming]
     *  without touching the cache again.
     * @param catchup the detection's catch-up flag (a sweep entry cannot
     *  have live notification evidence for its original moment).
     */
    fun evaluate(
        cache: VoiceNoteIdentityCache,
        audioPreprocessor: AudioPreprocessor,
        sourcePackage: String?,
        localPath: String,
        detectedAtMs: Long,
        senderName: String?,
        catchup: Boolean,
    ): Verdict {
        if (senderName != null) return Verdict.Incoming
        if (!cache.accepting) return Verdict.Blind
        if (catchup) return Verdict.Blind
        val connectedAtMs = cache.listenerConnectedAtMs ?: return Verdict.Blind
        // A listener that connected INSIDE the lookback has not seen the
        // notifications posted before the connect; a detection whose
        // window reaches that far back must fail open.
        if (connectedAtMs > detectedAtMs - LOOKBACK_MS) return Verdict.Blind
        val candidates = cache.unconsumedForPackage(sourcePackage.orEmpty()).filter {
            it.postedAtMs in wideWindowFor(detectedAtMs)
        }
        // Probe only when a candidate could match: an empty window must
        // not pay a second file read (the label pass already probed once).
        // TASK-1202: a null duration probe (unreadable file, codec error,
        // timing race) is a MEASUREMENT GAP, not evidence the note is
        // outgoing: fail open to Blind, exactly like every other state
        // where the gate cannot see.
        val duration = if (candidates.isEmpty()) null
        else VoiceNoteSenderResolution.probeDurationSeconds(audioPreprocessor, localPath)
        if (candidates.isNotEmpty() && duration == null) {
            Log.w(TAG, "incoming gate: duration probe failed, failing open to Blind")
            return Verdict.Blind
        }
        val wide = if (candidates.isEmpty() || duration == null) null
        else VoiceNoteIdentityMatcher.select(candidates, duration)
        Log.i(
            TAG,
            "incoming gate: sighted, ${candidates.size} unconsumed candidate(s) in window, " +
                "incoming=${wide != null}")
        return if (wide != null) Verdict.Incoming else Verdict.SightedSkip
    }

    /**
     * The wide pass's ONE-SIDED window: back [LOOKBACK_MS], forward only
     * the label pass's race window (the note's own notification can post
     * seconds after the file event; anything later than that cannot
     * belong to this note).
     */
    private fun wideWindowFor(detectedAtMs: Long): LongRange =
        (detectedAtMs - LOOKBACK_MS)..(detectedAtMs + VoiceNoteSenderResolution.RACE_WINDOW_MS)

    private const val TAG = "VoiceNoteIncomingGate"

    /**
     * How far back the wide pass looks for unconsumed incoming evidence,
     * and how far back the blindness rule requires the listener to have
     * been connected. 10 minutes, from three anchors:
     * - the TASK-833 log-line reality the label window's own KDoc names:
     *   with media auto-download off, the notification posts MINUTES
     *   before the user's tap writes the file; 10 minutes covers the
     *   deferred-tap class at human scale (see the notification, finish
     *   what you are doing, tap) without reaching into the cache's 6h
     *   long-tail of stale same-length notes;
     * - it is 10x the label pass's 60s window, the right order for a
     *   pass whose job is EXISTENCE of incoming evidence rather than the
     *   identity of the sender (the public precedent that pairs file
     *   arrival with incoming notifications, droidvoice, uses a 50s span
     *   for the identity-quality match and rejects event-based
     *   discrimination outright, corroborating the notification path and
     *   the one-sided shape);
     * - it bounds the post-rebind blindness window to one
     *   rebind-and-settle horizon: a listener that reconnected less than
     *   10 minutes ago keeps the gate open, matching how long a rebind
     *   actually blanks the RAM cache after process death.
     */
    internal const val LOOKBACK_MS = 10 * 60_000L
}
