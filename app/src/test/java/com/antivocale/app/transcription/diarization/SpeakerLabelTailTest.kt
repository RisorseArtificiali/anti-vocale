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

    /** Speaker 0 turns into speaker 1 at 1.2s: a real straddle, both >= 300ms. */
    private val straddle = listOf(
        DiarizedSegment(0f, 1.2f, 0, 0.9f),
        DiarizedSegment(1.2f, 4f, 1, 0.9f),
    )

    @Test
    fun `a prefilled straddling cue keeps measured word timing on both halves`() {
        // TASK-1115: the resume shape through the full tail. A cue with
        // persisted measured words that straddles two speakers must split
        // ON those words, not on a proportional fabrication that ships
        // wordless halves and discards timing strictly better than itself.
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
            transcription, straddle, mapOf(0 to "Ann", 1 to "Bob"))

        assertEquals(2, labeled.segments.size)
        val (first, second) = labeled.segments
        assertEquals("alpha", first.text)
        assertEquals("beta gamma delta", second.text)
        // Each half carries its own re-voted voice around the 1.2s takeover.
        assertEquals(0, first.speaker)
        assertEquals(1, second.speaker)
        assertEquals(listOf(TimedWord(0, 800)), first.words)
        assertEquals(persistedWords.drop(1), second.words)
        assertFalse(first.wordsEstimated)
        assertFalse(second.wordsEstimated)
    }

    @Test
    fun `an estimated-words prefill straddling cue still ships wordless halves`() {
        // The estimate flag marks interpolated interiors: those words must
        // never be re-shipped as measured (TASK-1115), so the straddling
        // cue keeps today's proportional split whose halves carry no words.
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
            transcription, straddle, mapOf(0 to "Ann", 1 to "Bob"))

        assertEquals(2, labeled.segments.size)
        assertTrue(labeled.segments.all { it.words.isEmpty() })
    }
}
