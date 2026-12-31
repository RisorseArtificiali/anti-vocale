package com.antivocale.app.entities

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale

/**
 * TASK-1125 tranche 6: the chip label is the RESOLVED VALUE (the TASK-1403
 * variant-A decision), formatted in the app locale. Every shape below is
 * pinned as a literal so a formatter drift (a locale format swap, a dropped
 * time on an all-day mention) fails loudly; the zone is a parameter because
 * the label must render in the same zone the resolution ran in.
 */
class EntityChipFormatterTest {

    private val zone = ZoneId.of("Europe/Rome")

    private fun entity(
        type: EntityType,
        dateTime: ResolvedDateTime? = null,
        normalized: String? = null,
        covered: String = "copertura",
    ): ExtractedEntity =
        ExtractedEntity.create(
            transcript = covered,
            start = 0,
            end = covered.length,
            type = type,
            normalizedValue = normalized,
            dateTime = dateTime,
        )!!

    @Test
    fun `a timed point renders the short date with the clock time`() {
        // Friday 1 January 2027, 17:00 Rome: the mockup's shape (ven 1 gen, 17:00).
        val start = java.time.ZonedDateTime.of(2027, 1, 1, 17, 0, 0, 0, zone).toInstant().toEpochMilli()
        val label = EntityChipFormatter.label(
            entity(EntityType.DATE_TIME, dateTime = ResolvedDateTime(start, null, hasExplicitTime = true)),
            zone, Locale.ITALIAN,
        )
        assertEquals("ven 1 gen, 17:00", label)
    }

    @Test
    fun `an all-day mention renders the date with no time`() {
        val start = java.time.ZonedDateTime.of(2026, 12, 31, 0, 0, 0, 0, zone).toInstant().toEpochMilli()
        val label = EntityChipFormatter.label(
            entity(EntityType.DATE_TIME, dateTime = ResolvedDateTime(start, null, hasExplicitTime = false)),
            zone, Locale.ITALIAN,
        )
        assertEquals("gio 31 dic", label)
    }

    @Test
    fun `a same-day interval joins the two clock times`() {
        val start = java.time.ZonedDateTime.of(2027, 1, 4, 10, 0, 0, 0, zone).toInstant().toEpochMilli()
        val end = java.time.ZonedDateTime.of(2027, 1, 4, 12, 0, 0, 0, zone).toInstant().toEpochMilli()
        val label = EntityChipFormatter.label(
            entity(EntityType.DATE_TIME, dateTime = ResolvedDateTime(start, end, hasExplicitTime = true)),
            zone, Locale.ITALIAN,
        )
        assertEquals("lun 4 gen, 10:00\u201312:00", label)
    }

    @Test
    fun `a timed interval across midnight carries both dates and both times`() {
        // The midnight-crossing time span the grammar really produces (tra
        // le dieci e la mezzanotte): the end lands on the next calendar day,
        // so both dates carry their own clock time.
        val start = java.time.ZonedDateTime.of(2027, 1, 4, 10, 0, 0, 0, zone).toInstant().toEpochMilli()
        val end = java.time.ZonedDateTime.of(2027, 1, 5, 0, 0, 0, 0, zone).toInstant().toEpochMilli()
        val label = EntityChipFormatter.label(
            entity(EntityType.DATE_TIME, dateTime = ResolvedDateTime(start, end, hasExplicitTime = true)),
            zone, Locale.ITALIAN,
        )
        assertEquals("lun 4 gen, 10:00\u2013mar 5 gen, 00:00", label)
    }

    @Test
    fun `la settimana prossima renders both days from the real sentence and the calendar keeps the exclusive end`() {
        // Tranche 6b defect C: the week is a DAY-LEVEL interval, and the old
        // test modeled it with hasExplicitTime = true, a shape the grammar
        // never produces for a week. This pin starts from the real sentence
        // through the shipped grammar at the corpus reference (Wednesday
        // 2026-12-30): the label shows the start and the last INCLUDED day,
        // while the calendar action keeps its UNCHANGED exclusive end (the
        // zone-local midnights slice 3 ships; whether all-day extras should
        // carry UTC midnights per the CalendarContract convention is the
        // tracked follow-up, not this tranche's change).
        val extracted = ItalianTranscriptGrammar.extractEntities(
            "Ci sentiamo la settimana prossima.",
            Ac1Reference.context(),
        )
        val week = extracted.single()
        assertEquals("lun 4 gen\u2013dom 10 gen", EntityChipFormatter.label(week, zone, Locale.ITALIAN))
        val action = EntityActions.forEntity(week) as EntityAction.CalendarEvent
        assertEquals(
            java.time.ZonedDateTime.of(2027, 1, 4, 0, 0, 0, 0, zone).toInstant().toEpochMilli(),
            action.startMs,
        )
        assertEquals(
            java.time.ZonedDateTime.of(2027, 1, 11, 0, 0, 0, 0, zone).toInstant().toEpochMilli(),
            action.endMs,
        )
        assertEquals(true, action.allDay)
    }

    @Test
    fun `a contact entity renders its normalized value`() {
        assertEquals("3351234567", EntityChipFormatter.label(
            entity(EntityType.PHONE, normalized = "3351234567", covered = "335 1234567"),
            zone, Locale.ITALIAN))
        assertEquals("info@example.org", EntityChipFormatter.label(
            entity(EntityType.EMAIL, normalized = "info@example.org", covered = "info chiocciola esempio punto org"),
            zone, Locale.ITALIAN))
        assertEquals("https://www.example.org", EntityChipFormatter.label(
            entity(EntityType.URL, normalized = "https://www.example.org", covered = "www.example.org"),
            zone, Locale.ITALIAN))
    }

    @Test
    fun `an address renders the covered text as written`() {
        assertEquals("Via Garibaldi 12", EntityChipFormatter.label(
            entity(EntityType.ADDRESS, covered = "Via Garibaldi 12"),
            zone, Locale.ITALIAN))
    }

    @Test
    fun `the locale drives the month and weekday spellings`() {
        val start = java.time.ZonedDateTime.of(2027, 1, 1, 17, 0, 0, 0, zone).toInstant().toEpochMilli()
        val label = EntityChipFormatter.label(
            entity(EntityType.DATE_TIME, dateTime = ResolvedDateTime(start, null, hasExplicitTime = true)),
            zone, Locale.ENGLISH,
        )
        assertEquals("Fri 1 Jan, 17:00", label)
    }

    @Test
    fun `a utc-offset zone renders the same instant on its own calendar day`() {
        // 2027-01-01 01:30 Rome is still 2026-12-31 west of it: the zone is
        // a parameter and the label follows it, never the device default.
        val start = java.time.ZonedDateTime.of(2027, 1, 1, 1, 30, 0, 0, zone).toInstant().toEpochMilli()
        val label = EntityChipFormatter.label(
            entity(EntityType.DATE_TIME, dateTime = ResolvedDateTime(start, null, hasExplicitTime = true)),
            ZoneOffset.ofHours(-5), Locale.ITALIAN,
        )
        assertEquals("gio 31 dic, 19:30", label)
    }
}
