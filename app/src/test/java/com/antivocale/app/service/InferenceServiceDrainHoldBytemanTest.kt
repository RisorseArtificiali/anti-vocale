package com.antivocale.app.service

import android.content.Intent
import com.antivocale.app.byteman.BytemanSandboxRunner
import com.antivocale.app.transcription.TranscriptionOrchestrator
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config

/**
 * TASK-1287 AC#5: the leaked-drain interleaving demonstrated with the repo's
 * Byteman profile, not an injected flag. The rule
 * "hold the dispatch-race drain at its in-window notification post"
 * (rules.btm) parks the REAL processQueue() drain inside
 * [InferenceService.updateNotification], a production method the drain
 * calls at InferenceService.kt:957 strictly after both companion flag
 * writes (_isTranscribing at :842, _pipEligibleTranscribing at :948) and
 * before the finally that clears them, so the held drain leaves the
 * JVM-shared flag pair exactly as a leaked dispatch-race drain does. The
 * method, not the shadow notify sink, is the hold point: the promotion
 * posts its own notification asynchronously from a worker thread, so a
 * shadow-level rule would park the wrong thread before the drain's entry
 * write (measured in /tmp/av-1287b-runs/drainhold-1).
 *
 * The rule is inert everywhere else: it fires only while this test holds
 * "byteman.drain.hold", it holds at most once per window (the
 * "byteman.drain.held" marker set before the wait stops later calls from
 * re-parking the drain past its barrier bound), and the wait self-releases
 * after 5s so a crashed test cannot wedge the fork (the TASK-387 trap-1
 * pattern).
 *
 * This class runs on [BytemanSandboxRunner] because the stock sandbox
 * re-acquires org.jboss.byteman, so its trigger code would talk to a
 * second, empty rule-engine copy and no rule could ever fire; the runner's
 * KDoc carries the full mechanism and why the exclusion needs the
 * equals-visible class entry.
 *
 * Two known scoping edges, both inert in this fixture and documented for
 * the next holder of the rule: the hold is scoped by the one-shot marker
 * plus this test's property window, and this fixture drives exactly one
 * updateNotification caller (the drain's queue-aware initial post), so no
 * concurrent poster can consume the hold; a future fixture that adds a
 * status or progress update inside the window must re-check that. And the
 * marker's set lands on the rule thread microseconds after the IF passed,
 * so a test failure at the very end of the await's deadline could in
 * principle leave a stale marker behind; with the hold property cleared
 * the rule can never fire again in that fork, so nothing reads the stale
 * marker (this class is its only consumer).
 */
@RunWith(BytemanSandboxRunner::class)
@Config(sdk = [31])
class InferenceServiceDrainHoldBytemanTest {

    private companion object {
        /** The drain-flag barrier's failure bound, the teardown-race
         *  suite's sanctioned ceiling: a wedged drain fails the test,
         *  never hangs the fork. The rule's waitFor holds 5s (rules.btm,
         *  one number, kept there), so this bound must stay above it. */
        const val DRAIN_BARRIER_TIMEOUT_MS = 10_000L
        const val HOLD_PROPERTY = "byteman.drain.hold"
        const val HELD_PROPERTY = "byteman.drain.held"
    }

    @Before
    fun requireAgent() {
        // JUnit4 equivalent of @EnabledIfSystemProperty: skipped without -Pbyteman.
        assumeTrue(System.getProperty("byteman.agent") == "true")
    }

    /** The process-static drain flags are JVM-shared in this fork exactly as
     *  in the promotion-gate class, so inbound hygiene applies here too: a
     *  prior test's parked drain (this test's own red path parks for up to
     *  the rule's 5s hold past its failure) must not hand its flag state to
     *  whichever test runs next. Same reset as
     *  InferenceServicePromotionGateTest.resetJvmSharedDrainFlags. */
    @Before
    fun resetJvmSharedDrainFlags() {
        for (name in listOf("_isTranscribing", "_pipEligibleTranscribing")) {
            val flag = InferenceService::class.java.getDeclaredField(name)
            flag.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            (flag.get(null) as kotlinx.coroutines.flow.MutableStateFlow<Boolean>).value = false
        }
    }

    /** The reflection-injection seam the teardown race test established. */
    private fun inject(target: Any, field: String, value: Any?) {
        val f = target.javaClass.getDeclaredField(field)
        f.isAccessible = true
        f.set(target, value)
    }

    /** TASK-1287: the completion barrier the four dispatch-race tests end
     * with (the full in-file justification, the TASK-1252 tail re-kick
     * caveat and the pip-after-main order live in
     * InferenceServicePromotionGateTest.awaitDrainFlagClear, which this
     * profile-gated class deliberately mirrors instead of refactoring the
     * reviewed barrier). The await reads the public asStateFlow() views, the
     * same instances the flag writes touch. */
    private fun awaitDrainFlagClear() {
        runBlocking {
            withTimeout(DRAIN_BARRIER_TIMEOUT_MS) {
                InferenceService.isTranscribing.first { !it }
                InferenceService.pipEligibleTranscribing.first { !it }
            }
        }
    }

    /** Bounded spin for the rule's own health marker; a rule that never
     * fired must fail loudly here, never look like a green control (the
     * TASK-387 trap-2 pattern). */
    private fun awaitDrainHeld() {
        val deadline = System.currentTimeMillis() + DRAIN_BARRIER_TIMEOUT_MS
        while (System.getProperty(HELD_PROPERTY) == null) {
            check(System.currentTimeMillis() < deadline) {
                "rule not armed: the drain-hold rule never fired (held marker never set)"
            }
            Thread.sleep(10)
        }
    }

    /** The dispatch-race fixture ("the same window without a cancel
     * dispatches the resume normally", InferenceServicePromotionGateTest):
     * one resume request whose real drain runs the whole dispatch stretch. */
    private fun dispatchResumeFixture(): InferenceService {
        val service = Robolectric.buildService(InferenceService::class.java).create().get()
        val orchestrator = mockk<TranscriptionOrchestrator>(relaxed = true)
        coEvery { orchestrator.prepareSessionResume("race-1", any()) } coAnswers {
            TranscriptionOrchestrator.SessionResumePlan.Ready(
                filePath = "/data/race.opus", prompt = "", source = "share",
                sourcePackage = null, senderName = null,
                backendOverride = "whisper", languageOverride = null)
        }
        coEvery {
            orchestrator.processRequest(any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any())
        } returns Result.success("ok")
        inject(service, "orchestrator", orchestrator)
        return service
    }

    @Test
    fun `the rule-held real drain keeps the flag pair live past the old exit point and the barrier closes it`() {
        System.setProperty(HOLD_PROPERTY, "true")
        try {
            val service = dispatchResumeFixture()
            service.onStartCommand(
                AudioRequestIntent.resumeSession(service, "race-1"), 0, 1)

            // The rule parks the drain's own notification post: from here on,
            // this is the pre-barrier shape the four dispatch-race tests used
            // to return in, with a REAL drain alive and both flags written.
            awaitDrainHeld()
            assertTrue(
                "the held drain must have the transcribing flag set at the old exit point",
                InferenceService.isTranscribing.value,
            )
            assertTrue(
                "the pip-eligible flag rides the same drain window",
                InferenceService.pipEligibleTranscribing.value,
            )

            // The committed barrier: the drain resumes when the rule's wait
            // self-releases, its finally clears the pair, and only then does
            // this test return.
            awaitDrainFlagClear()
            assertFalse(InferenceService.isTranscribing.value)
            assertFalse(InferenceService.pipEligibleTranscribing.value)
        } finally {
            System.clearProperty(HOLD_PROPERTY)
            System.clearProperty(HELD_PROPERTY)
        }
    }
}
