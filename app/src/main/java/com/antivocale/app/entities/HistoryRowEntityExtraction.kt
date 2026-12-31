package com.antivocale.app.entities

import com.antivocale.app.util.TranscriptLanguageHeuristic
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * TASK-1125 slice 2: the pure History-row entry point (criterion 3 closed
 * at the seam, not in the UI). [HistoryRowEntityExtraction.extract] turns
 * the fields a History row carries into entities; the adapter from the
 * Room row lives OUTSIDE this package (the pure core takes the fields,
 * never the entity class), and this slice wires no caller.
 *
 * THE REFERENCE INSTANT, read from the source before the rule was written
 * (LogEntity KDoc, TASK-1040 and TASK-1316; the encoder SourceDay and the
 * decoders in HistoryTab and TranscriptFileSaver): the origin moment
 * [HistoryRowExtraction.originTimestampMs] when present, else the
 * transcription moment [HistoryRowExtraction.timestampMs]. The origin is
 * the ORIGINAL message's own time, captured at intake, never fabricated;
 * the transcription time is the honest fallback for rows whose source
 * exposed no moment. No system clock is read anywhere: both values are
 * parameters, so a fixed test input can never drift.
 *
 * A DAY-ONLY origin ([HistoryRowExtraction.originDayOnly]): the stored
 * moment is then the KNOWN DAY's UTC start, a zone-independent encoding of
 * the calendar day (SourceDay.dayStartUtcMs; the WhatsApp share file
 * name's date, the only day that source exposes). The decode mirrors the
 * render law: the day is read back in UTC and the resolution reference
 * becomes that day's start in [zone] (a westward zone must not shift the
 * date, the exact failure the encoding exists to prevent). Day-relative
 * forms (domani, lunedi, tra tre giorni) stay resolvable because the
 * Italian grammar consumes only the reference DATE: the instant becomes a
 * LocalDate once and every form reads that. The grammar HAS NO
 * hour-relative form (tra due ore, fra mezz'ora are structurally absent;
 * the duration pattern matches days and weeks alone), pinned by test, so
 * nothing here invents an hour the source never exposed. A future grammar
 * that adds an hour-relative form must decide its own day-only behavior;
 * the reference it will see under a day-only origin is the start of the
 * known day, the all-day convention.
 *
 * THE LANGUAGE (tranche 6b chain): the row's stored pin when it is a real
 * code, else what the backend reported hearing, else the heuristic over
 * the text itself; a language that still stays unknown answers the Italian
 * DEFAULT, because the Italian date forms are specific enough that running
 * them on another language's text finds nothing rather than something
 * wrong, and a short message does not carry enough evidence for the
 * heuristic (the emulator leg: Parakeet, the default engine, declares no
 * language at all, so without this chain the feature answers nothing for
 * most rows). The heuristic gates EXTRACTION only: nothing here pins,
 * persists or surfaces a language, and a wrong guess costs at most missed
 * chips, never a wrong one. The pin column's value space was read on the
 * writer (TranscriptionOrchestrator.resolvedLanguagePin, mirrored in the
 * LogEntity KDoc): null on legacy rows, "auto" when no pin was in force,
 * or a language code (the pinned code, or the resolved phone language).
 * The "system" and "phone" preference sentinels collapse before the
 * write, so they never reach the column; a code the seam has no grammar
 * for answers its WRITTEN contact forms (the extractor's own tranche-6b
 * contract), never an exception.
 *
 * THE TEXT: [HistoryRowExtraction.text] is the form the ROW SHOWS (the
 * speaker-annotated derivation when the row carries labels, else the full
 * stored result, which on a TASK-1122 spilled row is the parts seam's
 * reassembly, never the inline prefix the result column alone holds;
 * LogsViewModel.fullTextOf and the History preview render the same
 * choice). Entity intervals index THAT text, so a future chip layer
 * highlights exactly what the user reads; the CALLER derives the string
 * (the one suspend derivation, LogsViewModel.fullTextOf) and hands it to
 * the Android adapter as a parameter, because that path is store-backed;
 * this package never derives it.
 */
data class HistoryRowExtraction(
    /** The form the ROW SHOWS, per the text rule on the object KDoc: the
     * speaker-annotated derivation when the row carries labels, else the
     * full stored result INCLUDING the parts seam's reassembly on a spilled
     * row (never the result column's inline prefix alone). */
    val text: String,
    val timestampMs: Long,
    val originTimestampMs: Long? = null,
    val originDayOnly: Boolean = false,
    val languagePin: String? = null,
    val detectedLanguage: String? = null,
)

object HistoryRowEntityExtraction {

    /**
     * The stored-pin sentinel. The column's value space is a serialization
     * contract (every row ever written carries it frozen), so the constant
     * lives here rather than referencing the live preference constant: a
     * rename upstream must not change how old rows decode.
     */
    private const val STORED_PIN_AUTO = "auto"

    private val shipped = TranscriptEntityExtractor.withShippedGrammars()

    fun extract(row: HistoryRowExtraction, zone: ZoneId): List<ExtractedEntity> =
        shipped.extract(
            row.text,
            ExtractionContext(referenceTimeMs = referenceTimeMs(row, zone), zone = zone),
            languageTag = resolvedLanguageTag(row),
        )

    /** The reference-instant rule above: origin when present (day-only decoded through UTC), else the transcription moment. */
    private fun referenceTimeMs(row: HistoryRowExtraction, zone: ZoneId): Long {
        val origin = row.originTimestampMs ?: return row.timestampMs
        if (!row.originDayOnly) return origin
        val day = Instant.ofEpochMilli(origin).atZone(ZoneOffset.UTC).toLocalDate()
        return day.atStartOfDay(zone).toInstant().toEpochMilli()
    }

    /** The language rule above: a real stored pin wins, else the detected code; blank means no language claimed. */
    private fun rowLanguageTag(row: HistoryRowExtraction): String {
        val pin = row.languagePin?.trim().orEmpty()
        if (pin.isNotEmpty() && pin != STORED_PIN_AUTO) return pin
        return row.detectedLanguage?.trim().orEmpty()
    }

    /**
     * The tranche-6b chain: the stored fields, else the heuristic over the
     * text, else the shipped Italian default (the extractor's own constant,
     * pinned to a registered grammar). The heuristic is the util package's
     * JVM-pure micro-detector (the second declared dependency of this
     * package on util, beside LanguageTags), and it gates extraction only.
     */
    private fun resolvedLanguageTag(row: HistoryRowExtraction): String {
        val stored = rowLanguageTag(row)
        if (stored.isNotEmpty()) return stored
        return TranscriptLanguageHeuristic.detect(row.text)
            ?: TranscriptEntityExtractor.DEFAULT_LANGUAGE_TAG
    }
}
