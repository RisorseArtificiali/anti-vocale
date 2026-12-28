package com.antivocale.app.util

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1316 slice 2: the auto-save filename's timestamp leg, AC#9's
 * filename surface. A day-only origin names the file with the DAY alone
 * (no _HHmm tail: no invented hour, never midnight); a full origin keeps
 * the TASK-1040 day_time stamp byte-for-byte; no origin keeps the save
 * clock exactly as before.
 */
class TranscriptFileSaverOriginStampTest {

    /** 2026-12-09T12:00:00Z: the same calendar day in every zone from
     *  UTC-12 to UTC+11 (the host runs Europe/Rome). */
    private val dayStampMs = Instant.parse("2026-12-09T12:00:00Z").toEpochMilli()
    private val fullStampMs = Instant.parse("2026-12-09T14:32:00Z").toEpochMilli()

    @Test
    fun `a day-only origin stamps the day alone, with no time tail`() {
        val stamp = autoSaveTimestampStamp(dayStampMs, dayOnly = true)
        assertTrue("the day-only stamp is the bare date: $stamp",
            Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(stamp))
        // The day is read in UTC (the stored value is the day's UTC
        // start): the stamp must not shift with the device zone.
        assertEquals(
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd")
                .format(java.time.Instant.ofEpochMilli(dayStampMs)
                    .atZone(ZoneId.of("UTC"))),
            stamp)
    }

    @Test
    fun `a full origin keeps the day_time stamp`() {
        val stamp = autoSaveTimestampStamp(fullStampMs, dayOnly = false)
        assertTrue("the full stamp is date underscore time: $stamp",
            Regex("^\\d{4}-\\d{2}-\\d{2}_\\d{4}$").matches(stamp))
    }

    @Test
    fun `no origin stamps with the save clock`() {
        val now = Instant.parse("2026-12-28T09:15:00Z").toEpochMilli()
        val stamp = autoSaveTimestampStamp(null, dayOnly = false, nowMs = now)
        assertTrue(Regex("^\\d{4}-\\d{2}-\\d{2}_\\d{4}$").matches(stamp))
        // A null origin with a stray true flag still cannot invent an
        // hour: the flag only ever REMOVES the time leg.
        val dayOnlyNoOrigin = autoSaveTimestampStamp(null, dayOnly = true, nowMs = now)
        assertFalse("no origin means no _HHmm tail under any flag", dayOnlyNoOrigin.contains("_"))
    }
}
