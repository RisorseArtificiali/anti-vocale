package com.antivocale.app.ui

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.antivocale.app.R
import com.antivocale.app.ui.AppNavigation
import com.antivocale.app.ui.components.WhatsNewDialog
import com.antivocale.app.util.RegisterComponentActivityRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean

/**
 * TASK-1212: the What's-New deep links are a release-authoring artifact
 * (written in the same sitting as the version's notes), so the mapping
 * itself is pinned here: an accidental edit, a destination key that
 * falls out of the navigation catalogs, or a label resource that stops
 * existing must fail loudly, not navigate nowhere at release time.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class WhatsNewLinksTest {

    @get:Rule(order = 0)
    val registerComponentActivityRule = RegisterComponentActivityRule()

    @get:Rule(order = 1)
    val compose = createComposeRule()

    @Test
    fun `the 1_19_1 seed links the three configurable features`() {
        val links = WhatsNewLinks.forVersion("1.19.1")

        assertEquals(3, links.size)
        val destinations = links.map { it.destination }
        assertTrue(
            AppNavigation.Destination.SettingsSection("transcription") in destinations)
        assertTrue(
            AppNavigation.Destination.SettingsSubPage(
                AppNavigation.SUBPAGE_KEY_VOICE_NOTES) in destinations)
        assertTrue(
            AppNavigation.Destination.SettingsSection("feedback") in destinations)
        // Every destination key must be one the navigation catalogs know:
        // a typo here would route nowhere, silently (the export key's
        // KDoc warns about exactly this class). No else arm: Destination
        // is sealed, so the compiler forces every subtype to be pinned
        // here the moment a link starts using one.
        destinations.forEach { dest ->
            when (dest) {
                is AppNavigation.Destination.SettingsSection ->
                    assertTrue(dest.key in AppNavigation.SECTION_KEYS)
                is AppNavigation.Destination.SettingsSubPage ->
                    assertTrue(dest.key in AppNavigation.SUBPAGE_KEYS)
                is AppNavigation.Destination.SettingsRow ->
                    assertTrue(dest.key in AppNavigation.ROW_KEYS)
                // No link uses these today; a future one that does must
                // decide what its validity pin is (deliberate edit).
                is AppNavigation.Destination.Tab ->
                    org.junit.Assert.fail("unexpected Tab destination in links")
                is AppNavigation.Destination.ModelTarget ->
                    org.junit.Assert.fail("unexpected ModelTarget destination in links")
                is AppNavigation.Destination.HistoryRow ->
                    org.junit.Assert.fail("unexpected HistoryRow destination in links")
                is AppNavigation.Destination.ModelCard ->
                    org.junit.Assert.fail("unexpected ModelCard destination in links")
            }
        }
        // The labels are the target surfaces' own titles: they exist as
        // resources and are already localized in every locale.
        assertEquals(
            listOf(
                R.string.reading_mode_title,
                R.string.voice_note_settings_title,
                R.string.settings_replay_tour,
            ),
            links.map { it.labelRes },
        )
    }

    @Test
    fun `a snapshot dev build matches its base version`() {
        assertEquals(
            WhatsNewLinks.forVersion("1.19.1"),
            WhatsNewLinks.forVersion("1.19.1-SNAPSHOT"),
        )
    }

    @Test
    fun `an unknown version renders the plain dialog`() {
        assertTrue(WhatsNewLinks.forVersion("0.1.0").isEmpty())
    }

    @Test
    fun `tapping a link reports its destination`() {
        val reported = AtomicBoolean(false)
        compose.setContent {
            WhatsNewDialog(
                notes = listOf("• bullet one"),
                onDismiss = {},
                links = WhatsNewLinks.forVersion("1.19.1"),
                onOpenLink = { dest ->
                    if (dest is AppNavigation.Destination.SettingsSection &&
                        dest.key == "transcription") {
                        reported.set(true)
                    }
                },
            )
        }
        // The label is the reading-mode card's own localized title
        // (Robolectric runs the en defaults).
        compose.onNodeWithText("Open results from notifications").performClick()
        compose.runOnIdle { assertTrue(reported.get()) }
    }
}
