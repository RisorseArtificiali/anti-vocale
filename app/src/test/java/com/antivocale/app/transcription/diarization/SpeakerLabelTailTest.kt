package com.antivocale.app.transcription.diarization

import com.antivocale.app.transcription.TimedSegment
import com.antivocale.app.transcription.TimedWord
import com.antivocale.app.transcription.TranscriptionResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1113: the labeling tail's contract with cues that already carry
 * persisted word timing. Checkpoints serialize [TimedSegment.words] but
 * never the transient tokens, so the two resume shapes (the live-resume
 * prefill and the completing-session rebuild, TranscriptionOrchestrator's
 * only two withSpeakerLabels feeders) hand the tail words-carrying cues with an
 * EMPTY token list: those cues left the last pass already labeled, and the
 * tail must ship them with their timing intact, not as fresh untimed cues.
 */
class SpeakerLabelTailTest {

    /** Words for "alpha beta gamma delta" as a checkpoint would restore them. */
    private val persistedWords = listOf(
        TimedWord(0, 800),
        TimedWord(1000, 1800),
        TimedWord(2000, 2800),
        TimedWord(3000, 4000),
    )

    private val oneVoice = listOf(DiarizedSegment(0f, 4f, 1, 0.9f))

    @Test
    fun `a prefilled cue keeps its persisted measured words through the tail`() {
        val prefilled = TimedSegment(
            startMs = 0, endMs = 4000,
            text = "alpha beta gamma delta",
            // tokens stay empty: they are never serialized (resume prefill).
            words = persistedWords,
        )
        val transcription = TranscriptionResult(
            text = "alpha beta gamma delta",
            segments = listOf(prefilled),
        )

        val labeled = SpeakerLabelTail.withSpeakerLabels(
            transcription, oneVoice, mapOf(1 to "Bob"))

        val shipped = labeled.segments.single()
        assertEquals(persistedWords, shipped.words)
        assertFalse(shipped.wordsEstimated)
    }

    @Test
    fun `a prefilled cue keeps its estimated-words flag through the tail`() {
        val prefilled = TimedSegment(
            startMs = 0, endMs = 4000,
            text = "alpha beta gamma delta",
            words = persistedWords,
            wordsEstimated = true,
        )
        val transcription = TranscriptionResult(
            text = "alpha beta gamma delta",
            segments = listOf(prefilled),
        )

        val labeled = SpeakerLabelTail.withSpeakerLabels(
            transcription, oneVoice, mapOf(1 to "Bob"))

        val shipped = labeled.segments.single()
        assertTrue(shipped.wordsEstimated)
        assertEquals(persistedWords, shipped.words)
    }
}
