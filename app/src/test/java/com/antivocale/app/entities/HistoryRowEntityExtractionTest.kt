package com.antivocale.app.entities

import com.antivocale.app.util.SourceDay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/**
 * TASK-1125 slice 2: the History-row entry point's rules, each pinned on
 * the source read that produced it (the citations live on
 * [HistoryRowEntityExtraction]). The reference-instant rule (origin when
 * present, else the transcription moment, never a clock), the day-only
 * decode (the stored UTC day start read back in UTC, then resolved from
 * that day's start in the zone), the absence of hour-relative forms (so a
 * day-only origin invents no hour), the language precedence (stored pin
 * when it is a real code, else the detected code, else nothing), and the
 * intervals indexing the row's own text.
 */
class HistoryRowEntityExtractionTest {

    private val zone = Ac1Reference.zone

    /** The REAL encoder (SourceDay.dayStartUtcMs): the day-only fixtures are
     * by construction the values a share intake actually writes, not a
     * re-implementation of the encoding. */
    private fun utcDayStartMs(year: Int, month: Int, day: Int): Long =
        SourceDay.dayStartUtcMs(LocalDate.of(year, month, day))

    private fun extract(row: HistoryRowExtraction, zone: ZoneId = this.zone): List<ExtractedEntity> =
        HistoryRowEntityExtraction.extract(row, zone)

    private fun dateTimes(entities: List<ExtractedEntity>): List<ExtractedEntity> =
        entities.filter { it.type == EntityType.DATE_TIME }

    /** The origin moment wins over the transcription moment (the AC3 rule). */
    @Test
    fun theOriginMomentIsTheReferenceNotTheTranscriptionTime() {
        val entities = extract(
            HistoryRowExtraction(
                text = "Ci vediamo domani alle cinque davanti alla stazione.",
                originTimestampMs = Ac1Reference.millis(2026, 12, 30, 10, 0),
                timestampMs = Ac1Reference.millis(2026, 11, 20, 9, 0),
                languagePin = "it",
            ),
        )
        val resolution = dateTimes(entities).single().dateTime!!
        // Reference Wednesday 2026-12-30 10:00: domani alle cinque is
        // Thursday 17:00. A wrong reference (the November transcription
        // moment) would resolve November 21st.
        assertEquals(Ac1Reference.millis(2026, 12, 31, 17, 0), resolution.startMs)
    }

    /** A row without an origin falls back to the transcription moment. */
    @Test
    fun aRowWithoutAnOriginFallsBackToTheTranscriptionMoment() {
        val entities = extract(
            HistoryRowExtraction(
                text = "Ci vediamo domani alle cinque.",
                timestampMs = Ac1Reference.millis(2026, 12, 30, 10, 0),
                languagePin = "it",
            ),
        )
        val resolution = dateTimes(entities).single().dateTime!!
        assertEquals(Ac1Reference.millis(2026, 12, 31, 17, 0), resolution.startMs)
    }

    /**
     * A day-only origin still resolves day forms, from the day's start in
     * the zone. The stored value is the UTC day start (SourceDay's
     * encoding); the reference becomes that day's local midnight, so
     * domani and tra tre giorni land on whole days. The DECODE branch
     * itself is discriminated only by the westward-zone test below: east
     * of UTC the naive local reading of the stored instant lands on the
     * same calendar date, so this pin rides the day-form resolutions, and
     * aDayOnlyOriginKeepsItsDateInAZoneBehindUtc is the one that fails if
     * the UTC read-back is ever dropped.
     */
    @Test
    fun aDayOnlyOriginResolvesDayFormsFromTheEncodedDay() {
        val entities = extract(
            HistoryRowExtraction(
                text = "Il pacco arriva domani, il richiamo tra tre giorni.",
                originTimestampMs = utcDayStartMs(2026, 12, 30),
                originDayOnly = true,
                timestampMs = Ac1Reference.millis(2026, 12, 5, 8, 0),
                languagePin = "it",
            ),
        )
        val resolutions = dateTimes(entities).map { it.dateTime!! }
        assertEquals(2, resolutions.size)
        assertEquals(Ac1Reference.millis(2026, 12, 31, 0, 0), resolutions[0].startMs)
        assertEquals(false, resolutions[0].hasExplicitTime)
        assertEquals(Ac1Reference.millis(2027, 1, 2, 0, 0), resolutions[1].startMs)
        assertEquals(false, resolutions[1].hasExplicitTime)
    }

    /**
     * The day-only decode reads the day back in UTC, the render law: in a
     * zone behind UTC a naive local reading of the stored instant would
     * shift the date one day back (00:00 UTC is still the previous
     * evening in New York) and resolve domani a day early. This is the
     * exact failure the UTC encoding exists to prevent (SourceDay's
     * code-review history).
     */
    @Test
    fun aDayOnlyOriginKeepsItsDateInAZoneBehindUtc() {
        val newYork = ZoneId.of("America/New_York")
        val entities = extract(
            HistoryRowExtraction(
                text = "Ci vediamo domani.",
                timestampMs = Ac1Reference.millis(2026, 12, 5, 8, 0),
                originTimestampMs = utcDayStartMs(2026, 12, 30),
                originDayOnly = true,
                languagePin = "it",
            ),
            zone = newYork,
        )
        val resolution = dateTimes(entities).single().dateTime!!
        // The encoded day is 2026-12-30 in UTC; domani is December 31st
        // starting at New York midnight. The naive decode would have read
        // December 29th locally and resolved the 30th.
        assertEquals(
            LocalDate.of(2026, 12, 31).atStartOfDay(newYork).toInstant().toEpochMilli(),
            resolution.startMs,
        )
    }

    /**
     * The grammar has NO hour-relative form, so a day-only origin (whose
     * hour is an encoding artifact, never a claimed moment) cannot leak an
     * invented hour: the phrases that would need one stay silent. This is
     * the structural pin behind the entry point's day-only rule.
     */
    @Test
    fun hourRelativePhrasesStaySilentSoADayOnlyOriginInventsNoHour() {
        val row = HistoryRowExtraction(
            text = "",
            timestampMs = Ac1Reference.millis(2026, 12, 5, 8, 0),
            originTimestampMs = utcDayStartMs(2026, 12, 30),
            originDayOnly = true,
            languagePin = "it",
        )
        for (text in listOf(
            "Ci sentiamo tra due ore.",
            "Ti richiamo fra mezz'ora.",
            "Parto tra un'ora.",
            "Era un'ora fa.",
            "Ci vediamo fra tre ore e mezza.",
        )) {
            assertTrue("'$text' must stay silent", dateTimes(extract(row.copy(text = text))).isEmpty())
        }
    }

    /**
     * Nothing in the grammar reads the reference's HOUR (the instant
     * becomes a LocalDate once, and every form reads the date): the same
     * calendar date at two different hours resolves identically. This is
     * the behavioral face of the day-only rule and the reason the entry
     * point may feed a day-only reference at all.
     */
    @Test
    fun dayFormResolutionsDoNotDependOnTheReferenceHour() {
        val text = "Domani ci vediamo, il richiamo tra tre giorni e la settimana prossima."
        fun extractAt(hour: Int, minute: Int): List<String> =
            extract(
                HistoryRowExtraction(
                    text = text,
                    timestampMs = Ac1Reference.millis(2026, 11, 20, 9, 0),
                    originTimestampMs = Ac1Reference.millis(2026, 12, 30, hour, minute),
                    languagePin = "it",
                ),
            ).map { "${it.coveredText}@${it.dateTime?.startMs}-${it.dateTime?.endMs}" }

        assertEquals(extractAt(3, 0), extractAt(23, 15))
    }

    /**
     * The language precedence, on the value space the writer produces:
     * languagePin is null (legacy rows), "auto" (no pin in force) or a
     * code (pinned or phone-resolved; the "system" and "phone" sentinels
     * collapse before the write); detectedLanguage is a trimmed code or
     * null. A real pin wins; otherwise the detected code carries; neither
     * present falls to the tranche-6b chain (heuristic, else the Italian
     * default), so this SHORT Italian text resolves dates in every
     * no-language shape; a real non-Italian pin keeps its written contacts
     * and gains no dates, never throws.
     */
    @Test
    fun languageComesFromTheStoredPinWhenRealElseTheDetectedCode() {
        val text = "Ci vediamo domani."
        fun extractFor(pin: String?, detected: String?): List<ExtractedEntity> =
            extract(
                HistoryRowExtraction(
                    text = text,
                    timestampMs = Ac1Reference.millis(2026, 12, 30, 10, 0),
                    languagePin = pin,
                    detectedLanguage = detected,
                ),
            )

        // (pin, detected, expected date entities)
        val cases = listOf(
            Triple("it", "en", 1),      // a real pin wins over detection
            Triple("auto", "it", 1),    // no pin: the detected code carries
            Triple(null, "it", 1),      // legacy row with detection
            Triple("", "it", 1),        // blank pin tolerates the detected code
            Triple("auto", null, 1),    // no pin, no detection: the Italian default
            Triple(null, null, 1),      // neither field ever set: the Italian default
            Triple("auto", "", 1),      // blank detection: the Italian default
            Triple("de", null, 0),      // a real pin with no grammar: written contacts only, no dates
        )
        for ((pin, detected, expected) in cases) {
            assertEquals(
                "pin=$pin detected=$detected",
                expected,
                dateTimes(extractFor(pin, detected)).size,
            )
        }
    }

    /**
     * The emulator-leg defect A: Parakeet, the default engine, declares no
     * language (its pin is stored "auto" and it reports none), so before
     * tranche 6b the chips answered NOTHING on the default engine. The
     * short text sits under the heuristic's minimum, so the Italian
     * DEFAULT carries it.
     */
    @Test
    fun aParakeetRowWithNoLanguageGetsTheItalianDefault() {
        for (pin in listOf("auto", null)) {
            val entities = extract(
                HistoryRowExtraction(
                    text = "Ci vediamo domani alle nove e mezza.",
                    timestampMs = Ac1Reference.millis(2026, 12, 30, 10, 0),
                    languagePin = pin,
                ),
            )
            assertEquals("pin=$pin", 1, dateTimes(entities).size)
        }
    }

    /** Over the heuristic's minimum length the detector answers "it" and the same grammar runs, for BOTH no-pin shapes. */
    @Test
    fun aLongItalianRowWithoutALanguageStillRunsTheItalianGrammar() {
        val long = "Ciao, ti scrivo per confermare che ci vediamo domani davanti alla stazione " +
            "e poi andiamo insieme verso il centro a piedi, va bene per te?"
        for (pin in listOf("auto", null)) {
            val entities = extract(
                HistoryRowExtraction(
                    text = long,
                    timestampMs = Ac1Reference.millis(2026, 12, 30, 10, 0),
                    languagePin = pin,
                ),
            )
            assertEquals("pin=$pin", 1, dateTimes(entities).size)
        }
    }

    /**
     * The maintainer's English case: no stored language, the heuristic
     * answers "en" (the text clears its margin), so the WRITTEN phone and
     * link carry and no date is invented. The trailing spoken-email clause
     * is the discriminator that the heuristic arm really ran: the full
     * Italian grammar would take "marco chiocciola esempio punto com" as a
     * spoken EMAIL, the written-only arm must not.
     */
    @Test
    fun anEnglishRowWithoutALanguageGetsWrittenContactsAndNoDates() {
        val text = "The meeting was set for the team, the demo looks ready, " +
            "call me at 345 678 9012, see www.example.org, scrivimi a marco chiocciola esempio punto com"
        for (pin in listOf("auto", null)) {
            val entities = extract(
                HistoryRowExtraction(
                    text = text,
                    timestampMs = Ac1Reference.millis(2026, 12, 30, 10, 0),
                    languagePin = pin,
                ),
            )
            assertEquals("pin=$pin", listOf(EntityType.PHONE, EntityType.URL), entities.map { it.type })
        }
    }

    /** The stored pin wins over the heuristic and over the text: "en" keeps the written contacts and drops the Italian date. */
    @Test
    fun anEnglishPinGetsWrittenContactsWhateverTheTextSays() {
        val entities = extract(
            HistoryRowExtraction(
                text = "Call 345 678 9012 or visit www.example.org, ci vediamo domani.",
                timestampMs = Ac1Reference.millis(2026, 12, 30, 10, 0),
                languagePin = "en",
            ),
        )
        assertEquals(listOf(EntityType.PHONE, EntityType.URL), entities.map { it.type })
    }

    /** The intervals index the text the row shows, whatever string the adapter passes. */
    @Test
    fun intervalsIndexTheTextTheRowShows() {
        val text = "Speaker 1: ci vediamo domani davanti alla stazione."
        val entities = extract(
            HistoryRowExtraction(
                text = text,
                timestampMs = Ac1Reference.millis(2026, 12, 30, 10, 0),
                languagePin = "it",
            ),
        )
        val entity = dateTimes(entities).single()
        assertEquals("domani", entity.coveredText)
        assertEquals("domani", text.substring(entity.start, entity.end))
    }
}
