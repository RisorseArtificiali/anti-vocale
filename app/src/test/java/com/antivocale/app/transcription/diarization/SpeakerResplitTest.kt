package com.antivocale.app.transcription.diarization

import com.antivocale.app.transcription.TimedSegment
import com.antivocale.app.transcription.TimedToken
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-678 (GH #83): the straddling-cue re-split, the pure half. The ACs
 * map: word-boundary split (AC1), the tier chain (AC2), word conservation
 * (AC3), boundary-inside-a-word / adjacent / no-tokens / overlapping (AC4).
 */
class SpeakerResplitTest {

    /** Tokens for the words "alpha beta gamma delta" spread over 0..4000ms. */
    private fun fourWordTokens(): List<TimedToken> = listOf(
        TimedToken("▁alpha", 0, 800),
        TimedToken("▁beta", 1000, 1800),
        TimedToken("▁gamma", 2000, 2800),
        TimedToken("▁delta", 3000, 4000),
    )

    private val cue = TimedSegment(
        startMs = 0, endMs = 4000,
        text = "alpha beta gamma delta",
        speaker = 0, speakerName = "Chiara",
    )

    /** Speaker 1 holds 1200..4000 (70% of the cue): a real straddle. */
    private val straddle = listOf(
        DiarizedSegment(0f, 1.2f, 0, 0.9f),
        DiarizedSegment(1.2f, 4.0f, 1, 0.9f),
    )

    @Test
    fun `tier one splits at the word nearest the boundary`() {
        val outcome = SpeakerResplit.resplit(cue, fourWordTokens(), straddle)
        assertEquals(SpeakerResplit.Tier.WORD_BOUNDARY, outcome.tier)
        assertEquals(2, outcome.cues.size)
        // Boundary 1200ms; word-gap midpoints: alpha/beta 900, beta/gamma
        // 1900, gamma/delta 2900. Nearest to 1200 is 900 (alpha/beta).
        val (first, second) = outcome.cues
        assertEquals("alpha", first.text)
        assertEquals("beta gamma delta", second.text)
        // Each half carries ITS OWN voice: 0 before the boundary, 1 after.
        assertEquals(0, first.speaker)
        assertEquals(1, second.speaker)
        assertTrue("halves touch, in order", second.startMs >= first.endMs)
    }

    @Test
    fun `a minority voice starting before the cue splits at its turnover, not the cue start`() {
        // TASK-1116: speaker 0 opens the cue (0..600, minority) and speaker 1
        // takes over at 600. The broken geometry returned the cue's own start
        // edge (interiorStart == cue.startMs), so the split chased the word
        // gap nearest 0 (425, after "alpha") instead of the 600ms turnover.
        val turnover = listOf(
            DiarizedSegment(0f, 0.6f, 0, 0.9f),
            DiarizedSegment(0.6f, 4.0f, 1, 0.9f),
        )
        val tokens = listOf(
            TimedToken("▁alpha", 0, 400),
            TimedToken("▁beta", 450, 500),
            TimedToken("▁gamma", 550, 1500),
            TimedToken("▁delta", 1600, 4000),
        )
        val outcome = SpeakerResplit.resplit(cue, tokens, turnover)
        assertEquals(SpeakerResplit.Tier.WORD_BOUNDARY, outcome.tier)
        // Word-gap midpoints 425, 525, 1550: nearest the 600ms turnover is
        // 525 (after "beta"), not 425.
        assertEquals(listOf("alpha beta", "gamma delta"), outcome.cues.map { it.text })
        assertEquals(0, outcome.cues[0].speaker)
        assertEquals(1, outcome.cues[1].speaker)
    }

    @Test
    fun `a minority interjection the halves cannot separate stays whole and mixed`() {
        // TASK-1117: speaker 1 interjects strictly inside the cue (500ms,
        // above the floor) but every split half re-votes to speaker 0, so a
        // split would attribute the interjection to the majority twice and
        // fragment the cue for nothing. The honest outcome is the tier-three
        // mix: one whole cue, no voice claimed, timing kept.
        val interjection = listOf(
            DiarizedSegment(0f, 3.5f, 0, 0.9f),
            DiarizedSegment(0.5f, 1.0f, 1, 0.9f),
        )
        val outcome = SpeakerResplit.resplit(cue, fourWordTokens(), interjection)
        assertEquals(SpeakerResplit.Tier.MIXED_LABEL, outcome.tier)
        val whole = outcome.cues.single()
        assertEquals("alpha beta gamma delta", whole.text)
        assertTrue(whole.mixedSpeakers)
        assertNull(whole.speaker)
        assertNull(whole.speakerName)
        // Only the fragmentation is refused: the measured token timing the
        // split would have sliced is still shipped on the whole cue.
        assertEquals(
            listOf(
                com.antivocale.app.transcription.TimedWord(0, 800),
                com.antivocale.app.transcription.TimedWord(1000, 1800),
                com.antivocale.app.transcription.TimedWord(2000, 2800),
                com.antivocale.app.transcription.TimedWord(3000, 4000),
            ),
            whole.words,
        )
    }

    @Test
    fun `word conservation holds across the split`() {
        val outcome = SpeakerResplit.resplit(cue, fourWordTokens(), straddle)
        val original = cue.text.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val rebuilt = outcome.cues.flatMap { it.text.split(Regex("\\s+")).filter { w -> w.isNotEmpty() } }
        assertEquals(original, rebuilt)
    }

    @Test
    fun `no tokens degrade to the proportional tier two`() {
        val outcome = SpeakerResplit.resplit(cue, emptyList(), straddle)
        assertEquals(SpeakerResplit.Tier.SILENCE_GAP, outcome.tier)
        assertEquals(2, outcome.cues.size)
        // Four even words over 4000ms, boundary 1200ms: the split nearest is
        // after word 1 (alpha alone) or word 2 - both halves must be >= 400ms.
        val rebuilt = outcome.cues.flatMap { it.text.split(Regex("\\s+")).filter { w -> w.isNotEmpty() } }
        assertEquals(listOf("alpha", "beta", "gamma", "delta"), rebuilt)
    }

    @Test
    fun `a single word lands on the honest mixed label`() {
        val single = cue.copy(text = "alpha", startMs = 0, endMs = 900)
        val outcome = SpeakerResplit.resplit(
            single,
            listOf(TimedToken("▁alpha", 0, 900)),
            listOf(
                DiarizedSegment(0f, 0.5f, 0, 0.9f),
                DiarizedSegment(0.5f, 0.9f, 1, 0.9f),
            ),
        )
        assertEquals(SpeakerResplit.Tier.MIXED_LABEL, outcome.tier)
        val mixed = outcome.cues.single()
        assertTrue(mixed.mixedSpeakers)
        assertNull(mixed.speaker)
        assertNull(mixed.speakerName)
    }

    @Test
    fun `token words disagreeing with the text degrade instead of splitting blind`() {
        // Three token groups for a four-word text: the counts disagree.
        val badTokens = fourWordTokens().drop(1)
        val outcome = SpeakerResplit.resplit(cue, badTokens, straddle)
        // Degrade lands on tier two (proportional), NOT a blind token split.
        assertEquals(SpeakerResplit.Tier.SILENCE_GAP, outcome.tier)
    }

    @Test
    fun `a short second voice is jitter, not a straddle`() {
        val jitter = listOf(
            DiarizedSegment(0f, 3.8f, 0, 0.9f),
            DiarizedSegment(3.8f, 4.0f, 1, 0.9f), // 200ms < the 300ms floor
        )
        val outcome = SpeakerResplit.resplit(cue, fourWordTokens(), jitter)
        assertNull(outcome.tier)
        // Unsplit, tokens consumed; no fallbackSpeaker passed, so the id
        // waits for the caller's label (same geometry, honest labeling).
        // TASK-928: the shipped cue keeps its real word timing even when it
        // was never straddling (the tokens are about to drop).
        assertEquals(
            listOf(cue.copy(
                tokens = emptyList(),
                speaker = null,
                words = listOf(
                    com.antivocale.app.transcription.TimedWord(0, 800),
                    com.antivocale.app.transcription.TimedWord(1000, 1800),
                    com.antivocale.app.transcription.TimedWord(2000, 2800),
                    com.antivocale.app.transcription.TimedWord(3000, 4000),
                ),
            )),
            outcome.cues,
        )
    }

    @Test
    fun `two sub-floor second-voice blips are jitter even when they sum past the floor`() {
        // TASK-1117: the straddle gate must test the overlap the boundary is
        // chosen from, the longest single one. Two 200ms blips sum to 400ms
        // but each sits under the 300ms jitter floor, so the cue is one
        // speaker's and ships whole, exactly like a single sub-floor blip.
        val blips = listOf(
            DiarizedSegment(0f, 0.5f, 0, 0.9f),
            DiarizedSegment(0.5f, 0.7f, 1, 0.9f), // 200ms blip
            DiarizedSegment(0.7f, 2.0f, 0, 0.9f),
            DiarizedSegment(2.0f, 2.2f, 1, 0.9f), // 200ms blip
            DiarizedSegment(2.2f, 4.0f, 0, 0.9f),
        )
        val outcome = SpeakerResplit.resplit(cue, fourWordTokens(), blips)
        assertNull(outcome.tier)
        val whole = outcome.cues.single()
        assertEquals("alpha beta gamma delta", whole.text)
        assertFalse(whole.mixedSpeakers)
        // No fallbackSpeaker passed: the id waits for the caller's label.
        assertNull(whole.speaker)
    }

    @Test
    fun `word-boundary halves slice the exact token spans`() {
        val outcome = SpeakerResplit.resplit(cue, fourWordTokens(), straddle)
        val (first, second) = outcome.cues
        // TASK-928: each half carries ITS OWN words, sliced from the input
        // spans (alpha 0..800; beta+gamma+delta 1000..4000).
        assertEquals(listOf(com.antivocale.app.transcription.TimedWord(0, 800)), first.words)
        assertEquals(
            listOf(
                com.antivocale.app.transcription.TimedWord(1000, 1800),
                com.antivocale.app.transcription.TimedWord(2000, 2800),
                com.antivocale.app.transcription.TimedWord(3000, 4000),
            ),
            second.words,
        )
    }

    @Test
    fun `proportional tier-two halves never persist word timing`() {
        val outcome = SpeakerResplit.resplit(cue, emptyList(), straddle)
        // TASK-928: a proportional estimate is not honest word timing.
        assertTrue(outcome.cues.all { it.words.isEmpty() })
    }

    @Test
    fun `a marker-less stream ships the flagged cue-envelope estimate`() {
        // Parakeet's BPE: tokens exist but carry no word-start marker, so
        // measured grouping fails; the unsplit cue leaves with flagged
        // estimated timing (timing only, the split decision untouched) and
        // no transient tokens.
        val subword = listOf(
            TimedToken("al", 0, 400),
            TimedToken("pha", 400, 800),
            TimedToken("bet", 800, 1400),
            TimedToken("a", 1400, 1800),
        )
        val jitter = listOf(
            DiarizedSegment(0f, 3.8f, 0, 0.9f),
            DiarizedSegment(3.8f, 4.0f, 1, 0.9f),
        )
        val outcome = SpeakerResplit.resplit(cue, subword, jitter)
        assertNull(outcome.tier)
        val shipped = outcome.cues.single()
        assertEquals(emptyList<TimedToken>(), shipped.tokens)
        assertTrue(shipped.wordsEstimated)
        assertEquals(
            listOf(
                com.antivocale.app.transcription.TimedWord(0, 1000),
                com.antivocale.app.transcription.TimedWord(1000, 2000),
                com.antivocale.app.transcription.TimedWord(2000, 3000),
                com.antivocale.app.transcription.TimedWord(3000, 4000),
            ),
            shipped.words,
        )
    }

    @Test
    fun `a surrounding overlap has no interior boundary, honest mix`() {
        val surrounding = listOf(DiarizedSegment(0f, 10f, 1, 0.9f))
        val outcome = SpeakerResplit.resplit(cue, fourWordTokens(), surrounding)
        // Single voice total: second voice IS the only voice; no votes pair
        // exists, so no action (the cue is one speaker's).
        assertNull(outcome.tier)
    }

    @Test
    fun `halves too short stay whole with the mixed label`() {
        // Boundary at 300ms with words at 0..300, 300..600, ... : any split
        // leaves a half under the 400ms floor when the cue itself is short.
        val short = TimedSegment(0, 700, "alpha beta", speaker = 0)
        val tokens = listOf(
            TimedToken("▁alpha", 0, 300),
            TimedToken("▁beta", 300, 700),
        )
        val outcome = SpeakerResplit.resplit(
            short, tokens,
            listOf(
                DiarizedSegment(0f, 0.3f, 0, 0.9f),
                DiarizedSegment(0.3f, 0.7f, 1, 0.9f),
            ),
        )
        assertEquals(SpeakerResplit.Tier.MIXED_LABEL, outcome.tier)
        assertTrue(outcome.cues.single().mixedSpeakers)
        assertFalse(outcome.cues.single().speakerName != null)
    }

    @Test
    fun `a resumed cue with persisted measured words splits on them`() {
        // TASK-1115: resume prefill restores words but never the transient
        // tokens, so a straddling cue must split on its persisted measured
        // spans instead of discarding them for a proportional fabrication.
        val prefilled = cue.copy(
            words = listOf(
                com.antivocale.app.transcription.TimedWord(0, 800),
                com.antivocale.app.transcription.TimedWord(1000, 1800),
                com.antivocale.app.transcription.TimedWord(2000, 2800),
                com.antivocale.app.transcription.TimedWord(3000, 4000),
            ),
        )
        val outcome = SpeakerResplit.resplit(prefilled, emptyList(), straddle)
        assertEquals(SpeakerResplit.Tier.WORD_BOUNDARY, outcome.tier)
        val (first, second) = outcome.cues
        // The halves slice the exact persisted spans; the split point is
        // the midpoint of a measured inter-word gap, so the timing is not
        // an estimate and may persist.
        assertEquals(listOf(com.antivocale.app.transcription.TimedWord(0, 800)), first.words)
        assertEquals(
            listOf(
                com.antivocale.app.transcription.TimedWord(1000, 1800),
                com.antivocale.app.transcription.TimedWord(2000, 2800),
                com.antivocale.app.transcription.TimedWord(3000, 4000),
            ),
            second.words,
        )
    }

    @Test
    fun `an estimated-word prefill never feeds the measured tier`() {
        // The estimate flag marks interpolated interiors: those words must
        // not back a measured split nor persist on the halves (the
        // TASK-928 estimate-never-persists rule), so the straddle stays on
        // the proportional tier.
        val estimated = cue.copy(
            words = listOf(
                com.antivocale.app.transcription.TimedWord(0, 1000),
                com.antivocale.app.transcription.TimedWord(1000, 2000),
                com.antivocale.app.transcription.TimedWord(2000, 3000),
                com.antivocale.app.transcription.TimedWord(3000, 4000),
            ),
            wordsEstimated = true,
        )
        val outcome = SpeakerResplit.resplit(estimated, emptyList(), straddle)
        assertEquals(SpeakerResplit.Tier.SILENCE_GAP, outcome.tier)
        assertTrue(outcome.cues.all { it.words.isEmpty() })
    }

    @Test
    fun `a count-mismatched measured prefill falls to the proportional tier`() {
        // The collapse-drift shape: the cue text lost a word after the words
        // were persisted, so the counts no longer index-align and the size
        // gate refuses the measured tier (the same count check the token
        // derivation enforces). The straddle degrades to proportional
        // timing: wordless halves, never a split on misaligned words.
        val drifted = cue.copy(
            text = "alpha beta gamma",
            words = listOf(
                com.antivocale.app.transcription.TimedWord(0, 800),
                com.antivocale.app.transcription.TimedWord(1000, 1800),
                com.antivocale.app.transcription.TimedWord(2000, 2800),
                com.antivocale.app.transcription.TimedWord(3000, 4000),
            ),
        )
        val outcome = SpeakerResplit.resplit(drifted, emptyList(), straddle)
        assertEquals(SpeakerResplit.Tier.SILENCE_GAP, outcome.tier)
        assertEquals(2, outcome.cues.size)
        assertTrue(outcome.cues.all { it.words.isEmpty() })
    }

    @Test
    fun `sparse measured words degrade to the mixed label without trying proportional`() {
        // All four words sit in the first 600ms: every measured split leaves
        // a half under the 400ms floor, so the measured tier fails its
        // viability gate and the chain must stop at the honest mix, NOT
        // retry with proportional timing: an even spread over 0..2000ms
        // WOULD split at the 1000ms boundary (the word-2 gap), so MIXED
        // here proves the measured spans were tried and rejected, the same
        // no-fallthrough the token path pins.
        val sparse = TimedSegment(
            startMs = 0, endMs = 2000,
            text = "alpha beta gamma delta",
            words = listOf(
                com.antivocale.app.transcription.TimedWord(0, 150),
                com.antivocale.app.transcription.TimedWord(150, 300),
                com.antivocale.app.transcription.TimedWord(300, 450),
                com.antivocale.app.transcription.TimedWord(450, 600),
            ),
        )
        val lateStraddle = listOf(
            DiarizedSegment(0f, 1.0f, 0, 0.9f),
            DiarizedSegment(1.0f, 2.0f, 1, 0.9f),
        )
        val outcome = SpeakerResplit.resplit(sparse, emptyList(), lateStraddle)
        assertEquals(SpeakerResplit.Tier.MIXED_LABEL, outcome.tier)
        assertTrue(outcome.cues.single().mixedSpeakers)
    }

    @Test
    fun `a split half that is mostly an unlabeled voice carries no speaker`() {
        // TASK-1060.9: A 0-0.5 s, unknown 0.5-3.5 s, B 3.5-4 s. The labeler
        // gives the cue no speaker; the straddle still splits at the B turn,
        // and the first half (0.5 s of A, 2.5 s unknown) must not become A.
        val segments = listOf(
            DiarizedSegment(0f, 0.5f, 0, null),
            DiarizedSegment(3.5f, 4.0f, 1, null),
        )
        val unknown = listOf(TimeSpan(0.5, 3.5))
        val plain = TimedSegment(startMs = 0, endMs = 4000, text = "alpha beta gamma delta")
        val outcome = SpeakerResplit.resplit(plain, emptyList(), segments, null, unknown)

        assertEquals(SpeakerResplit.Tier.SILENCE_GAP, outcome.tier)
        assertEquals(listOf("alpha beta gamma", "delta"), outcome.cues.map { it.text })
        assertNull(outcome.cues[0].speaker)
        assertEquals(1, outcome.cues[1].speaker)
    }

    @Test
    fun `speakerless halves refuse the split and ship the honest mix`() {
        // Review (TASK-1117): each half is mostly unlabeled voice, so both
        // halves re-vote null; two speakerless fragments separate nothing,
        // the same bail the same-voice case takes, and the cue stays whole
        // under the mixed flag.
        val segments = listOf(
            DiarizedSegment(0f, 0.4f, 0, 0.9f),
            DiarizedSegment(3.6f, 4.0f, 1, 0.9f),
        )
        val unknown = listOf(TimeSpan(0.4, 3.6))
        val outcome = SpeakerResplit.resplit(cue, fourWordTokens(), segments, null, unknown)
        assertEquals(SpeakerResplit.Tier.MIXED_LABEL, outcome.tier)
        val whole = outcome.cues.single()
        assertEquals("alpha beta gamma delta", whole.text)
        assertTrue(whole.mixedSpeakers)
        assertNull(whole.speaker)
    }

    @Test
    fun `touching second-voice pieces across a window seam pass the straddle gate`() {
        // Review (TASK-1117): one 400ms interjection can arrive as two
        // touching 200ms pieces when a diarizer window boundary cuts it.
        // Merged first, the gate measures the interjection (above the
        // floor), not the seam (each piece under it): the straddle splits
        // instead of reading as jitter.
        val seam = listOf(
            DiarizedSegment(0f, 0.5f, 0, 0.9f),
            DiarizedSegment(0.5f, 0.7f, 1, 0.9f),
            DiarizedSegment(0.7f, 0.9f, 1, 0.9f),
            DiarizedSegment(0.9f, 1.0f, 0, 0.9f),
        )
        val short = TimedSegment(0, 1000, "alpha beta", speaker = 0)
        val tokens = listOf(
            TimedToken("▁alpha", 0, 400),
            TimedToken("▁beta", 450, 1000),
        )
        val outcome = SpeakerResplit.resplit(short, tokens, seam)
        assertEquals(SpeakerResplit.Tier.WORD_BOUNDARY, outcome.tier)
        assertEquals(listOf("alpha", "beta"), outcome.cues.map { it.text })
        assertEquals(0, outcome.cues[0].speaker)
        assertEquals(1, outcome.cues[1].speaker)
    }

    @Test
    fun `a minority opening and closing the cue stays whole and mixed`() {
        // Review (TASK-1117): the second voice brackets the cue (opens and
        // closes it) while the majority holds the middle; every split half
        // re-votes to the majority, so the split separates nothing and the
        // honest mix ships the whole text under the flag.
        val bracket = listOf(
            DiarizedSegment(0f, 0.35f, 1, 0.9f),
            DiarizedSegment(0.35f, 3.65f, 0, 0.9f),
            DiarizedSegment(3.65f, 4.0f, 1, 0.9f),
        )
        val outcome = SpeakerResplit.resplit(cue, fourWordTokens(), bracket)
        assertEquals(SpeakerResplit.Tier.MIXED_LABEL, outcome.tier)
        val whole = outcome.cues.single()
        assertEquals("alpha beta gamma delta", whole.text)
        assertTrue(whole.mixedSpeakers)
        assertNull(whole.speaker)
    }
}
