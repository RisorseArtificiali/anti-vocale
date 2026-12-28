package com.antivocale.app.util

import java.time.DateTimeException
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * TASK-1316 slice 2: the day a shared file's NAME carries. WhatsApp names
 * its voice notes PTT-YYYYMMDD-WANNNNN.opus, and the WhatsApp share URI
 * offers no date column at all (the slice-1 live proof: exactly
 * _display_name and _size), so the name's date run is the only day the
 * source honestly exposes. The parser is the ONE implementation (the
 * debug probe's slice-1 twin delegates here): an 8-digit run that is a
 * real calendar date in 2000..2099, the first such run, never the name
 * itself.
 *
 * The day's stored form is its UTC START, a zone-independent encoding of
 * the calendar day: render surfaces read it back in UTC (code-review
 * finding: a local-midnight encoding shifts its DATE by one after any
 * westward zone change, and the day is the entire payload of a day-only
 * origin; no released build ever persisted the earlier convention).
 */
object SourceDay {

    /** The first 8-digit run that is a real date in 2000..2099, or null. */
    fun yyyymmddDayOrNull(displayName: String): LocalDate? {
        for (match in Regex("\\d{8}").findAll(displayName)) {
            val digits = match.value
            val year = digits.substring(0, 4).toInt()
            if (year !in 2000..2099) continue
            try {
                return LocalDate.of(year, digits.substring(4, 6).toInt(), digits.substring(6, 8).toInt())
            } catch (_: DateTimeException) {
                continue
            }
        }
        return null
    }

    /** The day's UTC start: the stored form of a day-only origin. */
    fun dayStartUtcMs(day: LocalDate): Long =
        day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
}
