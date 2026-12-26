package com.antivocale.app.ui

import com.antivocale.app.testing.RepoFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1159: pins the uiautomator tag literals. The consumers are external
 * device scripts (uiautomator resource ids), so a rename breaks them with no
 * compile-time signal; this test is the CI tripwire, the repo's convention
 * for contract literals (AppNavigationTest, BackendRegistryTest). The
 * formats, not the values: the id suffix rides each row/card.
 *
 * TASK-1159 slice C: the dialog roots compose their own windows, so no JVM
 * test can reach them; beside the literal pins, the wiring test scans the
 * production sources the way TestSpiConformanceTest pins receiver wiring
 * (the same silent-drift class: a tag dropped from a dialog root leaves
 * the literal pins green while the device dump loses the id).
 */
class TestTagContractTest {

    @Test
    fun `history tab tag formats are stable`() {
        assertEquals("history_row_%s", TestTags.HISTORY_ROW)
        assertEquals("history_transcript_%s", TestTags.HISTORY_TRANSCRIPT)
        assertEquals("history_summary_%s", TestTags.HISTORY_SUMMARY)
        assertEquals("history_playback_%s", TestTags.HISTORY_PLAYBACK)
        assertEquals("history_skip_%s", TestTags.HISTORY_SKIP)
        assertEquals("history_speed_%s", TestTags.HISTORY_SPEED)
        assertEquals("history_search_field", TestTags.HISTORY_SEARCH_FIELD)
        assertEquals("history_empty_state", TestTags.HISTORY_EMPTY_STATE)
    }

    @Test
    fun `models tab tag formats are stable`() {
        assertEquals("model_card_%s_%s", TestTags.MODEL_CARD)
        assertEquals("model_recovery_banner", TestTags.MODEL_RECOVERY_BANNER)
    }

    @Test
    fun `dialog root tags are stable`() {
        assertEquals("dialog_long_audio_warning", TestTags.DIALOG_LONG_AUDIO_WARNING)
        assertEquals("dialog_duplicate_found", TestTags.DIALOG_DUPLICATE_FOUND)
        assertEquals("dialog_delete_confirm", TestTags.DIALOG_DELETE_CONFIRM)
        assertEquals("dialog_delete_blocked", TestTags.DIALOG_DELETE_BLOCKED)
        assertEquals("dialog_clear_history", TestTags.DIALOG_CLEAR_HISTORY)
        assertEquals("dialog_share_format", TestTags.DIALOG_SHARE_FORMAT)
        assertEquals("dialog_voices", TestTags.DIALOG_VOICES)
    }

    @Test
    fun `dialog tap-anchor tag formats are stable`() {
        assertEquals("history_voices_chip_%s", TestTags.HISTORY_VOICES_CHIP)
        assertEquals("history_identify_speakers_%s", TestTags.HISTORY_IDENTIFY_SPEAKERS)
        assertEquals("speaker_sensitivity_%s", TestTags.SPEAKER_SENSITIVITY_CHIP)
    }

    @Test
    fun `onboarding tour tag formats are stable`() {
        assertEquals("tour_card_%s", TestTags.TOUR_CARD)
        assertEquals("tour_next_%s", TestTags.TOUR_NEXT)
        assertEquals("tour_skip_%s", TestTags.TOUR_SKIP)
        // The discriminator is the step's reveal key minus its prefix, so
        // the tag vocabulary and the Reveal keys cannot drift apart.
        assertEquals("tour_card_welcome", TestTags.tourCard("tour_welcome"))
        assertEquals("tour_next_reading_mode", TestTags.tourNext("tour_reading_mode"))
        assertEquals("tour_skip_models_tab", TestTags.tourSkip("tour_models_tab"))
        // The derivation's precondition, pinned enum-wide: a future key
        // without the prefix would silently derive a COLLIDING tag
        // (removePrefix no-ops and the full key rides the %s), and the
        // hand-picked samples above would stay green while a device script
        // tapped the wrong step.
        for (step in com.antivocale.app.ui.onboarding.TourStep.entries) {
            assertTrue(
                "TourStep key '${step.key}' must start with the tour_ prefix " +
                    "(the tag derivation strips it)",
                step.key.startsWith(TestTags.TOUR_KEY_PREFIX))
        }
    }

    /** The ONE repo-file locator (TASK-818): no private root discovery. */
    private fun src(relative: String): String =
        RepoFiles.readText("src/main/java/com/antivocale/app/$relative")

    private fun assertTagged(source: String, needle: String, file: String) {
        assertTrue(
            "$file no longer wires $needle (a dump would lose the id)",
            source.contains(needle))
    }

    /**
     * The dialog windows cannot be composed under the JVM suite, so the
     * wiring is pinned on the sources (TestSpiConformanceTest's precedent):
     * every tagged root must still carry its tag through dialogRootTag,
     * and every anchor its testTag, or the device dump silently loses the
     * id while the literal pins above stay green.
     */
    @Test
    fun `dialog roots and anchors still carry their tags`() {
        assertTagged(
            src("ui/dialogs/LongAudioWarningDialog.kt"),
            "dialogRootTag(TestTags.DIALOG_LONG_AUDIO_WARNING)",
            "LongAudioWarningDialog.kt")
        assertTagged(
            src("ui/dialogs/DuplicateFoundDialog.kt"),
            "dialogRootTag(TestTags.DIALOG_DUPLICATE_FOUND)",
            "DuplicateFoundDialog.kt")
        val deleteDialogs = src("ui/components/ModelDialogs.kt")
        assertTagged(
            deleteDialogs, "dialogRootTag(TestTags.DIALOG_DELETE_CONFIRM)", "ModelDialogs.kt")
        assertTagged(
            deleteDialogs, "dialogRootTag(TestTags.DIALOG_DELETE_BLOCKED)", "ModelDialogs.kt")
        val history = src("ui/tabs/HistoryTab.kt")
        assertTagged(history, "dialogRootTag(TestTags.DIALOG_CLEAR_HISTORY)", "HistoryTab.kt")
        assertTagged(history, "dialogRootTag(TestTags.DIALOG_SHARE_FORMAT)", "HistoryTab.kt")
        assertTagged(history, "dialogRootTag(TestTags.DIALOG_VOICES)", "HistoryTab.kt")
        assertTagged(history, "TestTags.historyVoicesChip(", "HistoryTab.kt")
        assertTagged(history, "TestTags.historyIdentifySpeakers(", "HistoryTab.kt")
        assertTagged(
            src("ui/screens/SpeakerSettingsScreen.kt"),
            "TestTags.speakerSensitivityChip(",
            "SpeakerSettingsScreen.kt")
        // The resource-id flag rides the root's own gate: release composes
        // no config node, the MainActivity convention.
        assertTagged(
            src("ui/TestTags.kt"), "if (BuildConfig.DEBUG)", "TestTags.kt")
    }

    /**
     * The tour card cannot be composed under the JVM suite either (the
     * Reveal overlay lives in MainScreen), so its wiring is pinned on the
     * source like the dialog roots above: both card types ride the ONE
     * scaffold, so a dropped tag there loses every step's ids at once.
     */
    @Test
    fun `tour card scaffold still carries its tags`() {
        val tour = src("ui/onboarding/WelcomeTour.kt")
        assertTagged(tour, "TestTags.tourCard(", "WelcomeTour.kt")
        assertTagged(tour, "TestTags.tourNext(", "WelcomeTour.kt")
        assertTagged(tour, "TestTags.tourSkip(", "WelcomeTour.kt")
    }
}
