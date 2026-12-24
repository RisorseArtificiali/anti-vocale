package com.antivocale.app.ui

import android.app.NotificationManager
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

    // TASK-1221: the reading-mode picker's bubble-gate hint. The constants
    // are the framework's own (compile-time inlined from android.jar:
    // NONE=0, ALL=1, SELECTED=2, read from the android-36 jar), so the
    // pinned arms speak the system's vocabulary, not local stand-ins.

    @Test
    fun `the hint belongs to the bubble mode alone`() {
        // A closed gate under the other modes is their normal state, not
        // something to warn about.
        ReadingMode.entries.filter { it != ReadingMode.BUBBLE }.forEach { mode ->
            assertFalse(
                ReadingMode.bubbleGateHintVisible(
                    mode, false, NotificationManager.BUBBLE_PREFERENCE_NONE, Build.VERSION_CODES.S))
        }
    }

    @Test
    fun `the hint stays off below the conversation-shortcut gate`() {
        // Below API 31 the gate reads do not exist (areBubblesEnabled and
        // getBubblePreference are both API 31), so the level cannot tell
        // and there is no hint, whatever values a caller passes.
        assertFalse(
            ReadingMode.bubbleGateHintVisible(
                ReadingMode.BUBBLE, false, NotificationManager.BUBBLE_PREFERENCE_NONE, Build.VERSION_CODES.S - 1))
        assertFalse(ReadingMode.bubbleGateHintVisible(ReadingMode.BUBBLE, false, null, 30))
    }

    @Test
    fun `a positively closed gate shows the hint`() {
        // The two detectable gates: the feature-level read and the app
        // preference. Either one closing is enough to guide the user.
        assertTrue(
            ReadingMode.bubbleGateHintVisible(
                ReadingMode.BUBBLE, false, NotificationManager.BUBBLE_PREFERENCE_ALL, Build.VERSION_CODES.S))
        assertTrue(
            ReadingMode.bubbleGateHintVisible(
                ReadingMode.BUBBLE, true, NotificationManager.BUBBLE_PREFERENCE_NONE, Build.VERSION_CODES.S))
        assertTrue(
            // SELECTED is closed for the automatic path: only ALL floats a
            // result without the user first tapping the shade's bubble
            // affordance.
            ReadingMode.bubbleGateHintVisible(
                ReadingMode.BUBBLE, true, NotificationManager.BUBBLE_PREFERENCE_SELECTED, Build.VERSION_CODES.S))
    }

    @Test
    fun `an open gate hides the hint`() {
        assertFalse(
            ReadingMode.bubbleGateHintVisible(
                ReadingMode.BUBBLE, true, NotificationManager.BUBBLE_PREFERENCE_ALL, Build.VERSION_CODES.S))
        assertFalse(
            ReadingMode.bubbleGateHintVisible(
                ReadingMode.BUBBLE, true, NotificationManager.BUBBLE_PREFERENCE_ALL, 33))
    }

    @Test
    fun `a failed read never shows the hint`() {
        // Nulls mean the read threw at the call site: the hint waits for
        // the system to positively say closed, never for a guess.
        assertFalse(
            ReadingMode.bubbleGateHintVisible(ReadingMode.BUBBLE, null, null, Build.VERSION_CODES.S))
        assertFalse(
            ReadingMode.bubbleGateHintVisible(
                ReadingMode.BUBBLE, null, NotificationManager.BUBBLE_PREFERENCE_ALL, Build.VERSION_CODES.S))
        // A feature read that DID land still decides on its own.
        assertTrue(
            ReadingMode.bubbleGateHintVisible(
                ReadingMode.BUBBLE, false, null, Build.VERSION_CODES.S))
    }

    @Test
    fun `only the all preference counts as open`() {
        // A value the app does not recognize (a future OS revision) is
        // not the proven-open answer, so the hint shows rather than
        // promising a bubble the gates may block.
        assertTrue(
            ReadingMode.bubbleGateHintVisible(
                ReadingMode.BUBBLE, true, 99, Build.VERSION_CODES.S))
    }
}
