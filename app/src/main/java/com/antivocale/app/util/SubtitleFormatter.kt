package com.antivocale.app.util

import com.antivocale.app.transcription.SubtitleExtractor.CUE_TIME_SEPARATOR
import com.antivocale.app.transcription.SubtitleExtractor.MIME_SUBRIP
import com.antivocale.app.transcription.SubtitleExtractor.MIME_VTT
import com.antivocale.app.transcription.SubtitleExtractor.UNKNOWN_SPEAKER_LABEL
import com.antivocale.app.transcription.SubtitleExtractor.VTT_HEADER
import com.antivocale.app.transcription.TimedSegment
import java.util.Locale

/**
 * GH #92: renders [TimedSegment] cues as SRT, WebVTT, or timestamped plain text.
 * Pure Kotlin: timestamps are durations from the audio's start, never wall clock.
 * The subtitle literals (cue separator, VTT header, MIME types) are owned by
 * [com.antivocale.app.transcription.SubtitleExtractor], the parse side of this
 * read/write pair, so the emitted shape cannot drift from the recognized shape.
 */
object SubtitleFormatter {

    /** TASK-598 F2: the word splitter both alignment sides share (the same whitespace idiom as PunctuationPolicy). */
    private val WHITESPACE = Regex("\\s+")

    /**
     * The auto-save file format. [extension] and [mime] drive the SAF file name
     * and type; the four non-TXT entries need honest cue data, and the
     * resolveExport fail-safe degrades them to plain txt when it is missing.
     * MD is untimed like TXT (GH #211): it never enters the fail-safe, its
     * body is assembled by [MarkdownExport] instead of the cue renderers.
     */
    enum class Format(val extension: String, val mime: String) {
        TXT("txt", "text/plain"),
        TXT_TIMED("txt", "text/plain"),
        SRT("srt", MIME_SUBRIP),
        /** TASK-928: the karaoke variant, sentence cues carrying per-word tags. */
        SRT_WORD("srt", MIME_SUBRIP),
        VTT("vtt", MIME_VTT),
        MD("md", "text/markdown");

        companion object {
            /** Unknown stored values fall back to the TXT default. */
            fun fromStored(value: String?): Format =
                entries.firstOrNull { it.name == value } ?: TXT
        }
    }

    /** The effective write: [format] after the fail-safe, plus the file content. */
    data class ExportDecision(val format: Format, val content: String)

    /**
     * The format half of the fail-safe gate, WITHOUT rendering: a timed
     * format without usable cues, or with failed chunks (gaps the cues
     * cannot represent), resolves to plain .txt so no subtitle file is ever
     * written with bogus timing. [resolveExport] writes with this; the
     * share picker's name previews resolve with it too (GH #223, so a
     * previewed name and the delivered file can never disagree about the
     * degradation).
     */
    fun resolvedFormat(
        selected: Format,
        segments: List<TimedSegment>,
        failedChunkCount: Int,
    ): Format = when {
        selected == Format.TXT -> Format.TXT
        segments.isEmpty() || failedChunkCount > 0 -> Format.TXT
        else -> selected
    }

    /**
     * The fail-safe gate: a timed format without usable cues, or with failed
     * chunks (gaps the cues cannot represent), degrades to plain .txt so no
     * subtitle file is ever written with bogus timing. TASK-598 F5: both
     * plain-txt exits (the selected TXT and the degraded one) carry speaker
     * turns when the cues are labeled; the timed formats stay cue-derived,
     * the timing is theirs.
     */
    fun resolveExport(
        selected: Format,
        transcript: String,
        segments: List<TimedSegment>,
        failedChunkCount: Int,
    ): ExportDecision {
        val plainTxt = annotatedOrStored(transcript, segments)
        val resolved = resolvedFormat(selected, segments, failedChunkCount)
        if (resolved == Format.TXT) {
            // The failure note rides only a DEGRADED timed request: a
            // selected TXT never gains the timestamps-omitted line.
            val content = if (selected != Format.TXT && failedChunkCount > 0) {
                "$plainTxt\n[$failedChunkCount chunks failed; timestamps omitted]"
            } else plainTxt
            return ExportDecision(Format.TXT, content)
        }
        return ExportDecision(resolved, when (resolved) {
            Format.TXT_TIMED -> timedTxt(segments)
            Format.SRT -> srt(segments)
            Format.SRT_WORD -> srtWordTimed(segments)
            Format.VTT -> vtt(segments)
            // MD never reaches here (saveAuto routes it to MarkdownExport
            // before the fail-safe); the arm exists so the compiler, not a
            // comment, enforces that a future caller cannot get a VTT body
            // labeled .md.
            Format.MD -> throw IllegalStateException(
                "MD is assembled by MarkdownExport, never by resolveExport")
        })
    }

    // One StringBuilder per render: a long file is on the order of the
    // transcript itself, and a map-then-join would copy every byte twice.

    fun srt(segments: List<TimedSegment>): String =
        renderCues(segments, decimal = ",", header = null, numbered = true)

    fun vtt(segments: List<TimedSegment>): String =
        renderCues(segments, decimal = ".", header = VTT_HEADER, numbered = false)

    /**
     * TASK-928: the word-timed SRT variant (karaoke). Sentence cues exactly
     * like [srt]; each cue's text line carries a SubStation karaoke tag
     * before every word so editors and libass players get word-level timing
     * while the cue still reads as one sentence. A cue whose stored words do
     * not back its text keeps plain text: the tags are optional metadata a
     * plain SRT parser ignores.
     */
    fun srtWordTimed(segments: List<TimedSegment>): String =
        renderCues(segments, decimal = ",", header = null, numbered = true) { karaokeLine(it) }

    /**
     * One cue's karaoke text line: a `{\kNN}` tag (NN = the word's duration
     * in centiseconds, SubStation karaoke, covering the text up to the next
     * tag) before every word. No word timing, a count that does not match
     * the cue text's words, or ESTIMATED word timing (the cue-envelope
     * interpolation carries no marker into an interchange file, so its
     * per-word claims would read as measured) falls back to the plain text.
     */
    private fun karaokeLine(segment: TimedSegment): String {
        if (segment.wordsEstimated) return segment.text
        val words = segment.text.split(WHITESPACE).filter { it.isNotBlank() }
        if (words.isEmpty() || segment.words.size != words.size) return segment.text
        return with(StringBuilder(segment.text.length + words.size * 8)) {
            words.forEachIndexed { index, word ->
                if (index > 0) append(' ')
                val centiseconds = ((segment.words[index].endMs - segment.words[index].startMs + 5) / 10)
                    .coerceAtLeast(1)
                append("{\\k").append(centiseconds).append('}').append(word)
            }
            toString()
        }
    }

    /** Shared SRT/VTT body: the two differ only in the decimal mark, the header, and cue numbering. */
    private fun renderCues(
        segments: List<TimedSegment>,
        decimal: String,
        header: String?,
        numbered: Boolean,
        cueLine: (TimedSegment) -> String = { it.text },
    ): String = with(renderBuffer(segments)) {
        if (header != null) append(header).append('\n').append('\n')
        segments.forEachIndexed { index, segment ->
            if (index > 0) append('\n')
            if (numbered) append(index + 1).append('\n')
            append(fullClock(segment.startMs, decimal)).append(' ').append(CUE_TIME_SEPARATOR)
                .append(' ').append(fullClock(segment.endMs, decimal)).append('\n')
            // GH #83: speaker label at each TURN (the readable form; a label
            // on every cue would repeat the same name down a monologue).
            speakerPrefix(segments, index)?.let { append(it) }
            append(cueLine(segment)).append('\n')
        }
        toString()
    }

    /**
     * "SPEAKER k: " when this cue starts a labeled turn, "UNKNOWN SPEAKER: "
     * when it starts an unlabeled turn after a labeled one, else null.
     * TASK-670 (GH #83): a cue carrying a matched [TimedSegment.speakerName]
     * renders the name instead; turn detection stays on the numeric id (a
     * named person is still one cluster), so this remains the ONE prefix
     * derivation every surface shares.
     * TASK-1067: an unlabeled cue (an unknown vote or a TASK-678 mixed cue:
     * either way not ONE identified voice) right after a labeled one opens an
     * "UNKNOWN SPEAKER" turn; without it
     * the cue read as the previous speaker continuing. The labeled cue after
     * the unlabeled run re-prefixes because its previous speaker is null.
     */
    private fun speakerPrefix(segments: List<TimedSegment>, index: Int): String? {
        val previous = segments.getOrNull(index - 1)?.speaker
        val speaker = segments[index].speaker
            ?: return if (previous != null) "$UNKNOWN_SPEAKER_LABEL: " else null
        if (speaker == previous) return null
        val label = segments[index].speakerName ?: "SPEAKER ${speaker + 1}"
        return "$label: "
    }

    /**
     * GH #83: the cue texts joined with SPEAKER prefixes at turn starts,
     * the same rendering the exports use, for in-app display. Returns null
     * when no cue carries a speaker label: the caller then shows the stored
     * transcript unchanged (single-model and unlabeled rows).
     *
     * TASK-598 F2: [polishedText] is the stored transcript when it is not
     * already the cues' plain join (the punctuation pass rewrote it while
     * the cues keep the pre-polish texts); when [alignPolishedText]
     * succeeds the rendering uses the polished cue texts, so a diarized
     * row never silently regresses to the unpunctuated cues. Any mismatch
     * keeps the raw cue texts, today's behavior.
     */
    fun speakerAnnotated(segments: List<TimedSegment>, polishedText: String? = null): String? {
        val cues = annotatedCues(segments, polishedText) ?: return null
        // TASK-600 F9: the shared cue-join body (renderBuffer convention like
        // renderCues/timedTxt), not a third hand-rolled loop.
        return with(renderBuffer(cues)) {
            appendCueBody(cues)
            toString()
        }
    }

    /**
     * TASK-1079: the preamble [speakerAnnotated] and its tap twin share:
     * null when nothing is labeled; the polish-aligned cues when the
     * candidate aligns, the raw cues otherwise (the honest fallback).
     */
    private fun annotatedCues(
        segments: List<TimedSegment>,
        polishedText: String?,
    ): List<TimedSegment>? {
        if (segments.none { it.speaker != null }) return null
        return polishedText?.let { alignPolishedText(it, segments) } ?: segments
    }

    /**
     * TASK-1079: the annotated rendering paired with the audio start of
     * every one of its whitespace tokens, in render order. A cue-body word
     * carries its own word start; a turn-prefix token ("SPEAKER 2",
     * "UNKNOWN SPEAKER") carries the turn's first word start, so tapping
     * the label lands on the turn. The consumer pairs [startsMs] with the
     * rendered tokens by position. The two tokenizers are near-identical
     * but not the same (this split is ASCII \s+, TranscriptWordTaps scans
     * Unicode whitespace): a cue carrying exotic whitespace can make the
     * consumer count more tokens than [startsMs] has, which degrades to a
     * read-only row, never to a shifted pairing.
     */
    data class AnnotatedTaps(val text: String, val startsMs: List<Long>)

    /**
     * TASK-1079: the word-tap input for diarized rows, where the plain
     * word-count alignment cannot see the turn prefixes. Null under
     * [speakerAnnotated]'s own gates, plus the tap contract's: every cue
     * must carry word timing its text's tokens can index (rows that fail
     * stay read-only, never mis-timed). Blank cues (empty chunks) need no
     * timing: they render no tokens, and cues whose measured words were
     * never derived (re-split halves) tap on the envelope estimate.
     */
    fun speakerAnnotatedWithTaps(
        segments: List<TimedSegment>,
        polishedText: String? = null,
    ): AnnotatedTaps? {
        val cues = annotatedCues(segments, polishedText) ?: return null
        val starts = ArrayList<Long>(cues.size * 4)
        cues.forEachIndexed { index, segment ->
            // A blank cue (a TASK-1065 empty chunk) renders no tokens, so it
            // is harmless to the positional pairing. A cue whose measured
            // words were never derived (a SpeakerResplit half) taps on the
            // cue-envelope estimate, the same estimate wordsEstimated rows
            // already tap on: presentation-only, never persisted.
            if (segment.text.isBlank()) {
                // A blank cue renders no body tokens, but a turn change on it
                // still renders a prefix line: count that line's tokens, and
                // let a tap there seek to the blank chunk's own start.
                val blankTurn = segment.startMs
                speakerPrefix(cues, index)?.let { prefix ->
                    repeat(prefix.split(WHITESPACE).count { it.isNotBlank() }) {
                        starts.add(blankTurn)
                    }
                }
                return@forEachIndexed
            }
            val cueWords = segment.words.ifEmpty {
                com.antivocale.app.transcription.TimedWords.proportionalEstimate(
                    segment.text, segment.startMs, segment.endMs).orEmpty()
            }
            val firstWord = cueWords.firstOrNull() ?: return null
            speakerPrefix(cues, index)?.let { prefix ->
                repeat(prefix.split(WHITESPACE).count { it.isNotBlank() }) { starts.add(firstWord.startMs) }
            }
            var word = 0
            segment.text.split(WHITESPACE).filter { it.isNotBlank() }.forEach {
                starts.add(cueWords.getOrNull(word++)?.startMs ?: return null)
            }
        }
        return AnnotatedTaps(with(renderBuffer(cues)) { appendCueBody(cues); toString() }, starts)
    }

    /**
     * TASK-1079: the [nullableAnnotated] twin that also returns the tap
     * starts: the History word-tap flow derives the rendering and its
     * starts from one call, so they can never drift apart.
     */
    fun annotatedWithTaps(
        storedText: String?,
        segments: List<TimedSegment>,
    ): AnnotatedTaps? =
        storedText?.let { speakerAnnotatedWithTaps(segments, polishedCandidate(it, segments)) }

    /**
     * TASK-598 F2: re-texts each cue with its word-count slice of
     * [polished]. The punctuation pass is punctuation/case-only by contract
     * (PunctuationPolicy's prompt; its length guard alone cannot prove it),
     * so word count is the invariant that lets the polished characters ride
     * along into the per-turn rendering. A count mismatch means alignment
     * is impossible: null, and the caller falls back to the raw cue texts,
     * the honest render. Timing and speaker labels are carried unchanged.
     */
    fun alignPolishedText(polished: String, segments: List<TimedSegment>): List<TimedSegment>? {
        val polishedWords = polished.split(WHITESPACE).filter { it.isNotBlank() }
        val counts = segments.map { it.text.split(WHITESPACE).count { word -> word.isNotBlank() } }
        if (counts.sum() != polishedWords.size) return null
        var from = 0
        val aligned = segments.mapIndexed { index, segment ->
            val slice = polishedWords.subList(from, from + counts[index])
            from += counts[index]
            // Code review F1: a compensating merge+split keeps the TOTAL count
            // while moving words across cues ("gonna stay" + "all right man" ->
            // "Going to stay. Alright, man?"); the total alone would re-attribute
            // words to the wrong SPEAKER silently. Within the pass's contract
            // (punctuation/case-only) every cue's slice IS the cue's own words:
            // letters-only comparison proves it, and any merge/split anywhere
            // fails the whole alignment into the raw-cue fallback.
            val cueLetters = segment.text.filter { it.isLetter() }.lowercase()
            val sliceLetters = slice.joinToString("").filter { it.isLetter() }.lowercase()
            if (cueLetters != sliceLetters) return null
            segment.copy(text = slice.joinToString(" "))
        }
        return aligned
    }

    /**
     * TASK-598 simplify F1: the ONE surface entry point (History rows, TXT
     * export, result notification): the annotated form when the row carries
     * speaker-labeled cues and the stored text aligns onto them, else the
     * stored text unchanged. Callers never compose the candidate check and
     * the fallback themselves; that incantation drifted across four sites
     * in the first implementation.
     */
    fun annotatedOrStored(storedText: String?, segments: List<TimedSegment>): String =
        nullableAnnotated(storedText, segments) ?: storedText.orEmpty()

    /**
     * The nullable half of [annotatedOrStored] for callers whose fallback is
     * not the stored text (the History row flow: no cues means no annotated
     * state at all, the list shows its own stored column).
     */
    fun nullableAnnotated(storedText: String?, segments: List<TimedSegment>): String? =
        storedText?.let { speakerAnnotated(segments, polishedCandidate(it, segments)) }

    /**
     * TASK-598 F2: the stored transcript as a [speakerAnnotated] polish
     * candidate: non-null only when it is NOT already the cues' plain join,
     * the shape an un-polished run stores, so an unchanged transcript never
     * re-texts its cues at all.
     */
    private fun polishedCandidate(storedText: String?, segments: List<TimedSegment>): String? =
        storedText?.takeIf { it != segments.joinToString(" ") { cue -> cue.text } }

    /**
     * TASK-600 F9: one cue-join body shared by speakerAnnotated and the tap
     * pairing: newline-separated speaker-prefixed text, no timestamps (the
     * caller prepends its own timing columns).
     */
    private fun StringBuilder.appendCueBody(cues: List<TimedSegment>) {
        cues.forEachIndexed { index, segment ->
            if (index > 0) append('\n')
            speakerPrefix(cues, index)?.let { append(it) }
            append(segment.text)
        }
    }

    fun timedTxt(segments: List<TimedSegment>): String = with(renderBuffer(segments)) {
        segments.forEachIndexed { index, segment ->
            if (index > 0) append('\n')
            append(shortTime(segment.startMs)).append('-').append(shortTime(segment.endMs))
                .append(' ')
            speakerPrefix(segments, index)?.let { append(it) }
            append(segment.text)
        }
        toString()
    }
    // TASK-600 F9 note: timedTxt keeps its inline loop because its body
    // interleaves the timing columns; appendCueBody serves the two
    // no-timestamp joins, speakerAnnotated and the tap pairing whose
    // starts must track this loop's token sequence. renderCues shares only
    // renderBuffer (it is a timestamped renderer).

    /** SRT and VTT clock: HH:MM:SS with [decimal] (comma or dot) plus milliseconds. */
    private fun fullClock(ms: Long, decimal: String): String {
        val t = ms.coerceAtLeast(0L)
        return String.format(
            Locale.US, "%02d:%02d:%02d%s%03d",
            t / 3_600_000L, t / 60_000L % 60L, t / 1000L % 60L, decimal, t % 1000L,
        )
    }

    /** Timestamped-txt clock: the shared human duration clock ([AudioDurationFormat]). */
    private fun shortTime(ms: Long): String = AudioDurationFormat.format(ms / 1000.0)

    private fun renderBuffer(segments: List<TimedSegment>): StringBuilder =
        StringBuilder(segments.sumOf { it.text.length } + segments.size * 48)
}
