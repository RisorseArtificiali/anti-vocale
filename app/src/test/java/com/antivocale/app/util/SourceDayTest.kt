package com.antivocale.app.util

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * TASK-1316 slice 2: the day a shared file's NAME carries, the parser the
 * probe pinned in slice 1 (PTT-YYYYMMDD-WANNNNN.opus) now serving the
 * production origin resolution. The acceptance window is the AC's: years
 * 2000..2099 and a real calendar date; everything else is not a date.
 */
class SourceDayTest {

    @Test
    fun `a WhatsApp PTT name yields its day`() {
        assertEquals(
            LocalDate.of(2026, 12, 9),
            SourceDay.yyyymmddDayOrNull("PTT-20261209-WA0001.opus"))
    }

    @Test
    fun `the first valid run wins and invalid runs are skipped`() {
        assertEquals(
            LocalDate.of(2026, 1, 2),
            SourceDay.yyyymmddDayOrNull("AUD-20251399-note-20260102.ogg"))
        assertEquals(
            LocalDate.of(2025, 12, 31),
            SourceDay.yyyymmddDayOrNull("AUD-20251231-note-20260102.ogg"))
    }

    @Test
    fun `an eight digit run that is not a real date is not a date`() {
        assertNull("February 30 does not exist", SourceDay.yyyymmddDayOrNull("PTT-20260230-WA0001.opus"))
        assertNull("February 29 on a common year", SourceDay.yyyymmddDayOrNull("PTT-20270229-WA0001.opus"))
        assertNull("month 13", SourceDay.yyyymmddDayOrNull("PTT-20261301-WA0001.opus"))
    }

    @Test
    fun `years outside 2000 to 2099 are rejected`() {
        assertNull(SourceDay.yyyymmddDayOrNull("PTT-19991231-WA0001.opus"))
        assertNull(SourceDay.yyyymmddDayOrNull("PTT-21000101-WA0001.opus"))
    }

    @Test
    fun `a name with no eight digit run answers null`() {
        assertNull(SourceDay.yyyymmddDayOrNull("audio_1234.ogg"))
        assertNull(SourceDay.yyyymmddDayOrNull("note.opus"))
        assertNull(SourceDay.yyyymmddDayOrNull(""))
    }

    @Test
    fun `a leap day inside the window is a date`() {
        assertEquals(
            LocalDate.of(2028, 2, 29),
            SourceDay.yyyymmddDayOrNull("PTT-20280229-WA0007.opus"))
    }

    @Test
    fun `the day's UTC start is the stored form of a day-only origin`() {
        // Zone-independent by contract: a Rome-midnight encoding would
        // shift its DATE by one after any westward zone change, and the
        // day is the entire payload (the code-review finding on the first
        // draft's local-midnight form).
        assertEquals(
            java.time.Instant.parse("2026-12-09T00:00:00Z").toEpochMilli(),
            SourceDay.dayStartUtcMs(LocalDate.of(2026, 12, 9)))
        assertEquals(
            LocalDate.of(2026, 12, 9).atStartOfDay(java.time.ZoneOffset.UTC)
                .toInstant().toEpochMilli(),
            SourceDay.dayStartUtcMs(LocalDate.of(2026, 12, 9)))
    }
}
