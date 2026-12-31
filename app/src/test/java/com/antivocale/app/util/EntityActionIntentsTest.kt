package com.antivocale.app.util

import android.content.Intent
import android.net.Uri
import android.provider.CalendarContract
import com.antivocale.app.entities.EntityAction
import com.antivocale.app.testing.RepoFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.TimeZone

/**
 * TASK-1125 slice 3, criterion 6: every intent is a STANDARD form verified
 * against the current Android documentation (2026-12-31, the pages named on
 * the EntityActionIntents KDoc), and NONE of them may be ACTION_CALL, the
 * direct-call action that requires the CALL_PHONE permission. The manifest
 * pin closes the loop from the code side: this tranche must not touch the
 * declared permission set at all (the DeepLinkImportTest repo-file
 * convention; the source manifest is what this repo controls, flavor source
 * sets declare no permission of their own).
 */
@RunWith(RobolectricTestRunner::class)
class EntityActionIntentsTest {

    @Test
    fun `a timed event inserts into the calendar with both time extras`() {
        val intent = EntityActionIntents.toIntent(
            EntityAction.CalendarEvent(startMs = 1_767_145_200_000, endMs = 1_767_146_100_000, allDay = false))
        assertEquals(Intent.ACTION_INSERT, intent.action)
        assertEquals(CalendarContract.Events.CONTENT_URI, intent.data)
        // A timed mention is NOT all-day: the local millis pass through
        // untouched (the UTC-midnight conversion is all-day only).
        assertEquals(1_767_145_200_000, intent.getLongExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, -1))
        assertEquals(1_767_146_100_000, intent.getLongExtra(CalendarContract.EXTRA_EVENT_END_TIME, -1))
        assertFalse(intent.getBooleanExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, true))
    }

    private fun <T> withTimeZone(name: String, block: () -> T): T {
        val previous = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone(name))
        try {
            return block()
        } finally {
            TimeZone.setDefault(previous)
        }
    }

    private fun localMidnight(year: Int, month: Int, day: Int, zone: ZoneId): Long =
        LocalDate.of(year, month, day).atStartOfDay(zone).toInstant().toEpochMilli()

    private fun utcMidnight(year: Int, month: Int, day: Int): Long =
        LocalDate.of(year, month, day).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

    @Test
    fun `an all-day event carries utc midnights of the same calendar dates`() {
        // CalendarContract.Events ("Writing to Events"): "If allDay is set
        // to 1 eventTimezone must be \"UTC\" and the time must correspond
        // to a midnight boundary." Winter Rome: a local midnight is 23:00Z
        // of the previous day, and the intent must say the UTC midnight.
        withTimeZone("Europe/Rome") {
            val intent = EntityActionIntents.toIntent(
                EntityAction.CalendarEvent(
                    startMs = localMidnight(2026, 1, 10, ZoneId.of("Europe/Rome")),
                    endMs = localMidnight(2026, 1, 12, ZoneId.of("Europe/Rome")),
                    allDay = true))
            assertEquals(utcMidnight(2026, 1, 10), intent.getLongExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, -1))
            assertEquals(utcMidnight(2026, 1, 12), intent.getLongExtra(CalendarContract.EXTRA_EVENT_END_TIME, -1))
            assertTrue(intent.getBooleanExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, false))
        }
    }

    @Test
    fun `an all-day event in daylight saving time carries utc midnights`() {
        // Summer Rome: a local midnight is 22:00Z of the previous day, one
        // hour further from UTC than in winter, same conversion.
        withTimeZone("Europe/Rome") {
            val intent = EntityActionIntents.toIntent(
                EntityAction.CalendarEvent(
                    startMs = localMidnight(2026, 7, 5, ZoneId.of("Europe/Rome")),
                    endMs = null,
                    allDay = true))
            assertEquals(utcMidnight(2026, 7, 5), intent.getLongExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, -1))
            assertEquals(utcMidnight(2026, 7, 6), intent.getLongExtra(CalendarContract.EXTRA_EVENT_END_TIME, -1))
        }
    }

    @Test
    fun `an all-day event west of utc carries utc midnights`() {
        withTimeZone("America/New_York") {
            val intent = EntityActionIntents.toIntent(
                EntityAction.CalendarEvent(
                    startMs = localMidnight(2026, 1, 10, ZoneId.of("America/New_York")),
                    endMs = null,
                    allDay = true))
            assertEquals(utcMidnight(2026, 1, 10), intent.getLongExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, -1))
            assertEquals(utcMidnight(2026, 1, 11), intent.getLongExtra(CalendarContract.EXTRA_EVENT_END_TIME, -1))
        }
    }

    @Test
    fun `an all-day single day gains the next midnight as its exclusive end`() {
        // The Events insert rules require dtend for a non-recurring event
        // and the all-day end convention is exclusive (the next midnight),
        // so a mention that carried no end still ships the day-after
        // midnight: the event occupies exactly its day on any conforming
        // receiver. The pure entity keeps endMs null.
        withTimeZone("Europe/Rome") {
            val intent = EntityActionIntents.toIntent(
                EntityAction.CalendarEvent(
                    startMs = localMidnight(2026, 1, 10, ZoneId.of("Europe/Rome")),
                    endMs = null,
                    allDay = true))
            assertEquals(utcMidnight(2026, 1, 11), intent.getLongExtra(CalendarContract.EXTRA_EVENT_END_TIME, -1))
        }
    }

    @Test
    fun `a maps query views the documented encoded geo form`() {
        val intent = EntityActionIntents.toIntent(EntityAction.OpenMap(query = "Via Roma 12, Torino"))
        assertEquals(Intent.ACTION_VIEW, intent.action)
        // The exact percent-encoding the docs require ("all strings passed
        // in the geo URI must be encoded"), pinned as a literal so a change
        // of encoder cannot pass unnoticed.
        assertEquals(Uri.parse("geo:0,0?q=Via%20Roma%2012%2C%20Torino"), intent.data)
    }

    @Test
    fun `a phone dials through tel and never calls directly`() {
        val intent = EntityActionIntents.toIntent(EntityAction.DialPhoneNumber(number = "3351234567"))
        // ACTION_DIAL shows the number for the user to press Call;
        // ACTION_CALL would place the call and needs CALL_PHONE.
        assertEquals(Intent.ACTION_DIAL, intent.action)
        assertEquals(Uri.parse("tel:3351234567"), intent.data)
    }

    @Test
    fun `an email composes through the mailto scheme`() {
        val intent = EntityActionIntents.toIntent(EntityAction.WriteEmail(address = "nome@example.org"))
        assertEquals(Intent.ACTION_SENDTO, intent.action)
        assertEquals(Uri.parse("mailto:nome@example.org"), intent.data)
    }

    @Test
    fun `a url that already carries its scheme is viewed unchanged`() {
        val intent = EntityActionIntents.toIntent(EntityAction.OpenUrl(url = "https://esempio.org/pagina?x=1"))
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(Uri.parse("https://esempio.org/pagina?x=1"), intent.data)
    }

    @Test
    fun `a www url gains the https scheme the browser form requires`() {
        val intent = EntityActionIntents.toIntent(EntityAction.OpenUrl(url = "www.esempio.org/pagina"))
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(Uri.parse("https://www.esempio.org/pagina"), intent.data)
    }

    @Test
    fun `a host with a port and no scheme gains the https prefix`() {
        // The slice-3 coordinator finding: the old grammatical check read
        // the host prefix "example.com" as a scheme shape, so the port form
        // was fired as written and could not resolve anywhere. Only the
        // http and https schemes count; anything else is schemeless and
        // reaches the documented browser form through the https prefix.
        val intent = EntityActionIntents.toIntent(EntityAction.OpenUrl(url = "example.com:8080/x"))
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(Uri.parse("https://example.com:8080/x"), intent.data)
    }

    @Test
    fun `an http scheme is viewed unchanged whatever its letter case`() {
        val intent = EntityActionIntents.toIntent(EntityAction.OpenUrl(url = "HTTP://esempio.org"))
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(Uri.parse("HTTP://esempio.org"), intent.data)
    }

    @Test
    fun `a colon in the query does not masquerade as a scheme`() {
        // Uri.parse reads the substring before the FIRST colon as the scheme
        // with no validation (AOSP StringUri), so a timecode in the query
        // would look schemed and skip the prefix; the detection is
        // grammatical and this URL still reaches the browser form.
        val intent = EntityActionIntents.toIntent(
            EntityAction.OpenUrl(url = "www.esempio.org/video?t=12:30"))
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(Uri.parse("https://www.esempio.org/video?t=12:30"), intent.data)
    }

    @Test
    fun `no produced intent ever uses ACTION_CALL`() {
        val everyAction = listOf(
            EntityAction.CalendarEvent(startMs = 0, endMs = 1L, allDay = false),
            EntityAction.CalendarEvent(startMs = 0, endMs = null, allDay = true),
            EntityAction.OpenMap(query = "query"),
            EntityAction.DialPhoneNumber(number = "3351234567"),
            EntityAction.WriteEmail(address = "nome@example.org"),
            EntityAction.OpenUrl(url = "https://esempio.org"),
            EntityAction.OpenUrl(url = "www.esempio.org"),
        )
        // toIntent's when is exhaustive at compile time; this keeps the
        // SAMPLE list honest too, so a new variant cannot pass on a stale
        // set of examples.
        assertEquals(
            EntityAction::class.sealedSubclasses.toSet(),
            everyAction.map { it::class }.toSet())
        for (action in everyAction) {
            assertFalse(
                "ACTION_CALL requires the CALL_PHONE permission; dial instead",
                Intent.ACTION_CALL == EntityActionIntents.toIntent(action).action)
        }
    }

    @Test
    fun `the declared permission set is unchanged and carries no call permission`() {
        val manifest = RepoFiles.readText("src/main/AndroidManifest.xml")
        // Match the whole tag, then the name attribute wherever it sits, so
        // an entry whose first attribute is not the name cannot slip the gate.
        val declared = Regex("""<uses-permission\b[^>]*>""")
            .findAll(manifest)
            .mapNotNull { tag -> Regex("""android:name="([^"]+)"""").find(tag.value)?.groupValues?.get(1) }
            .toSet()
        assertEquals(
            "criterion 6: the entity intents add no permission (CALL_PHONE, the only one any " +
                "of these forms could need, is banned with ACTION_CALL), so the set stays exactly " +
                "the pre-slice one",
            setOf(
                "android.permission.READ_MEDIA_AUDIO",
                "android.permission.READ_EXTERNAL_STORAGE",
                "android.permission.FOREGROUND_SERVICE",
                "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
                "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
                "android.permission.POST_NOTIFICATIONS",
                "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
            ),
            declared)
        assertTrue("the mailto query the feedback row needs stays in place", "<data android:scheme=\"mailto\" />" in manifest)
    }
}
