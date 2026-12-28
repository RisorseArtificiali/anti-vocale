package com.antivocale.app.data

import android.app.Application
import com.antivocale.app.byteman.BytemanSandboxRunner
import com.antivocale.app.testing.TempDataStoreRule
import com.antivocale.app.transcription.BuiltInBackendIds
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * TASK-1329: the writer-side structural pin of the refinement-pin scrub's
 * read-then-write race, in the 1322 single-branch form. The two-step shape
 * the fix removed lived in the shared extension: read
 * refinementModelBackendId.first() (answered synchronously by the flow's
 * onStart cache seed), then an unconditional saveRefinementModelBackendId("")
 * in a SECOND DataStore edit. A pin the user switched between the two steps
 * was wiped by the unconditional clear: the two-pass accurate side silently
 * fell back to inherit-active. The behavioral race cannot be reproduced
 * deterministically from test code (the read and the clear sit in one
 * coroutine resumption with no suspension point between them, so staging
 * the interleave would need a park, the shape TASK-1322 retired); the fix
 * closes the window BY CONSTRUCTION instead, riding the compare inside the
 * ONE edit transform the store's single actor applies.
 *
 * The pin proves that STRUCTURALLY. The CANARY fires at the scrub member's
 * edit INVOKE, a join point that exists on every tree that has the fix
 * (edit is a non-inline suspend extension, so the invoke stays in the
 * member's frame however the body is shaped): the test asserts it FIRED,
 * so a dead agent or dead rule text is a failure, never a mute pass. The
 * WINDOW flags fire at the gap's join points of the two frames a
 * regression could rebuild the pair in: the OLD flag at
 * saveRefinementModelBackendId in the historical extension's frame (the
 * red this class shows on the reverted production tree, where the plain
 * scrub call itself makes it fire), and the MEMBER flag at first in the
 * member's own frame (a pair rebuilt inside it). Both must stay SILENT.
 * Declared limitation, same as the 1322 pins: a pair rebuilt inside a
 * private helper frame stays mute. No park and no waitFor: on the reverted
 * tree the old flag fires within the plain scrub and the test fails in
 * milliseconds. Each test prints a [byteman-branch] marker line with the
 * observed canary/window states, so the run's XMLs carry what actually
 * fired.
 */
@RunWith(BytemanSandboxRunner::class)
@Config(application = Application::class)
class PreferencesManagerRefinementPinWindowBytemanTest {

    private companion object {
        const val CANARY_ARM = "byteman.1329.canary"
        const val CANARY_HIT = "byteman.1329.canary.hit"
        const val OLD_WINDOW_ARM = "byteman.1329.window.old"
        const val OLD_WINDOW_HIT = "byteman.1329.window.old.hit"
        const val MEMBER_WINDOW_ARM = "byteman.1329.window.member"
        const val MEMBER_WINDOW_HIT = "byteman.1329.window.member.hit"
        /** The retired entry the scrub is asked about. */
        const val RETIRED = BuiltInBackendIds.WHISPER
        /** Another backend the user may have pinned instead. */
        const val OTHER = BuiltInBackendIds.PARAKEET
    }

    @get:Rule
    val ds = TempDataStoreRule("pm-1329-window")

    private val prefs: PreferencesManagerImpl get() = ds.prefs

    /** A red mid-test exit must not leave the arms or the one-shot hits
     *  set, or the next test's seeding write would consume them. */
    @Before
    fun setup() {
        assumeTrue(System.getProperty("byteman.agent") == "true")
        clearRuleProperties()
    }

    @After
    fun disarmRules() = clearRuleProperties()

    private fun clearRuleProperties() {
        System.clearProperty(CANARY_ARM)
        System.clearProperty(CANARY_HIT)
        System.clearProperty(OLD_WINDOW_ARM)
        System.clearProperty(OLD_WINDOW_HIT)
        System.clearProperty(MEMBER_WINDOW_ARM)
        System.clearProperty(MEMBER_WINDOW_HIT)
    }

    private fun fired(hit: String?) = if (hit != null) "engaged" else "silent"

    private fun assertWindowsSilent() {
        assertNull(
            "the read-then-write scrub is back in the extension's frame: the clear " +
                "left the single transform and a pin the user switches between the " +
                "read and the write gets wiped again",
            System.getProperty(OLD_WINDOW_HIT))
        assertNull(
            "the read-then-write pair is back inside the scrub member's frame: the " +
                "compare left the transform and the mid-scrub pin switch gets wiped again",
            System.getProperty(MEMBER_WINDOW_HIT))
    }

    private fun assertCanaryFired() {
        assertNotNull(
            "the canary rule did not fire on the scrub member's edit invoke: the " +
                "agent or the rule text is dead, so this run proves nothing about " +
                "the window",
            System.getProperty(CANARY_HIT))
    }

    @Test
    fun `the scrub clears a matching pin in one edit transform`() = runTest {
        // Seed the pre-scrub state through the REAL write path, before any
        // rule is armed (a direct suspend call: the DataStore edit runs on
        // the store's own IO scope and resumes this body).
        prefs.saveRefinementModelBackendId(RETIRED)
        assertEquals(RETIRED, prefs.refinementModelBackendId.first())

        System.setProperty(CANARY_ARM, "true")
        System.setProperty(OLD_WINDOW_ARM, "true")
        System.setProperty(MEMBER_WINDOW_ARM, "true")
        val cleared = prefs.clearRefinementPinIfNaming(RETIRED)

        println("[byteman-branch] 1329-clear canary=${fired(System.getProperty(CANARY_HIT))}" +
            " window-old=${fired(System.getProperty(OLD_WINDOW_HIT))}" +
            " window-member=${fired(System.getProperty(MEMBER_WINDOW_HIT))}")
        assertWindowsSilent()
        assertCanaryFired()
        assertTrue("a matching pin must be cleared and reported", cleared)
        assertEquals("the clear itself must land",
            "", prefs.refinementModelBackendId.first())
    }

    @Test
    fun `the scrub consults the store and spares a non-matching pin`() = runTest {
        prefs.saveRefinementModelBackendId(OTHER)
        assertEquals(OTHER, prefs.refinementModelBackendId.first())

        System.setProperty(CANARY_ARM, "true")
        System.setProperty(OLD_WINDOW_ARM, "true")
        System.setProperty(MEMBER_WINDOW_ARM, "true")
        val cleared = prefs.clearRefinementPinIfNaming(RETIRED)

        println("[byteman-branch] 1329-spare canary=${fired(System.getProperty(CANARY_HIT))}" +
            " window-old=${fired(System.getProperty(OLD_WINDOW_HIT))}" +
            " window-member=${fired(System.getProperty(MEMBER_WINDOW_HIT))}")
        assertWindowsSilent()
        assertCanaryFired()
        assertFalse("a pin naming another entry must not report a clear", cleared)
        assertEquals("the spared pin must stay",
            OTHER, prefs.refinementModelBackendId.first())
    }
}
