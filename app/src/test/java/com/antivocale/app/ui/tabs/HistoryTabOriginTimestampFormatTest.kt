package com.antivocale.app.ui.tabs

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.antivocale.app.R
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Calendar
import java.util.Date
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * TASK-1316 slice 2: the History detail's origin line, AC#9's render
 * surface. A day-only origin renders a DATE without a time (never 00:00,
 * never an invented hour); a full origin keeps the TASK-1040 Today-time /
 * month-day-time form byte-for-byte.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class HistoryTabOriginTimestampFormatTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val zone: ZoneId = ZoneId.systemDefault()

    private fun at(day: LocalDate, hour: Int, minute: Int): Long =
        day.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

    private fun sameCalendarDay(ms: Long, other: Long): Boolean {
        val a = Calendar.getInstance().apply { time = Date(ms) }
        val b = Calendar.getInstance().apply { time = Date(other) }
        return a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR) &&
            a.get(Calendar.YEAR) == b.get(Calendar.YEAR)
    }

    @Test
    fun `a full origin today renders Today with the time (unchanged TASK-1040 form)`() {
        val now = System.currentTimeMillis()
        // One hour ago, clamped to the local day start: "same day by
        // construction" is false without the clamp when the test runs in
        // the first hour after local midnight (TASK-1348's flake window).
        val then = maxOf(
            now - 3_600_000L,
            java.time.LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli())
        org.junit.Assert.assertTrue("fixture must be same-day", sameCalendarDay(now, then))
        assertEquals(
            context.getString(R.string.today) + " " + SimpleDateFormat("HH:mm", locale()).format(Date(then)),
            formatFullTimestamp(then, context, dayOnly = false))
    }

    @Test
    fun `a full origin on an older day renders month day comma time (unchanged)`() {
        val then = at(LocalDate.now(zone).minusDays(40), 14, 32)
        assertEquals(
            SimpleDateFormat("MMM d, HH:mm", locale()).format(Date(then)),
            formatFullTimestamp(then, context, dayOnly = false))
    }

    @Test
    fun `a day-only origin renders the date with no time`() {
        val storedDay = com.antivocale.app.util.SourceDay.dayStartUtcMs(LocalDate.now(zone).minusDays(40))
        val rendered = formatFullTimestamp(storedDay, context, dayOnly = true)
        // The expected form reads the stored instant in UTC too: the day
        // must render as stored whatever the device zone is.
        val expected = SimpleDateFormat("MMM d", locale())
            .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
            .format(Date(storedDay))
        assertEquals(expected, rendered)
        assertFalse("a day-only origin never shows an hour", rendered.contains(":"))
    }

    @Test
    fun `a day-only origin today renders Today alone, no hour`() {
        val now = System.currentTimeMillis()
        val todayStored = com.antivocale.app.util.SourceDay.dayStartUtcMs(LocalDate.now(zone))
        org.junit.Assert.assertTrue(sameCalendarDay(now, todayStored))
        val rendered = formatFullTimestamp(todayStored, context, dayOnly = true)
        assertEquals(context.getString(R.string.today), rendered)
        assertFalse(rendered.contains(":"))
    }

    @Test
    fun `a day-only origin stored at the day's UTC start never leaks the midnight digits`() {
        // The stored value of a day-only origin IS the day's UTC start by
        // contract; the render shows the date and never a colon, at the
        // start or an hour into the stored day.
        val day = LocalDate.now(zone).minusDays(3)
        val dayStart = com.antivocale.app.util.SourceDay.dayStartUtcMs(day)
        assertFalse(formatFullTimestamp(dayStart, context, dayOnly = true).contains(":"))
        assertFalse(
            formatFullTimestamp(dayStart + 3_600_000L, context, dayOnly = true).contains(":"))
    }

    private fun locale() = context.resources.configuration.locales.get(0)
}
