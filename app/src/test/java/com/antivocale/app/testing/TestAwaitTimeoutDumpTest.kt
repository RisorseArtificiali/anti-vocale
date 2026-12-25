package com.antivocale.app.testing

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds

/** TASK-1271 AC6: the shared await helper's timeout failure is
 *  self-diagnosing, so the next red of the load-arm family names the
 *  blocking step from the failure itself (local run or public CI log).
 *  AC7: the caller's chain-state lambda rides the same failure branch. */
class TestAwaitTimeoutDumpTest {

    /** The recognizable frame: a thread parked here on purpose must appear
     * in the dump the timeout message carries. The interrupt is absorbed
     * (flag restored) so cleanup cannot print an uncaught-exception trace. */
    private fun parkedForTheTimeoutDump(arrived: CountDownLatch) {
        arrived.countDown()
        try {
            Thread.sleep(60_000)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    @Test
    fun `a timeout reports the elapsed time and the parked thread frame`() = runTest {
        val parkedArrived = CountDownLatch(1)
        val parked = thread(name = "await-dump-parked") { parkedForTheTimeoutDump(parkedArrived) }
        try {
            parkedArrived.await()
            val message = awaitTimeoutMessage("a predicate that never holds", 120)
            assertTrue("message must carry the elapsed time: $message",
                Regex("after \\d+ms").containsMatchIn(message))
            assertTrue("message must carry the budget: $message",
                message.contains("(budget 120ms)"))
            assertTrue("message must name the parked thread: $message",
                message.contains("await-dump-parked"))
            assertTrue("message must carry the parked thread's frame: $message",
                message.contains("parkedForTheTimeoutDump"))
            assertTrue("the dump must stay bounded: ${message.length} chars",
                message.length <= TIMEOUT_MESSAGE_MAX_CHARS)
        } finally {
            parked.interrupt()
            parked.join()
        }
    }

    /** AC7: the state lambda renders the waited chain's observable hops,
     *  runs ONLY when the await actually fails, and its output must lead
     *  the thread dump so a reader sees the hops before the stacks. */
    @Test
    fun `a timeout reports the chain state and never renders it on the green path`() = runTest {
        var rendered = 0
        val state = {
            rendered++
            "hop-marker=present"
        }
        await("a predicate that already holds", budgetMs = 120, state = state) { true }
        assertTrue("the state lambda must not run on the green path", rendered == 0)

        val message = awaitTimeoutMessage("a predicate that never holds", 120, state)
        assertTrue("the state lambda must run exactly once on the failure path: $rendered",
            rendered == 1)
        assertTrue("the message must carry the chain-state section: $message",
            message.contains("chain state at expiry"))
        assertTrue("the message must carry the rendered hop: $message",
            message.contains("hop-marker=present"))
        assertTrue("the chain state must come before the thread dump: $message",
            message.indexOf("chain state at expiry") < message.indexOf("live thread stacks"))
    }

    /** TASK-1291: the archived full-suite reds (ps-full-noagent) truncated
     * the dump after ~13 full-depth entries, and the parked thread fell
     * past the cap with its name gone. This pin rebuilds that load
     * deterministically: many live threads parked inside the recognizable
     * frame, so the fair share collapses far below what a full entry
     * costs (the loaded regime the archived reds lived in). Every parked
     * thread must still be NAMED (the states section writes each name
     * before any frame budget can consume the cap), and the suspects'
     * reserved identity prefix must keep the parked threads' blocking
     * frame in the dump: the single-parked test above pins the frame at
     * a generous share, this one pins it under load. */
    @Test
    fun `a timeout names every parked thread even when many threads are alive`() = runTest {
        val count = 50
        val arrived = CountDownLatch(count)
        val parked = (0 until count).map { index ->
            thread(name = "await-dump-many-$index") { parkedForTheTimeoutDump(arrived) }
        }
        try {
            assertTrue("the parked threads must all reach the frame before the budget",
                arrived.await(10, TimeUnit.SECONDS))
            val message = awaitTimeoutMessage("a predicate that never holds", 120)
            assertTrue("the dump must carry the states section: $message",
                message.contains("states ("))
            val missing = parked.filterNot { message.contains("\"${it.name}\"") }
            assertTrue("the dump must name every parked thread, missing: " +
                "${missing.map { it.name }}; message: $message", missing.isEmpty())
            assertTrue("the suspects' reserve must keep the parked frame under load: $message",
                message.contains("parkedForTheTimeoutDump"))
            assertTrue("the dump must stay bounded: ${message.length} chars",
                message.length <= TIMEOUT_MESSAGE_MAX_CHARS)
        } finally {
            parked.forEach { it.interrupt() }
            parked.forEach { it.join() }
        }
    }

    /** TASK-1289: the REAL failure branch screens its own message before
     *  failing: a renderer regression or an odd thread name must not
     *  leak a rooted path into a real red's report, the artifact public
     *  CI keeps (the synthetic pins' own guard saw only hand-written
     *  clean renderers, so it could never catch this). The assertions
     *  quote no message text on purpose, so a red of this pin cannot
     *  re-leak what it caught. */
    @Test
    fun `a real timeout failure carries no rooted path from the chain state`() = runTest {
        val failure = runCatching {
            await("a predicate that never holds", budgetMs = 30,
                state = { "savedPath=/var/folders/zz/glued-token plus /nonexistent" }) { false }
        }.exceptionOrNull()
        assertTrue("the await must fail on timeout", failure is AssertionError)
        val message = (failure as AssertionError).message.orEmpty()
        assertTrue("the redaction marker must replace the leaked path",
            message.contains("[redacted path]"))
        assertTrue("the glued rooted path must not survive", !message.contains("glued-token"))
        assertTrue("the single-segment rooted path must not survive",
            !message.contains("/nonexistent"))
    }

    /** TASK-1289: a state lambda that suspends forever must not hang the
     *  failure branch; the render is bounded, so the self-diagnosing
     *  timeout still reaches the report instead of dying on the runner's
     *  global timeout. The explicit test timeout bounds a regression of
     *  this pin itself. */
    @Test
    fun `a hanging state renderer cannot hang the failure branch`() =
        runTest(timeout = 10.seconds) {
            val message = awaitTimeoutMessage("a predicate that never holds", 30,
                state = { awaitCancellation() })
            assertTrue("the bounded render must leave its marker, was the render bound?",
                message.contains("state unreadable"))
        }

    /** TASK-1288: the privacy guard's rooted-path pattern must also catch
     *  a path glued to a token (savedPath=/var/...) and a single-segment
     *  rooted path (/nonexistent), not only whitespace-anchored
     *  multi-segment ones. */
    @Test
    fun `glued and single-segment rooted paths trip the privacy guard`() {
        // Clean shapes the guard must keep passing: glued relative tokens
        // and fractions (the content contract allows both), so the
        // broadened pattern has no false positive on renderer output.
        assertNoAbsolutePaths("retries 2/7 done, linked=gigaam-v3/rnnn")
        val rejection = assertThrows(AssertionError::class.java) {
            assertNoAbsolutePaths("savedPath=/var/folders/zz/glued-token plus /nonexistent")
        }
        val shown = rejection.message.orEmpty()
        assertTrue("the guard's own failure text must be redacted",
            shown.contains("[redacted path]"))
        assertTrue("the guard's failure text must not re-leak the path",
            !shown.contains("glued-token"))
    }
}
