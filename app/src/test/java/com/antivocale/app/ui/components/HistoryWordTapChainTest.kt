package com.antivocale.app.ui.components

import com.antivocale.app.data.local.TimedSegmentsConverter
import com.antivocale.app.transcription.TimedSegment
import com.antivocale.app.transcription.TimedWord
import com.antivocale.app.util.SubtitleFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * wordtap-probe-9-turbo device pin (TASK-928/939 maintainer trial): the row
 * whose taps fired one word off. The exact result text and persisted cue
 * (estimate words on the constant 304ms grid, cue text = result text) run
 * through the same mapping the History tab uses: parse cues, align the
 * displayed text, flatMap word starts, build the tap geometry. The contract
 * under test: the character offset of word N resolves to word N's OWN start.
 */
class HistoryWordTapChainTest {

    private val resultText =
        "Questa è una prova del tocco sulla parola, tocca la parola donine per riascoltare questo punto"

    // The persisted segments JSON of the probe row; the words grid is the
    // cue-envelope estimate (1199..6077 spread over 16 words, step 304).
    private val rowJson =
        """[{"startMs":1199,"endMs":6077,""" +
            """"text":"Questa è una prova del tocco sulla parola, tocca la parola donine per riascoltare questo punto",""" +
            """"words":[1199,1503,1503,1807,1807,2111,2111,2415,2415,2719,2719,3023,3023,3327,3327,3631,""" +
            """3631,3935,3935,4239,4239,4543,4543,4847,4847,5151,5151,5455,5455,5759,5759,6077],""" +
            """"wordsEstimated":true}]"""

    @Test
    fun `every displayed word taps its own start on the probe-9 estimate row`() {
        val cues = TimedSegmentsConverter.fromJson(rowJson)
        assertEquals(1, cues.size)
        val aligned = SubtitleFormatter.alignPolishedText(resultText, cues)
        assertNotNull("count and letters alignment hold on the device row", aligned)
        val starts = aligned!!.flatMap { cue -> cue.words.map { it.startMs } }
        val taps = TranscriptWordTaps.of(resultText, starts)

        val words = resultText.split(Regex("\\s+")).filter { it.isNotBlank() }
        assertEquals("estimate words back every displayed word", words.size, starts.size)
        var offset = 0
        for (i in words.indices) {
            while (offset < resultText.length && resultText[offset].isWhitespace()) offset++
            val wordStart = words[i][0]
            val wordEnd = offset + words[i].length - 1
            assertEquals("word $i '${words[i]}' taps its own start",
                starts[i], taps!!.startMsAt(offset))
            assertEquals("word $i '${words[i]}' taps its own start at its last char",
                starts[i], taps!!.startMsAt(wordEnd))
            offset += words[i].length
        }
    }

    @Test
    fun `every displayed word taps its own start on the measured probe row`() {
        // The row the same decode persists after the separator-boundary fix
        // (wordtap-probe-11's Nemotron stream measures 16 groups): real word
        // spans replace the estimate grid, so the tap contract holds on
        // measured boundaries with no flag.
        val measured = listOf(
            TimedWord(1199, 1359), TimedWord(1359, 1439), TimedWord(1439, 1519),
            TimedWord(1519, 1759), TimedWord(1759, 2079), TimedWord(2079, 2479),
            TimedWord(2479, 2639), TimedWord(2639, 3439), TimedWord(3439, 3679),
            TimedWord(3679, 3759), TimedWord(3759, 4159), TimedWord(4159, 4639),
            TimedWord(4639, 4719), TimedWord(4719, 5599), TimedWord(5599, 5759),
            TimedWord(5759, 6239),
        )
        val cues = listOf(TimedSegment(1199, 6239, resultText, words = measured))
        val aligned = SubtitleFormatter.alignPolishedText(resultText, cues)
        assertNotNull("count and letters alignment hold on the measured row", aligned)
        val starts = aligned!!.flatMap { cue -> cue.words.map { it.startMs } }
        val taps = TranscriptWordTaps.of(resultText, starts)
        val words = resultText.split(Regex("\\s+")).filter { it.isNotBlank() }
        assertEquals("measured words back every displayed word", words.size, starts.size)
        var offset = 0
        for (i in words.indices) {
            while (offset < resultText.length && resultText[offset].isWhitespace()) offset++
            val wordEnd = offset + words[i].length - 1
            assertEquals("word $i '${words[i]}' taps its own start",
                starts[i], taps!!.startMsAt(offset))
            assertEquals("word $i '${words[i]}' taps its own start at its last char",
                starts[i], taps!!.startMsAt(wordEnd))
            offset += words[i].length
        }
    }

    // TASK-1079: the diarized chain. The History tab shows the annotated
    // rendering; its SPEAKER/UNKNOWN prefixes used to break the plain
    // word-count alignment, leaving diarized rows read-only.
    @Test
    fun `every word and prefix of the annotated rendering taps its start on a diarized row`() {
        val cues = listOf(
            TimedSegment(0, 6_000, "prima frase lunga", speaker = 0, words = listOf(
                TimedWord(100, 200), TimedWord(300, 400), TimedWord(500, 600))),
            TimedSegment(6_000, 12_000, "poi tocca qui", speaker = null, words = listOf(
                TimedWord(6_100, 6_200), TimedWord(6_300, 6_400), TimedWord(6_500, 6_600))),
            TimedSegment(12_000, 18_000, "e la voce torna", speaker = 1, words = listOf(
                TimedWord(12_100, 12_200), TimedWord(12_300, 12_400), TimedWord(12_500, 12_600), TimedWord(12_700, 12_800))),
        )
        val stored = cues.joinToString(" ") { it.text } // the un-polished shape a run stores
        val annotated = SubtitleFormatter.annotatedWithTaps(stored, cues)
        assertNotNull("the diarized row gains taps", annotated)
        val rendered = annotated!!.text
        assertEquals("SPEAKER 1: prima frase lunga\nUNKNOWN SPEAKER: poi tocca qui\nSPEAKER 2: e la voce torna", rendered)
        assertEquals("the rendering is what the History tab displays",
            SubtitleFormatter.nullableAnnotated(stored, cues), rendered)
        val taps = TranscriptWordTaps.of(rendered, annotated.startsMs)
        // word tokens tap their own start...
        assertEquals(300L, taps!!.startMsAt(rendered.indexOf("frase")))
        assertEquals(6_500L, taps.startMsAt(rendered.indexOf("qui")))
        assertEquals(12_500L, taps.startMsAt(rendered.indexOf("voce")))
        // ...and prefix tokens seek the turn's first word.
        assertEquals(100L, taps.startMsAt(rendered.indexOf("SPEAKER 1")))
        assertEquals(6_100L, taps.startMsAt(rendered.indexOf("UNKNOWN")))
        assertEquals(12_100L, taps.startMsAt(rendered.indexOf("SPEAKER 2")))
    }

    @Test
    fun `a re-split half without measured words taps on the envelope estimate`() {
        // SpeakerResplit's SILENCE_GAP halves never persist word timing (WORD_BOUNDARY halves carry sliced measured spans since TASK-1115); the tap surface
        // estimates them like it does wordsEstimated rows.
        val cues = listOf(
            TimedSegment(0, 6_000, "prima frase", speaker = 0, words = listOf(
                TimedWord(100, 200), TimedWord(300, 400))),
            TimedSegment(6_000, 18_000, "seconda meta senza tempi", speaker = 1, words = emptyList()),
        )
        val stored = cues.joinToString(" ") { it.text }
        val annotated = SubtitleFormatter.annotatedWithTaps(stored, cues)
        val taps = TranscriptWordTaps.of(annotated!!.text, annotated.startsMs)
        // The half's 4 words spread evenly over 12s: "tempi", the fourth,
        // starts at 6000 + 3*3000.
        assertEquals(15_000L, taps!!.startMsAt(annotated.text.indexOf("tempi")))
    }

    @Test
    fun `a blank cue does not kill the row's word taps`() {
        // TASK-1065's empty-chunk rows: the blank cue renders no tokens, so
        // the positional pairing survives it (the History gate must not
        // demand word timing of a cue that contributes none).
        val cues = listOf(
            TimedSegment(0, 30_000, "", speaker = null, words = emptyList()),
            TimedSegment(30_000, 36_000, "prima frase", speaker = 0, words = listOf(
                TimedWord(30_100, 30_200), TimedWord(30_300, 30_400))),
        )
        val stored = cues.joinToString(" ") { it.text }.trim()
        val annotated = SubtitleFormatter.annotatedWithTaps(stored, cues)
        assertNotNull("the row with a blank chunk gains taps", annotated)
        val taps = TranscriptWordTaps.of(annotated!!.text, annotated.startsMs)
        assertEquals(30_300L, taps!!.startMsAt(annotated.text.indexOf("frase")))
    }

    @Test
    fun `the probe-5 capitalization polish does not shift the mapping`() {
        // The same row shape where the polish pass changed case only
        // ("donine" -> "Donine"): alignment re-texts the cue, timing rides.
        val polished = resultText.replace("donine", "Donine")
        val cues = TimedSegmentsConverter.fromJson(rowJson)
        val aligned = SubtitleFormatter.alignPolishedText(polished, cues)
        assertNotNull("a case-only polish still aligns", aligned)
        val starts = aligned!!.flatMap { cue -> cue.words.map { it.startMs } }
        val taps = TranscriptWordTaps.of(polished, starts)
        assertNotNull(taps)
        assertEquals(starts[11], taps!!.startMsAt(polished.indexOf("Donine")))
    }
}
