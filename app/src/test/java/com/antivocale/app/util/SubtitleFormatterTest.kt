package com.antivocale.app.util

import com.antivocale.app.transcription.TimedSegment
import com.antivocale.app.transcription.TimedWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleFormatterTest {

    private val WHITESPACE = Regex("\\s+")

    private val twoCues = listOf(
        TimedSegment(startMs = 0, endMs = 4_000, text = "prima frase"),
        TimedSegment(startMs = 61_500, endMs = 3_661_230, text = "seconda frase"),
    )

    @Test
    fun srt_cueSyntaxExact() {
        val expected = "1\n00:00:00,000 --> 00:00:04,000\nprima frase\n\n" +
            "2\n00:01:01,500 --> 01:01:01,230\nseconda frase\n"
        assertEquals(expected, SubtitleFormatter.srt(twoCues))
    }

    @Test
    fun vtt_headerAndSyntaxExact() {
        val expected = "WEBVTT\n\n" +
            "00:00:00.000 --> 00:00:04.000\nprima frase\n\n" +
            "00:01:01.500 --> 01:01:01.230\nseconda frase\n"
        assertEquals(expected, SubtitleFormatter.vtt(twoCues))
    }

    @Test
    fun timedTxt_shortClock() {
        val expected = "0:00-0:04 prima frase\n1:01-1:01:01 seconda frase"
        assertEquals(expected, SubtitleFormatter.timedTxt(twoCues))
    }

    @Test
    fun emptyList_rendersEmpty() {
        assertEquals("", SubtitleFormatter.srt(emptyList()))
        assertEquals("WEBVTT\n\n", SubtitleFormatter.vtt(emptyList()))
        assertEquals("", SubtitleFormatter.timedTxt(emptyList()))
    }

    @Test
    fun singleSegment_rendersSingleCue() {
        val srt = SubtitleFormatter.srt(listOf(TimedSegment(1_000, 2_000, "uno")))
        assertEquals("1\n00:00:01,000 --> 00:00:02,000\nuno\n", srt)
    }

    @Test
    fun msEdges_zeroAndSubSecondEnd() {
        val srt = SubtitleFormatter.srt(listOf(TimedSegment(0, 999, "x")))
        assertEquals("1\n00:00:00,000 --> 00:00:00,999\nx\n", srt)
    }

    /** TASK-928: one word timed cue plus one untimed one (the mixed-row case). */
    private val wordTimedCues = listOf(
        TimedSegment(
            startMs = 0, endMs = 4_000, text = "prima frase",
            words = listOf(
                com.antivocale.app.transcription.TimedWord(0, 2_450),
                com.antivocale.app.transcription.TimedWord(2_500, 3_900),
            ),
        ),
        TimedSegment(startMs = 4_000, endMs = 6_000, text = "senza tempi"),
    )

    @Test
    fun srtWordTimed_sentenceCuesCarryKaraokeTags() {
        // TASK-928: sentence cue shape unchanged (number, timecode); the text
        // line carries a SubStation karaoke tag per word (centiseconds).
        val expected = "1\n00:00:00,000 --> 00:00:04,000\n" +
            "{\\k245}prima {\\k140}frase\n\n" +
            "2\n00:00:04,000 --> 00:00:06,000\nsenza tempi\n"
        assertEquals(expected, SubtitleFormatter.srtWordTimed(wordTimedCues))
    }

    @Test
    fun srtWordTimed_wordCountMismatch_keepsPlainCueText() {
        val mismatched = listOf(
            TimedSegment(0, 1_000, "due parole qui",
                words = listOf(com.antivocale.app.transcription.TimedWord(0, 1_000))),
        )
        val srt = SubtitleFormatter.srtWordTimed(mismatched)
        assertTrue("untimed cue stays plain", srt.contains("\ndue parole qui\n"))
    }

    @Test
    fun srtWordTimed_estimatedWords_keepPlainCueText() {
        // TASK-928 round 2: the cue-envelope estimate has no marker in an
        // interchange file, so its per-word claims would read as measured.
        // Only measured word timing exports karaoke tags.
        val estimated = listOf(
            TimedSegment(
                startMs = 0, endMs = 2_000, text = "prima seconda",
                words = listOf(
                    com.antivocale.app.transcription.TimedWord(0, 1_000),
                    com.antivocale.app.transcription.TimedWord(1_000, 2_000),
                ),
                wordsEstimated = true,
            ),
        )
        val srt = SubtitleFormatter.srtWordTimed(estimated)
        assertTrue("estimated cue stays plain", srt.contains("\nprima seconda\n"))
        assertTrue("no karaoke tags ship", !srt.contains("{\\k"))
    }

    @Test
    fun resolveExport_srtWordTimes_throughTheFailSafeGate() {
        val decision = SubtitleFormatter.resolveExport(
            SubtitleFormatter.Format.SRT_WORD, "plain", wordTimedCues, failedChunkCount = 0)
        assertEquals(SubtitleFormatter.Format.SRT_WORD, decision.format)
        assertTrue("karaoke tags survive the gate", decision.content.contains("{\\k245}prima"))
        // No cues at all: the timed format degrades to plain txt like its siblings.
        val degraded = SubtitleFormatter.resolveExport(
            SubtitleFormatter.Format.SRT_WORD, "plain", emptyList(), failedChunkCount = 0)
        assertEquals(SubtitleFormatter.Format.TXT, degraded.format)
        assertEquals("plain", degraded.content)
    }

    @Test
    fun resolveExport_txtDefault_neverTouchesContent() {
        val decision = SubtitleFormatter.resolveExport(
            SubtitleFormatter.Format.TXT, "plain text", twoCues, failedChunkCount = 0)
        assertEquals(SubtitleFormatter.Format.TXT, decision.format)
        assertEquals("plain text", decision.content)
    }

    @Test
    fun resolveExport_timedFormatWithoutSegments_fallsBackToTxt() {
        val decision = SubtitleFormatter.resolveExport(
            SubtitleFormatter.Format.SRT, "plain text", emptyList(), failedChunkCount = 0)
        assertEquals(SubtitleFormatter.Format.TXT, decision.format)
        assertEquals("plain text", decision.content)
    }

    @Test
    fun resolveExport_failedChunks_fallBackToTxtWithNote() {
        val decision = SubtitleFormatter.resolveExport(
            SubtitleFormatter.Format.VTT, "partial text", twoCues, failedChunkCount = 3)
        assertEquals(SubtitleFormatter.Format.TXT, decision.format)
        assertEquals("partial text\n[3 chunks failed; timestamps omitted]", decision.content)
    }

    @Test
    fun resolveExport_validTimedRequest_usesSelectedFormat() {
        val decision = SubtitleFormatter.resolveExport(
            SubtitleFormatter.Format.TXT_TIMED, "ignored", twoCues, failedChunkCount = 0)
        assertEquals(SubtitleFormatter.Format.TXT_TIMED, decision.format)
        assertEquals(SubtitleFormatter.timedTxt(twoCues), decision.content)
    }

    @Test
    fun fromStored_unknownValue_fallsBackToTxt() {
        assertEquals(SubtitleFormatter.Format.TXT, SubtitleFormatter.Format.fromStored(null))
        assertEquals(SubtitleFormatter.Format.TXT, SubtitleFormatter.Format.fromStored("NOPE"))
        assertEquals(SubtitleFormatter.Format.VTT, SubtitleFormatter.Format.fromStored("VTT"))
    }

    // GH #83: the in-app display text uses the export turn convention.
    // TASK-670: labeledCue (defined at the bottom) grew the optional
    // speakerName; every pre-existing call site compiles unchanged.

    @Test
    fun speakerAnnotated_prefixesTurnStartsAndSkipsContinuations() {
        val annotated = SubtitleFormatter.speakerAnnotated(
            listOf(
                labeledCue(0, 0, "Ciao."),
                labeledCue(4_000, 0, "Come va?"),
                labeledCue(9_000, 1, "Bene, tu?"),
                labeledCue(13_000, null, "..."),
                labeledCue(17_000, 0, "A dopo."),
            ))
        assertEquals("SPEAKER 1: Ciao.\nCome va?\nSPEAKER 2: Bene, tu?\nUNKNOWN SPEAKER: ...\nSPEAKER 1: A dopo.", annotated)
    }

    @Test
    fun unlabeledRunAfterALabeledTurn_opensOneUnknownTurnOnEverySurface() {
        // TASK-1067: an unknown vote and a mixed cue in a row are ONE
        // unattributed turn; the speaker after it re-prefixes.
        val cues = listOf(
            labeledCue(0, 0, "uno"),
            labeledCue(4_000, null, "due"),
            TimedSegment(8_000, 11_000, "tre", speaker = null, mixedSpeakers = true),
            labeledCue(12_000, 0, "quattro"),
        )
        assertEquals("SPEAKER 1: uno\nUNKNOWN SPEAKER: due\ntre\nSPEAKER 1: quattro",
            SubtitleFormatter.speakerAnnotated(cues))
        assertTrue(SubtitleFormatter.srt(cues).contains("UNKNOWN SPEAKER: due\n"))
        assertTrue(SubtitleFormatter.vtt(cues).contains("UNKNOWN SPEAKER: due\n"))
        assertTrue(SubtitleFormatter.timedTxt(cues).contains("UNKNOWN SPEAKER: due\n"))
    }

    // TASK-1079: the annotated rendering paired with its tappable spans.

    private fun wordsCue(startMs: Long, speaker: Int?, text: String, firstWordStart: Long) =
        labeledCue(startMs, speaker, text).copy(
            words = text.split(WHITESPACE).filter { it.isNotBlank() }
                .mapIndexed { i, _ -> TimedWord(firstWordStart + i * 100L, firstWordStart + i * 100L + 90L) })

    @Test
    fun speakerAnnotatedWithTaps_carriesAStartForEveryRenderedToken() {
        val cues = listOf(
            wordsCue(0, 0, "uno due", 1_000),
            wordsCue(4_000, null, "tre", 5_000),
            wordsCue(8_000, 1, "quattro", 9_000),
        )
        val taps = SubtitleFormatter.speakerAnnotatedWithTaps(cues)
        val rendered = SubtitleFormatter.speakerAnnotated(cues)
        assertEquals("the tap pairing renders exactly what speakerAnnotated renders",
            rendered, taps?.text)
        assertEquals("every rendered whitespace token carries a start",
            rendered!!.split(WHITESPACE).count { it.isNotBlank() }, taps!!.startsMs.size)
        // SPEAKER 1 uno due UNKNOWN SPEAKER tre SPEAKER 2 quattro: the
        // prefix tokens seek the turn's first word, body words their own.
        assertEquals(
            listOf(1_000L, 1_000L, 1_000L, 1_100L, 5_000L, 5_000L, 5_000L, 9_000L, 9_000L, 9_000L),
            taps.startsMs)
    }

    @Test
    fun speakerAnnotatedWithTaps_aMultiTokenSpeakerNameStillCountsItsTokens() {
        // "Alice Smith: " renders as two tokens; both must carry the turn's
        // first word start so the consumer's token count still matches.
        val cue = wordsCue(0, 0, "prima", 1_000).copy(speakerName = "Alice Smith")
        val taps = SubtitleFormatter.speakerAnnotatedWithTaps(listOf(cue))
        assertEquals("Alice Smith: prima", taps?.text)
        assertEquals(listOf(1_000L, 1_000L, 1_000L), taps?.startsMs)
    }

    @Test
    fun speakerAnnotatedWithTaps_nullOnlyOnUnlabeledRows_wordlessCuesEstimate() {
        assertNull(SubtitleFormatter.speakerAnnotatedWithTaps(
            listOf(wordsCue(0, null, "a", 0L), wordsCue(4_000, null, "b", 4_000L))))
        // A labeled cue without measured words taps on the envelope
        // estimate ("no words": 0..3000 spreads 0 / 1500), like a
        // wordsEstimated row.
        val taps = SubtitleFormatter.speakerAnnotatedWithTaps(
            listOf(labeledCue(0, 0, "no words"), labeledCue(4_000, 1, "here")))
        assertEquals("SPEAKER 1: no words\nSPEAKER 2: here", taps?.text)
        assertEquals(listOf(0L, 0L, 0L, 1_500L, 4_000L, 4_000L, 4_000L), taps?.startsMs)
    }

    @Test
    fun speakerAnnotatedWithTaps_polishedWordsCarryThePolishedStarts() {
        val cues = listOf(
            wordsCue(0, 0, "prima frase", 0L),
            wordsCue(9_000, 1, "seconda", 9_000L),
        )
        val taps = SubtitleFormatter.speakerAnnotatedWithTaps(cues, "Prima frase. Seconda.")
        assertEquals("SPEAKER 1: Prima frase.\nSPEAKER 2: Seconda.", taps?.text)
        // Prima=0, frase=100, SPEAKER/2:/Seconda=9000.
        assertEquals(listOf(0L, 0L, 0L, 100L, 9_000L, 9_000L, 9_000L), taps!!.startsMs)
    }

    @Test
    fun leadingUnlabeledCues_keepNoMarker() {
        // Nothing precedes them, so nothing can be read as continuing.
        assertEquals("prima\nSPEAKER 1: dopo",
            SubtitleFormatter.speakerAnnotated(listOf(labeledCue(0, null, "prima"), labeledCue(4_000, 0, "dopo"))))
    }

    @Test
    fun speakerAnnotated_nullWhenNoCueIsLabeled() {
        assertNull(
            SubtitleFormatter.speakerAnnotated(
                listOf(
                    TimedSegment(0, 3_000, "no labels"),
                    TimedSegment(4_000, 7_000, "plain row"),
                )))
        assertNull(SubtitleFormatter.speakerAnnotated(emptyList()))
    }

    // TASK-598 F2: the punctuation pass's output re-texts the cues.

    @Test
    fun alignPolishedText_match_retextsCuesAndKeepsTimingAndSpeakers() {
        val aligned = SubtitleFormatter.alignPolishedText(
            "Prima frase. Seconda, frase?",
            listOf(
                labeledCue(0, 0, "prima frase"),
                labeledCue(4_000, 1, "seconda frase"),
            ))
        assertEquals(
            listOf(
                TimedSegment(0, 3_000, "Prima frase.", 0),
                TimedSegment(4_000, 7_000, "Seconda, frase?", 1),
            ), aligned)
    }

    @Test
    fun alignPolishedText_wordCountMismatch_returnsNull() {
        assertNull(
            SubtitleFormatter.alignPolishedText(
                "una frase sola",
                listOf(
                    labeledCue(0, 0, "prima frase"),
                    labeledCue(4_000, 1, "seconda frase"),
                )))
    }

    @Test
    fun alignPolishedText_emptyPolishedAndCues_alignsToEmpty() {
        assertEquals(emptyList<TimedSegment>(), SubtitleFormatter.alignPolishedText("", emptyList()))
    }

    @Test
    fun alignPolishedText_emptyPolishedWithCues_returnsNull() {
        assertNull(SubtitleFormatter.alignPolishedText("", listOf(labeledCue(0, 0, "parola"))))
    }

    @Test
    fun alignPolishedText_singleCue_takesWholeText() {
        // Irregular whitespace collapses: the slice is the word sequence.
        val aligned = SubtitleFormatter.alignPolishedText(
            "  Ciao,  come va? ", listOf(labeledCue(0, 1, "ciao come va")))
        assertEquals(listOf(TimedSegment(0, 3_000, "Ciao, come va?", 1)), aligned)
    }

    @Test
    fun speakerAnnotated_polishedTextAligned_ridesPunctuationIntoTurns() {
        val annotated = SubtitleFormatter.speakerAnnotated(
            listOf(
                labeledCue(0, 0, "ciao come va"),
                labeledCue(4_000, 1, "bene tu"),
            ),
            polishedText = "Ciao, come va? Bene, tu?")
        assertEquals("SPEAKER 1: Ciao, come va?\nSPEAKER 2: Bene, tu?", annotated)
    }

    @Test
    fun alignPolishedText_compensatingMergeSplit_fallsBackNotMisattributes() {
        // Code review F1: total word count matches (5==5) but "gonna" split
        // into "Going to" while "all right" merged to "Alright"; the strict
        // per-cue letters check fails and the WHOLE alignment falls back to
        // the raw cue texts instead of shifting "stay." onto SPEAKER 2.
        assertNull(
            SubtitleFormatter.alignPolishedText(
                "Going to stay. Alright, man?",
                listOf(
                    labeledCue(0, 0, "gonna stay"),
                    labeledCue(4_000, 1, "all right man"),
                )))
    }

    @Test
    fun alignPolishedText_punctuationAndCaseOnlyChange_aligns() {
        // The contract's happy path: same letters per cue, new punctuation.
        val aligned = SubtitleFormatter.alignPolishedText(
            "Prima frase! Seconda, FRASE?",
            listOf(
                labeledCue(0, 0, "prima frase"),
                labeledCue(4_000, 1, "seconda frase"),
            ))
        assertEquals(
            listOf(
                TimedSegment(0, 3_000, "Prima frase!", 0),
                TimedSegment(4_000, 7_000, "Seconda, FRASE?", 1),
            ), aligned)
    }

    @Test
    fun speakerAnnotated_polishedTextMismatch_fallsBackToCueTexts() {
        val annotated = SubtitleFormatter.speakerAnnotated(
            listOf(
                labeledCue(0, 0, "ciao"),
                labeledCue(4_000, 1, "bene"),
            ),
            polishedText = "una frase del tutto diversa")
        assertEquals("SPEAKER 1: ciao\nSPEAKER 2: bene", annotated)
    }

    @Test
    fun speakerAnnotated_polishedTextStillNullWithoutLabels() {
        assertNull(
            SubtitleFormatter.speakerAnnotated(
                listOf(TimedSegment(0, 3_000, "no labels")),
                polishedText = "No labels."))
    }

    @Test
    fun candidateCheckBehaviorThroughTheEntryPoints() {
        val cues = listOf(
            labeledCue(0, 0, "prima frase"),
            labeledCue(4_000, 1, "seconda frase"),
        )
        // stored text IS the cues' join: no re-texting, the cues render as-is
        assertEquals(
            "SPEAKER 1: prima frase\nSPEAKER 2: seconda frase",
            SubtitleFormatter.nullableAnnotated("prima frase seconda frase", cues))
        // polished text: aligned cue texts carry the punctuation
        assertEquals(
            "SPEAKER 1: Prima frase.\nSPEAKER 2: Seconda frase.",
            SubtitleFormatter.nullableAnnotated("Prima frase. Seconda frase.", cues))
        // null stored text: nothing to fall back to, no annotated form
        assertNull(SubtitleFormatter.nullableAnnotated(null, cues))
    }

    // TASK-598 F5: the plain-txt export arms carry the turns.

    @Test
    fun resolveExport_txtArm_carriesAnnotatedTurnsWhenLabeled() {
        val decision = SubtitleFormatter.resolveExport(
            SubtitleFormatter.Format.TXT,
            "Ciao come va? Bene, tu?",
            listOf(
                labeledCue(0, 0, "ciao come va"),
                labeledCue(4_000, 1, "bene tu"),
            ),
            failedChunkCount = 0)
        assertEquals(SubtitleFormatter.Format.TXT, decision.format)
        assertEquals("SPEAKER 1: Ciao come va?\nSPEAKER 2: Bene, tu?", decision.content)
    }

    @Test
    fun resolveExport_failedChunksLabeled_noteRidesTheAnnotatedTxt() {
        val decision = SubtitleFormatter.resolveExport(
            SubtitleFormatter.Format.SRT,
            "ciao come va",
            listOf(labeledCue(0, 0, "ciao come va")),
            failedChunkCount = 2)
        assertEquals(SubtitleFormatter.Format.TXT, decision.format)
        assertEquals("SPEAKER 1: ciao come va\n[2 chunks failed; timestamps omitted]", decision.content)
    }

    // TASK-670 (GH #83): a matched cluster renders the enrolled name; an
    // unmatched one keeps the generic SPEAKER N prefix. Both ride the SAME
    // prefix derivation, so these tests go through the shared entry points.

    @Test
    fun speakerAnnotated_matchedClusterRendersTheNameAtTurnStarts() {
        val annotated = SubtitleFormatter.speakerAnnotated(
            listOf(
                labeledCue(0, 0, "Ciao.", speakerName = "Alice"),
                labeledCue(4_000, 0, "Come va?", speakerName = "Alice"),
                labeledCue(9_000, 1, "Bene."),
            ))
        assertEquals("Alice: Ciao.\nCome va?\nSPEAKER 2: Bene.", annotated)
    }

    @Test
    fun srt_namedAndGenericSpeakersShareOnePrefixPath() {
        val srt = SubtitleFormatter.srt(
            listOf(
                labeledCue(0, 0, "uno", speakerName = "Alice"),
                labeledCue(4_000, 1, "due"),
            ))
        assertTrue(srt.contains("Alice: uno"))
        assertTrue(srt.contains("SPEAKER 2: due"))
        assertTrue(!srt.contains("SPEAKER 1"))
    }

    @Test
    fun timedTxt_namedSpeakerRidesTheTimedForm() {
        val timed = SubtitleFormatter.timedTxt(
            listOf(labeledCue(0, 0, "pronto", speakerName = "Alice")))
        assertTrue(timed.contains("Alice: pronto"))
    }

    @Test
    fun speakerAnnotated_turnDetectionStaysOnTheNumericId() {
        // A named cluster is still ONE cluster: continuations of the same
        // speaker carry no repeated prefix, named or not.
        val annotated = SubtitleFormatter.speakerAnnotated(
            listOf(
                labeledCue(0, 0, "prima", speakerName = "Alice"),
                labeledCue(4_000, 0, "seconda", speakerName = "Alice"),
            ))
        assertEquals("Alice: prima\nseconda", annotated)
    }

    private fun labeledCue(start: Long, speaker: Int?, text: String, speakerName: String? = null) =
        TimedSegment(
            startMs = start,
            endMs = start + 3_000,
            text = text,
            speaker = speaker,
            speakerName = speakerName,
        )
}
