package com.antivocale.app.testing

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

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
}
