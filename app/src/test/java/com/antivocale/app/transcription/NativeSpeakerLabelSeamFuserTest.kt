package com.antivocale.app.transcription

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * TASK-873: the seam-fusion rule pins, on literal "Speaker N:" text across
 * synthetic chunk joins. The rule's contract: within a chunk same-number
 * labels merge to one global slot, a seam-continuing first label keeps the
 * established numbering, a restart allocates fresh global slots in
 * first-appearance order, a single chunk's text is unchanged, and a resumed
 * stint rebuilt from fused prefix rows makes the same seam decisions the
 * uninterrupted run made (the rank-rule reconstruction).
 */
class NativeSpeakerLabelSeamFuserTest {

    @Test
    fun `a single chunk's labels merge and its text is unchanged`() {
        // First labeled chunk of a run: the mapping allocates 1..k in
        // first-appearance order, so the producer's own numbering survives
        // byte-identical; the repeated local 1 maps to the same slot.
        val fuser = NativeSpeakerLabelSeamFuser()
        assertEquals(
            "Speaker 1: hello\nSpeaker 2: hi\nSpeaker 1: again",
            fuser.fuseChunk("Speaker 1: hello\nSpeaker 2: hi\nSpeaker 1: again"))
    }

    @Test
    fun `a seam restart allocates fresh global slots in first-appearance order`() {
        val fuser = NativeSpeakerLabelSeamFuser()
        fuser.fuseChunk("Speaker 1: a\nSpeaker 2: b")
        // The next chunk restarts at "Speaker 1" (a fresh Conversation per
        // transcribeAudio call): the number drops back, both its labels get
        // fresh slots past the current maximum.
        assertEquals(
            "Speaker 3: c\nSpeaker 4: d",
            fuser.fuseChunk("Speaker 1: c\nSpeaker 2: d"))
    }

    @Test
    fun `a seam continuation keeps the global numbering`() {
        val fuser = NativeSpeakerLabelSeamFuser()
        fuser.fuseChunk("Speaker 1: a\nSpeaker 2: b")
        // First label continues the previous chunk's numbering (both chunks
        // end on Speaker 2): the mapping is inherited, nothing renumbers.
        assertEquals(
            "Speaker 2: c\nSpeaker 1: d",
            fuser.fuseChunk("Speaker 2: c\nSpeaker 1: d"))
    }

    @Test
    fun `the monologue seam keeps one slot across chunks`() {
        val fuser = NativeSpeakerLabelSeamFuser()
        fuser.fuseChunk("Speaker 1: a")
        // Both chunks start and end on Speaker 1: continuation, one slot.
        assertEquals(
            "Speaker 1: a Speaker 1: b",
            "Speaker 1: a " + fuser.fuseChunk("Speaker 1: b"))
    }

    @Test
    fun `a repeated restart keeps the mapping so a steady conversation keeps one cast`() {
        // Code review 2026-12-07: the uniform-restart guard. A two-person
        // conversation restarting every chunk would otherwise double the
        // cast at every seam (a 30-minute note = about 120 "speakers").
        // The FIRST restart still allocates fresh globals (streaming
        // cannot flip what already landed), the SECOND identical restart
        // locks the mapping, and every later chunk reads the same cast.
        val fuser = NativeSpeakerLabelSeamFuser()
        fuser.fuseChunk("Speaker 1: a\nSpeaker 2: b")
        assertEquals(
            "Speaker 3: c\nSpeaker 4: d",
            fuser.fuseChunk("Speaker 1: c\nSpeaker 2: d"))
        assertEquals(
            "Speaker 3: e\nSpeaker 4: f\nSpeaker 3: g",
            fuser.fuseChunk("Speaker 1: e\nSpeaker 2: f\nSpeaker 1: g"))
        assertEquals(
            "Speaker 3: h\nSpeaker 4: i",
            fuser.fuseChunk("Speaker 1: h\nSpeaker 2: i"))
    }

    @Test
    fun `a mid-sentence quoted label is never rewritten`() {
        // Code review 2026-12-07: the pattern is line-anchored, so transcript
        // CONTENT that merely quotes a label mid-sentence survives even on a
        // restart seam that allocates fresh slots for the real labels. The
        // chunk must genuinely RESTART (end on Speaker 2) so the real label
        // takes a fresh global; a monologue continuation would keep 1.
        val fuser = NativeSpeakerLabelSeamFuser()
        fuser.fuseChunk("Speaker 1: a\nSpeaker 2: b")
        assertEquals(
            "Speaker 3: he said write Speaker 1: to begin",
            fuser.fuseChunk("Speaker 1: he said write Speaker 1: to begin"))
    }

    @Test
    fun `a chunk without labels passes through and leaves the state untouched`() {
        val fuser = NativeSpeakerLabelSeamFuser()
        fuser.fuseChunk("Speaker 1: a\nSpeaker 2: b")
        assertEquals("plain text, no labels", fuser.fuseChunk("plain text, no labels"))
        // The seam decision still compares against the last LABELED chunk,
        // so the label-less stretch does not swallow the restart signal.
        assertEquals("Speaker 3: c", fuser.fuseChunk("Speaker 1: c"))
    }

    @Test
    fun `a resumed stint over a multi-speaker prefix restarts like the uninterrupted run`() {
        // The prefix one multi-speaker chunk fused: the last label was local
        // Speaker 2, so the next chunk's fresh "Speaker 1" drops back.
        val fuser = NativeSpeakerLabelSeamFuser()
        fuser.advanceFromFused("Speaker 1: a\nSpeaker 2: b")
        assertEquals("Speaker 3: c", fuser.fuseChunk("Speaker 1: c"))
    }

    @Test
    fun `a resumed stint over a fused monologue restart keeps the reconstructed slot`() {
        // The uninterrupted shape: chunk 1 two speakers, chunk 2 a monologue
        // restart (fused to global Speaker 3), chunk 3 continues it. The
        // prefix rows are the FUSED forms; the rank rule must reconstruct
        // lastLocal=1 and the {1 -> 3} mapping, or a resumed run would
        // fragment the monologue into a fourth speaker.
        val uninterrupted = NativeSpeakerLabelSeamFuser()
        uninterrupted.fuseChunk("Speaker 1: a\nSpeaker 2: b")
        uninterrupted.fuseChunk("Speaker 1: c")
        val resumed = NativeSpeakerLabelSeamFuser()
        resumed.advanceFromFused("Speaker 1: a\nSpeaker 2: b")
        resumed.advanceFromFused("Speaker 3: c")
        assertEquals(
            uninterrupted.fuseChunk("Speaker 1: d"),
            resumed.fuseChunk("Speaker 1: d"))
        assertEquals("Speaker 3: d", resumed.fuseChunk("Speaker 1: d"))
    }

    @Test
    fun `the pass matches the producer's literal label case only`() {
        // The uppercase "SPEAKER N:" form is the app's OWN post-pass label
        // format (SubtitleExtractor.SPEAKER_PREFIX_PATTERN); the fusion is
        // the VibeVoice producer's literal and deliberately never touches it.
        val fuser = NativeSpeakerLabelSeamFuser()
        val ownLabelForm = "SPEAKER 1: not the model's literal"
        assertEquals(ownLabelForm, fuser.fuseChunk(ownLabelForm))
    }
}
