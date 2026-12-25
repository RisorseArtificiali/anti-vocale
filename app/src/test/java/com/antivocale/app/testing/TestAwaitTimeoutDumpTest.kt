package com.antivocale.app.testing

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/** TASK-1271 AC6: the shared await helper's timeout failure is
 *  self-diagnosing, so the next red of the load-arm family names the
 *  blocking step from the failure itself (local run or public CI log).
 *  AC7: the caller's chain-state lambda rides the same failure branch. */
class TestAwaitTimeoutDumpTest {

    /** Opened once the parked thread is INSIDE the recognizable frame, so
     * the frame's presence in the dump is deterministic even on a loaded
     * runner where the fresh thread would otherwise race the budget. */
    private val parkedArrived = CountDownLatch(1)

    /** The recognizable frame: a thread parked here on purpose must appear
     * in the dump the timeout message carries. The interrupt is absorbed
     * (flag restored) so cleanup cannot print an uncaught-exception trace. */
    private fun parkedForTheTimeoutDump() {
        parkedArrived.countDown()
        try {
            Thread.sleep(60_000)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    @Test
    fun `a timeout reports the elapsed time and the parked thread frame`() = runTest {
        val parked = thread(name = "await-dump-parked") { parkedForTheTimeoutDump() }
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
                message.length <= 64_000)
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
}
