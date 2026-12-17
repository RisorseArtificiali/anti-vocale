package com.antivocale.app.ui

import android.os.Build
import com.antivocale.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** TASK-1201: the reading-mode enum's resolution and its API gate. */
class ReadingModeTest {

    @Test
    fun `unknown names resolve to the notification default`() {
        // Maintainer decision 2026-12-17: the reading surfaces are opt-in,
        // so unset/corrupted values resolve to the pre-1200 app launch.
        assertEquals(ReadingMode.NOTIFICATION, ReadingMode.fromName(null))
        assertEquals(ReadingMode.NOTIFICATION, ReadingMode.fromName(""))
        assertEquals(ReadingMode.NOTIFICATION, ReadingMode.fromName("HISTORICAL"))
    }

    @Test
    fun `every mode round-trips through its stored name`() {
        // An explicit post-gate sdk: a plain JVM test reads SDK_INT as 0,
        // where BUBBLE legitimately resolves to SHEET.
        ReadingMode.entries.forEach { mode ->
            assertEquals(mode, ReadingMode.fromName(mode.name, Build.VERSION_CODES.S))
        }
    }

    @Test
    fun `bubble joins the offered set at the conversation-shortcut gate`() {
        assertTrue(ReadingMode.bubbleAvailableAt(Build.VERSION_CODES.S))
        assertFalse(ReadingMode.bubbleAvailableAt(Build.VERSION_CODES.S - 1))
        assertTrue(ReadingMode.offeredAt(Build.VERSION_CODES.S).contains(ReadingMode.BUBBLE))
        assertTrue(ReadingMode.offeredAt(33).contains(ReadingMode.BUBBLE))
    }

    @Test
    fun `bubble is not offered below the gate`() {
        val preGate = ReadingMode.offeredAt(Build.VERSION_CODES.S - 1)
        assertFalse(preGate.contains(ReadingMode.BUBBLE))
        assertEquals(listOf(ReadingMode.NOTIFICATION, ReadingMode.SHEET), preGate)
    }

    @Test
    fun `a stored bubble resolves to the sheet below the gate`() {
        // The one degrade point: every consumer reads fromName, so the
        // notification builder, the repost, and the settings display all
        // see SHEET for a stored BUBBLE on a pre-conversation-shortcut
        // device (a fourth Robolectric SDK config would re-open the
        // TASK-972 fork accumulation, so the gate pins here instead).
        assertEquals(ReadingMode.SHEET, ReadingMode.fromName("BUBBLE", Build.VERSION_CODES.S - 1))
        assertEquals(ReadingMode.SHEET, ReadingMode.fromName("BUBBLE", 30))
        assertEquals(ReadingMode.BUBBLE, ReadingMode.fromName("BUBBLE", Build.VERSION_CODES.S))
    }

    @Test
    fun `every mode has a display resource`() {
        ReadingMode.entries.forEach { mode ->
            assertTrue(mode.nameRes != 0)
        }
        assertEquals(R.string.reading_mode_option_bubble, ReadingMode.BUBBLE.nameRes)
    }
}
