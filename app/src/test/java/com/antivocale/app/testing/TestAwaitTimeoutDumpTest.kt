package com.antivocale.app.testing

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/** TASK-1271 AC6: the shared await helper's timeout failure is
 *  self-diagnosing, so the next red of the load-arm family names the
 *  blocking step from the failure itself (local run or public CI log). */
class TestAwaitTimeoutDumpTest {

    /** Opened once the parked thread is INSIDE the recognizable frame, so
     *  the frame's presence in the dump is deterministic even on a loaded
     *  runner where the fresh thread would otherwise race the budget. */
    private val parkedArrived = CountDownLatch(1)

    /** The recognizable frame: a thread parked here on purpose must appear
     *  in the dump the timeout message carries. The interrupt is absorbed
     *  (flag restored) so cleanup cannot print an uncaught-exception trace. */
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
            var failure: AssertionError? = null
            try {
                await("a predicate that never holds", budgetMs = 120) { false }
            } catch (expected: AssertionError) {
                failure = expected
            }
            val message = failure?.message.orEmpty()
            assertTrue("the await must fail on timeout", failure != null)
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
            val home = System.getProperty("user.home")
            if (!home.isNullOrEmpty()) {
                assertTrue("the dump must not leak the home path: $message",
                    !message.contains(home))
            }
        } finally {
            parked.interrupt()
            parked.join()
        }
    }
}
