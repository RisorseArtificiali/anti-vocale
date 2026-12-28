package com.antivocale.app.receiver

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.antivocale.app.data.VoiceNoteSource
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * TASK-1316 slice 2: the share path's origin decision table, pure over the
 * inputs the IO lane gathers (provider moment, display name, same-named
 * file in the granted voice-notes tree). The contract, AC#7/#8/#10: the
 * provider's own moment wins unchanged; day from the name when the provider
 * offers none; day AND time from the tree file's last-modified when the
 * same name is found there; a name-day/file-day mismatch keeps the name's
 * day and drops the time (a wrong hour is worse than none); nothing honest
 * answers None. A day-only value is the day's LOCAL MIDNIGHT (never a
 * fabricated hour: the flag suppresses the time at every render surface).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class ShareOriginTest {

    private val rome = ZoneId.of("Europe/Rome")
    private val name = "PTT-20261209-WA0001.opus"
    private val nameDay = LocalDate.of(2026, 12, 9)
    private val dayStartUtcMs = com.antivocale.app.util.SourceDay.dayStartUtcMs(LocalDate.of(2026, 12, 9))
    private val sameDayFileMs =
        LocalDate.of(2026, 12, 9).atTime(14, 32).atZone(rome).toInstant().toEpochMilli()
    private val otherDayFileMs =
        LocalDate.of(2026, 12, 24).atTime(9, 1).atZone(rome).toInstant().toEpochMilli()

    @Test
    fun `the provider's own moment wins unchanged, no tree consulted`() {
        assertEquals(
            ShareOrigin.Full(1_789_000_000_000L),
            ShareOrigin.resolve(1_789_000_000_000L, name, otherDayFileMs, rome))
    }

    @Test
    fun `a name day with no tree match is a day-only origin at local midnight`() {
        assertEquals(
            ShareOrigin.DayOnly(dayStartUtcMs),
            ShareOrigin.resolve(null, name, null, rome))
    }

    @Test
    fun `a tree file on the name's day gives day and time`() {
        assertEquals(
            ShareOrigin.Full(sameDayFileMs),
            ShareOrigin.resolve(null, name, sameDayFileMs, rome))
    }

    @Test
    fun `a day mismatch keeps the name's day and drops the hour`() {
        assertEquals(
            ShareOrigin.DayOnly(dayStartUtcMs),
            ShareOrigin.resolve(null, name, otherDayFileMs, rome))
    }

    @Test
    fun `a tree match without a name day still gives day and time`() {
        // AC#8's match arm is unconditional: the exact-name match is the
        // evidence; there is no name day to disagree with it.
        assertEquals(
            ShareOrigin.Full(otherDayFileMs),
            ShareOrigin.resolve(null, "audio_1234.ogg", otherDayFileMs, rome))
    }

    @Test
    fun `nothing honest answers None`() {
        assertEquals(ShareOrigin.None, ShareOrigin.resolve(null, "audio_1234.ogg", null, rome))
        assertEquals(ShareOrigin.None, ShareOrigin.resolve(null, null, null, rome))
        assertEquals(ShareOrigin.None, ShareOrigin.resolve(null, "PTT-20260230-WA0001.opus", null, rome))
    }

    @Test
    fun `the stored day is zone-independent, only the arbitration reads the zone`() {
        // The zone parameter arbitrates the FILE day only; the stored
        // day-only value is the day's UTC start whatever zone resolved it
        // (a travel-time zone change must never shift the rendered date).
        val utc = ZoneId.of("UTC")
        assertEquals(
            ShareOrigin.DayOnly(dayStartUtcMs), ShareOrigin.resolve(null, name, null, utc))
        assertEquals(
            ShareOrigin.DayOnly(dayStartUtcMs), ShareOrigin.resolve(null, name, null, rome))
    }

    // ---- the reader: the IO orchestration around the decision table ----

    private val whatsappUri: Uri =
        Uri.parse("content://com.whatsapp.provider.media/14/PTT-20261209-WA0001.opus")
    private val filesUri: Uri =
        Uri.parse("content://media/external/audio/media/42")

    @Test
    fun `the reader short-circuits on the provider moment without touching name or tree`() =
        runBlocking {
            var treeCalls = 0
            var nameCalls = 0
            val reader = ShareOriginReader(
                providerLastModified = { 1_789_000_000_000L },
                displayNameOf = { nameCalls++; null },
                sameNameFileMs = { _, _ -> treeCalls++; null },
            )
            assertEquals(ShareOrigin.Full(1_789_000_000_000L), reader.read(whatsappUri))
            assertEquals("the provider moment settles it: no name query", 0, nameCalls)
            assertEquals("the provider moment settles it: no tree walk", 0, treeCalls)
        }

    @Test
    fun `the reader consults only the sharing client's tree`() = runBlocking {
        val consulted = mutableListOf<VoiceNoteSource>()
        val reader = ShareOriginReader(
            providerLastModified = { null },
            displayNameOf = { name },
            sameNameFileMs = { source, displayName ->
                consulted.add(source)
                assertEquals("the tree walk gets the URI's display name verbatim", name, displayName)
                sameDayFileMs
            },
        )
        assertEquals(ShareOrigin.Full(sameDayFileMs), reader.read(whatsappUri))
        assertEquals(listOf(VoiceNoteSource.WHATSAPP), consulted)

        consulted.clear()
        // A non-messenger authority never reaches any client's tree; the
        // day still comes from the name (the Files-app share carries a
        // dated name here too).
        assertEquals(ShareOrigin.DayOnly(dayStartUtcMs), reader.read(filesUri))
    }

    @Test
    fun `a nameless provider miss answers None`() = runBlocking {
        val reader = ShareOriginReader(
            providerLastModified = { null },
            displayNameOf = { null },
            sameNameFileMs = { _, _ -> error("no name means no tree walk") },
        )
        assertEquals(ShareOrigin.None, reader.read(filesUri))
    }

    @Test
    fun `forShareAuthority derives the client from the package-derived prefix`() {
        // Live-proven on the phone (slice 1): com.whatsapp.provider.media.
        // The Business authority is derived, never observed: the prefix rule
        // covers both clients by construction.
        assertEquals(VoiceNoteSource.WHATSAPP,
            VoiceNoteSource.forShareAuthority("com.whatsapp.provider.media"))
        assertEquals(VoiceNoteSource.WHATSAPP_BUSINESS,
            VoiceNoteSource.forShareAuthority("com.whatsapp.w4b.provider.media"))
        assertNull(VoiceNoteSource.forShareAuthority("com.android.externalstorage.documents"))
        assertNull(VoiceNoteSource.forShareAuthority("media"))
        assertNull(VoiceNoteSource.forShareAuthority(null))
    }

    @Test
    fun `a day-only origin never renders an invented hour`() {
        // The stored ms of a day-only origin IS the day's UTC start by
        // construction; the honest check is that the decision never emits
        // a Full with a fabricated time when the inputs carried none.
        val decision = ShareOrigin.resolve(null, name, null, rome)
        assertTrue(decision is ShareOrigin.DayOnly)
        val ms = (decision as ShareOrigin.DayOnly).timestampMs
        assertEquals(
            "the day-only value is exactly the day's UTC start",
            0, Instant.ofEpochMilli(ms).atZone(ZoneId.of("UTC")).toLocalTime().toSecondOfDay())
        assertFalse("no provider or file moment was available to fabricate with", ms == sameDayFileMs)
    }
}
