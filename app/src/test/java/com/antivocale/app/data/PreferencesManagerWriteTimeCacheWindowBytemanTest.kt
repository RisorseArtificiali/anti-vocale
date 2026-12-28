package com.antivocale.app.data

import android.app.Application
import com.antivocale.app.byteman.BytemanSandboxRunner
import com.antivocale.app.testing.TempDataStoreRule
import com.antivocale.app.transcription.BuiltInBackendIds
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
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
 * TASK-1322: the writer-side structural pin of the keyed write-time cache
 * window, in the coordinator's single-branch form (directive 00:21). The
 * two-step shape the fix removed was: the DataStore edit commits, and one
 * resumption later the in-memory cache updates; a .first() reader of
 * [PreferencesManagerImpl.sherpaModelPath] answers the flow's onStart
 * cache seed ALONE (it never reaches the store emission), so a read
 * scheduled in that window returned the PRE-write value while the store
 * already held the post-write one. The fix rides the cache update inside
 * the edit's transform, which removes the edit-then-cache gap from the
 * writer's frame.
 *
 * The pin proves that STRUCTURALLY, with two rules per arm. The CANARY
 * fires at the writer's edit INVOKE, a join point that exists on every
 * tree (edit is a non-inline suspend extension, so the invoke stays in
 * the writer's frame however the fix shapes the body): the test asserts
 * it FIRED, so a dead agent or dead rule text is a failure, never a mute
 * pass. The WINDOW flag fires at the gap's join point (AT INVOKE
 * updateAndGet in the writer's frame): the test asserts it stayed
 * SILENT, and its firing is the red that says the two-step
 * edit-then-cache shape is back. No park and no alternate branch: on the
 * reverted tree the window flag fires within the plain write and the
 * test fails in milliseconds. The behavioral stale-read demonstration
 * (a reader inside the held window taking the pre-write value) was the
 * pre-fix red of this task's first draft and of the 1298/1310 pins;
 * with the window closed it is unreachable by construction, and the
 * structural pair above is the standing proof (coordinator directive).
 * Each test prints a [byteman-branch] marker line with the observed
 * canary/window states, so the run's XMLs carry what actually fired.
 */
@RunWith(BytemanSandboxRunner::class)
@Config(application = Application::class)
class PreferencesManagerWriteTimeCacheWindowBytemanTest {

    private companion object {
        const val CANARY_ARM = "byteman.1322.canary"
        const val CANARY_HIT = "byteman.1322.canary.hit"
        const val SAVE_WINDOW_ARM = "byteman.1322.window.save"
        const val SAVE_WINDOW_HIT = "byteman.1322.window.save.hit"
        const val CLEAR_WINDOW_ARM = "byteman.1322.window.clear"
        const val CLEAR_WINDOW_HIT = "byteman.1322.window.clear.hit"
        const val ID = BuiltInBackendIds.COHERE_TRANSCRIBE
        /** Opaque non-rooted tokens on purpose: the content contract for
         *  public CI logs bans rooted paths from failure texts, and the
         *  keyed lane treats the value as an opaque string anyway. */
        const val OLD_PATH = "cohere-nano-en-1322"
        const val NEW_PATH = "cohere-nano-it-1322"
    }

    @get:Rule
    val ds = TempDataStoreRule("pm-1322-write-window")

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
        System.clearProperty(SAVE_WINDOW_ARM)
        System.clearProperty(SAVE_WINDOW_HIT)
        System.clearProperty(CLEAR_WINDOW_ARM)
        System.clearProperty(CLEAR_WINDOW_HIT)
    }

    private fun fired(hit: String?) = if (hit != null) "engaged" else "silent"

    @Test
    fun `the keyed save writer carries no edit-then-cache window`() = runTest {
        // Seed the pre-write state through the REAL write path, before any
        // rule is armed (a direct suspend call: the DataStore edit runs on
        // the store's own IO scope and resumes this body).
        prefs.saveSherpaModelPath(ID, OLD_PATH)
        assertEquals(OLD_PATH, prefs.sherpaModelPath(ID).first())

        System.setProperty(CANARY_ARM, "true")
        System.setProperty(SAVE_WINDOW_ARM, "true")
        prefs.saveSherpaModelPath(ID, NEW_PATH)

        println("[byteman-branch] 1322-save canary=${fired(System.getProperty(CANARY_HIT))}" +
            " window=${fired(System.getProperty(SAVE_WINDOW_HIT))}")
        assertTrue(
            "the canary rule did not fire on the writer's edit invoke: the agent or the " +
                "rule text is dead, so this run proves nothing about the window",
            System.getProperty(CANARY_HIT) != null)
        assertNull(
            "the edit-then-cache window is back in saveSherpaModelPath's frame: the cache " +
                "update left the edit's transform and a .first() reader between the commit " +
                "and the update serves the pre-write path again",
            System.getProperty(SAVE_WINDOW_HIT))
        assertEquals("the write itself must land",
            NEW_PATH, prefs.sherpaModelPath(ID).first())
    }

    @Test
    fun `the keyed clear writer carries no edit-then-cache window`() = runTest {
        prefs.saveSherpaModelPath(ID, OLD_PATH)
        assertEquals(OLD_PATH, prefs.sherpaModelPath(ID).first())

        System.setProperty(CANARY_ARM, "true")
        System.setProperty(CLEAR_WINDOW_ARM, "true")
        prefs.clearSherpaModelPath(ID)

        println("[byteman-branch] 1322-clear canary=${fired(System.getProperty(CANARY_HIT))}" +
            " window=${fired(System.getProperty(CLEAR_WINDOW_HIT))}")
        assertTrue(
            "the canary rule did not fire on the writer's edit invoke: the agent or the " +
                "rule text is dead, so this run proves nothing about the window",
            System.getProperty(CANARY_HIT) != null)
        assertNull(
            "the edit-then-cache window is back in clearSherpaModelPath's frame: the cache " +
                "update left the edit's transform and a .first() reader between the commit " +
                "and the update serves the removed path again",
            System.getProperty(CLEAR_WINDOW_HIT))
        assertNull("the clear itself must land",
            prefs.sherpaModelPath(ID).first())
    }
}
