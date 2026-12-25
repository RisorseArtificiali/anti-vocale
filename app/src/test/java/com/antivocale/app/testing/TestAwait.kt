package com.antivocale.app.testing

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertTrue
import org.junit.Assert.fail

/** Polls [predicate] on real time (the import and the catalog refreshes
 *  run on real IO dispatchers); FAILS the test on timeout so a broken
 *  derivation cannot pass by silently waiting out the clock.
 *
 *  TASK-960: the budget is 30s because the CI fdroid runner reds a 5s
 *  budget under load while the logic is correct (the family green in
 *  every local isolation on the same HEAD); 30s still fails fast on a
 *  real derivation break. Same treatment as the BatchIntake walls.
 *
 *  TASK-1166: the one SHARED copy, moved here from BundleImportTestSupport
 *  so suites outside ui.viewmodel can consume it too. The private re-pastes
 *  it replaced (OrphanSweep/SavedPathPresence's 5s polls, RefinementGate's
 *  awaitGate, UseModelPersistence's inline loops) rode tighter budgets;
 *  they now sit on this 30s ceiling for the same CI-load reason above.
 *  Poll loops that deliberately remain private are tracked in the
 *  TASK-1166 notes (sibling suites' inline 5s loops; the Byteman thread
 *  spins have no TestScope at all). The predicate is suspend so polls may
 *  read suspend state (a DataStore first()) the way the inline loops they
 *  replaced did. Predicates must be pure reads: the final assertion
 *  evaluates the predicate one more time after the loop's last check.
 *
 *  TASK-1271: the budget is a parameter whose default keeps the 30s
 *  ceiling unchanged, and a timeout is self-diagnosing: the failure
 *  message carries the elapsed time and a bounded dump of all live
 *  threads (name, state, frames; caps declared on the constants below)
 *  so the next red of the load-arm family names the blocking step from
 *  the failure itself, local or on CI. The dump holds thread names and
 *  stack frames only, never an absolute path or a variable value, so it
 *  is safe for public CI logs.
 *
 *  TASK-1271 AC7: [state] renders the observable state of every hop the
 *  waited chain is made of (a lost write and a stuck thread read
 *  differently in it). The lambda is suspend like [predicate], so a hop
 *  only observable through a suspend read renders too. It runs ONLY on
 *  the failure branch, so the green path never pays for it. Content
 *  contract for public CI logs: backend ids, catalog variant names,
 *  booleans, counts, and paths relative to the test's own sandbox;
 *  NEVER an absolute path, a raw preference JSON, or any other variable
 *  value. Callers with no readable hop state pass nothing. */
@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun TestScope.await(
    what: String,
    budgetMs: Long = 30_000,
    state: (suspend () -> String)? = null,
    predicate: suspend () -> Boolean,
) {
    val startedAt = System.currentTimeMillis()
    val deadline = startedAt + budgetMs
    while (!predicate() && System.currentTimeMillis() < deadline) {
        Thread.sleep(20)
        runCurrent()
    }
    if (!predicate()) {
        // AC7: the caller's hop state rides the failure only; the elapsed
        // time is captured BEFORE the render so the message does not count
        // the render's own duration against the wait.
        val elapsedMs = System.currentTimeMillis() - startedAt
        val chainState = state?.let {
            "; chain state at expiry:\n" + renderedState(it)
        }.orEmpty()
        fail("timed out waiting for: $what after ${elapsedMs}ms " +
            "(budget ${budgetMs}ms)$chainState; live thread stacks:\n${liveThreadStacks()}")
    }
}

/** TASK-1271 AC7: forces an await to time out and returns its failure
 *  message, so a pin test asserts on the diagnostic without pasting the
 *  capture skeleton. Asserts the timeout actually failed (an unrelated
 *  assertion escaping the poll loop is rethrown as itself, never
 *  dissected as the timeout) and that the message leaks no absolute
 *  path. */
internal suspend fun TestScope.awaitTimeoutMessage(
    what: String,
    budgetMs: Long,
    state: (suspend () -> String)? = null,
): String {
    var failure: AssertionError? = null
    try {
        await(what, budgetMs = budgetMs, state = state) { false }
    } catch (expected: AssertionError) {
        failure = expected
    }
    val timeout: AssertionError = failure
        ?: throw AssertionError("the await must fail on timeout")
    val message = timeout.message.orEmpty()
    if (!message.startsWith("timed out waiting for:")) {
        throw timeout
    }
    assertNoAbsolutePaths(message)
    return message
}

/** TASK-1271: the CI-privacy guard every timeout pin shares (a fourth
 *  hand-pasted copy was the /simplify finding that hoisted it here): the
 *  failure message must never carry an absolute path, wherever the
 *  runner keeps its homes and sandboxes. The rooted-path pattern is safe
 *  against the dump itself: frames render class names and file BASE
 *  names, so no legitimate token starts with a slash. */
internal fun assertNoAbsolutePaths(message: String) {
    val home = System.getProperty("user.home")
    if (!home.isNullOrEmpty() && home != "/") {
        assertTrue("the message must not leak the home path: $message", !message.contains(home))
    }
    val tmpDir = System.getProperty("java.io.tmpdir")
    if (!tmpDir.isNullOrEmpty() && tmpDir != "/") {
        assertTrue("the message must not leak the temp-dir path: $message", !message.contains(tmpDir))
    }
    assertTrue("the message must not leak any rooted path: $message",
        ROOTED_PATH_IN_MESSAGE.containsMatchIn(message).not())
}

private val ROOTED_PATH_IN_MESSAGE = Regex("""(^|\s)/[A-Za-z0-9._-]+/""")

/** AC7: one state render, guarded so a broken renderer cannot mask the
 *  timeout it explains and a huge one cannot drown the report (the
 *  thread dump's own cap is the sibling of this bound). */
private const val TIMEOUT_STATE_MAX_CHARS = 4_000

private suspend fun renderedState(render: suspend () -> String): String {
    val text = runCatching { render() }.getOrElse { failure ->
        "state unreadable: ${failure::class.java.simpleName}"
    }
    if (text.length <= TIMEOUT_STATE_MAX_CHARS) return text
    return text.take(TIMEOUT_STATE_MAX_CHARS) +
        "... chain state truncated at $TIMEOUT_STATE_MAX_CHARS of ${text.length} chars"
}

/** TASK-1271: frames kept per thread in the timeout dump; enough to reach
 *  a blocking call without paying for very deep test stacks. */
private const val TIMEOUT_DUMP_FRAMES_PER_THREAD = 32

/** TASK-1271: whole-dump ceiling in chars, so one red cannot drown the
 *  report; enforced at thread boundaries, so the overshoot is one thread
 *  entry's worth (header plus up to TIMEOUT_DUMP_FRAMES_PER_THREAD frames). */
private const val TIMEOUT_DUMP_MAX_CHARS = 16_000

/** TASK-1271: names, states and frames only. StackTraceElement renders
 *  class/method/file-base-name:line, so the dump cannot carry a home path
 *  or a variable value. The calling thread leads and the truncation
 *  marker counts the dropped threads, so the cap cannot silently eat the
 *  threads the timeout is about. */
private fun liveThreadStacks(): String {
    val current = Thread.currentThread()
    val stacks = Thread.getAllStackTraces()
    val out = StringBuilder()
    var emitted = 0
    for ((thread, frames) in stacks.entries.sortedBy { it.key !== current }) {
        if (out.length >= TIMEOUT_DUMP_MAX_CHARS) {
            out.append("... thread dump truncated at ").append(TIMEOUT_DUMP_MAX_CHARS)
                .append(" chars, dropped ").append(stacks.size - emitted).append(" of ")
                .append(stacks.size).append(" threads\n")
            break
        }
        emitted++
        out.append('"').append(thread.name).append("\" ").append(thread.state).append('\n')
        for (frame in frames.take(TIMEOUT_DUMP_FRAMES_PER_THREAD)) {
            out.append("  at ").append(frame).append('\n')
        }
        if (frames.size > TIMEOUT_DUMP_FRAMES_PER_THREAD) {
            out.append("  ... ").append(frames.size - TIMEOUT_DUMP_FRAMES_PER_THREAD)
                .append(" more frames\n")
        }
    }
    return out.toString()
}
