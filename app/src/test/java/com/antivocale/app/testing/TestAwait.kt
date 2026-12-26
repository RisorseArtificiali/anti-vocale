package com.antivocale.app.testing

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withTimeout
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
 *  value. Callers with no readable hop state pass nothing.
 *
 *  TASK-1289: the failure branch REDACTS rooted paths from its own
 *  message before failing, so a renderer regression or an odd thread
 *  name cannot leak a filesystem location into a real red's report,
 *  the artifact public CI keeps (the pins' own assertNoAbsolutePaths
 *  only ever saw hand-written clean renderers).
 *
 *  TASK-1299: the loop advances only runCurrent(), never virtual time,
 *  so a caller that sequences virtual-clock expiry AFTER the wait (the
 *  Logs row-cache expiry tests) keeps that control. That is today's
 *  shape, not a tripwire: those tests' expiry arithmetic would stay
 *  green under a virtual-time drift, so a change to this loop re-reads
 *  its virtual-clock callers before it lands. */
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
        fail(redactAbsolutePaths(
            "timed out waiting for: $what after ${elapsedMs}ms " +
                "(budget ${budgetMs}ms)$chainState; live thread stacks:\n${liveThreadStacks()}"
        ))
    }
}

/** TASK-1271 AC7: forces an await to time out and returns its failure
 *  message, so a pin test asserts on the diagnostic without pasting the
 *  capture skeleton. Asserts the timeout actually failed (an unrelated
 *  assertion escaping the poll loop is rethrown as itself, never
 *  dissected as the timeout). TASK-1289: the message arrives already
 *  redacted by await()'s failure branch, so the leak assert below is the
 *  reversion net: dormant while that redaction stands, live again the
 *  moment someone removes it. */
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

/** TASK-1271: the CI-privacy guard (a fourth hand-pasted copy was the
 *  /simplify finding that hoisted it here): the failure message must
 *  never carry an absolute path, wherever the runner keeps its homes and
 *  sandboxes. TASK-1289: this is the DETECTION half of the guard family;
 *  the enforcement half is redactAbsolutePaths in await()'s failure
 *  branch, and the two share SANDBOX_PREFIXES and the rooted pattern, so
 *  they cannot drift. It stays the direct target of the guard pin. The
 *  rooted-path pattern is safe against the dump itself: frames render
 *  class names and file BASE names, so no legitimate token starts with
 *  a slash. */
internal fun assertNoAbsolutePaths(message: String) {
    // TASK-1289 review: the failure texts carry the REDACTED message, so
    // a firing guard never re-publishes the path it caught (the raw
    // $message here was the same re-leak the failure branch fixed).
    val shown = redactAbsolutePaths(message)
    for (prefix in SANDBOX_PREFIXES) {
        assertTrue("the message must not leak a home or temp-dir path (shown redacted): $shown",
            !message.contains(prefix))
    }
    assertTrue("the message must not leak any rooted path (shown redacted): $shown",
        ROOTED_PATH_IN_MESSAGE.containsMatchIn(message).not())
}

/** TASK-1289: the property-derived prefixes a message must never carry
 *  whole (a home or temp dir can hold characters the rooted pattern
 *  does not, like a space in a home name). Read on every access, never
 *  cached: the test sandboxes can repoint these properties between
 *  classes, and a frozen copy would go stale. */
private val SANDBOX_PREFIXES: List<String>
    get() = listOfNotNull(System.getProperty("user.home"), System.getProperty("java.io.tmpdir"))
        .filter { it.isNotEmpty() && it != "/" }

/** TASK-1288: any rooted path token at a token boundary, wherever it
 *  sits in the message. The leading slash must not be glued to a word
 *  character (that shape is a relative path or a fraction like 3/5,
 *  both allowed by the content contract) and the trailing segment is
 *  optional (/nonexistent leaks too); the pre-1288 anchor also missed
 *  paths glued to a token (savedPath=/var/...). Two shapes stay out of
 *  the pattern's reach, by the same boundary rule: a doubled leading
 *  slash (//var, a concat bug; the realistic home and temp-dir
 *  doublings are still caught whole by the property prefixes) and
 *  spaced-slash prose (a / b), which the state renderers do not emit
 *  (key=value pairs; such prose would be redacted, not trusted). */
private val ROOTED_PATH_IN_MESSAGE =
    Regex("""(?<![\w/])/[A-Za-z0-9._-]+(?:/[A-Za-z0-9._-]+)*/?""")

/** TASK-1289: what the failure branch replaces a leaked rooted path with;
 *  the pin test asserts on the literal text, so the marker is a pinned
 *  contract, not an implementation detail. */
private const val REDACTED_PATH_TOKEN = "[redacted path]"

/** TASK-1289: the redaction the REAL failure branch runs before fail(),
 *  the ENFORCEMENT half of the guard family (asserting here instead of
 *  redacting would re-leak the path through the assertion's own failure
 *  text). The sandbox prefixes replace first and whole, then every
 *  rooted-path token becomes the marker, so the red keeps its diagnostic
 *  shape with no filesystem location in it. */
private fun redactAbsolutePaths(message: String): String {
    val prefixRedacted = SANDBOX_PREFIXES.fold(message) { text, prefix ->
        text.replace(prefix, REDACTED_PATH_TOKEN)
    }
    return ROOTED_PATH_IN_MESSAGE.replace(prefixRedacted, REDACTED_PATH_TOKEN)
}

/** AC7: one state render, guarded so a broken renderer cannot mask the
 *  timeout it explains and a huge one cannot drown the report (the
 *  thread dump's own cap is the sibling of this bound). TASK-1289: the
 *  render is also time-bounded, so a renderer that suspends forever
 *  degrades to the unreadable-state marker instead of hanging the
 *  failure branch past the runner's own global timeout. */
private const val TIMEOUT_STATE_MAX_CHARS = 4_000

/** TASK-1289: bound on one state render. withTimeout cancels the render
 *  at its next suspension point, so this bounds a render that never
 *  RESUMES; one blocked in native code or Thread.sleep is beyond any
 *  coroutine bound, and the renders here read already-materialized state
 *  (preference values, flow snapshots), which even a loaded CI runner
 *  finishes in milliseconds. 5s is orders of magnitude above that and
 *  far below the await budget, so only a genuinely stuck renderer ever
 *  hits it. */
private const val TIMEOUT_STATE_RENDER_MAX_MS = 5_000L

private suspend fun renderedState(render: suspend () -> String): String {
    val text = runCatching {
        withTimeout(TIMEOUT_STATE_RENDER_MAX_MS) { render() }
    }.getOrElse { failure ->
        "state unreadable: ${failure::class.java.simpleName}"
    }
    if (text.length <= TIMEOUT_STATE_MAX_CHARS) return text
    return text.take(TIMEOUT_STATE_MAX_CHARS) +
        "... chain state truncated at $TIMEOUT_STATE_MAX_CHARS of ${text.length} chars"
}

/** TASK-1271: frames kept per thread in the timeout dump; enough to reach
 *  a blocking call without paying for very deep test stacks. */
private const val TIMEOUT_DUMP_FRAMES_PER_THREAD = 32

/** TASK-1291: the package every app-owned frame lives under; a stack
 *  carrying one is a suspect, its frames belong in the dump. */
private const val APP_FRAME_PREFIX = "com.antivocale.app."

/** TASK-1271: whole-dump ceiling in chars, so one red cannot drown the
 *  report; enforced at section and entry boundaries, so the overshoot is
 *  at most one entry header's worth. */
private const val TIMEOUT_DUMP_MAX_CHARS = 16_000

/** TASK-1291: the failure message's whole-length ceiling the pins assert
 *  against, derived from the named bounds the message is built from: the
 *  dump cap, its worst overshoot (one unconditional entry header: name
 *  plus state), the chain-state allowance with its truncation note, and
 *  the fixed preamble the failure line itself carries. Internal (not
 *  private) so both pins assert against this bound instead of magic
 *  per-site slack numbers. */
internal const val TIMEOUT_MESSAGE_MAX_CHARS =
    TIMEOUT_DUMP_MAX_CHARS + 200 + TIMEOUT_STATE_MAX_CHARS + 500

/** TASK-1291: states that mean a thread is holding or waiting on work;
 *  they sort ahead of runnable and idle-pool entries so the reader meets
 *  the suspects before the noise. */
private val TIMEOUT_DUMP_INTERESTING_STATES =
    setOf(Thread.State.BLOCKED, Thread.State.WAITING, Thread.State.TIMED_WAITING)

/** TASK-1271: names, states and frames only. StackTraceElement renders
 *  class/method/file-base-name:line, so the dump cannot carry a home path
 *  or a variable value. TASK-1291: two sections under one cap. The first
 *  names EVERY live thread ("name" STATE, one line each, ~36 chars) so a
 *  loaded runner can no longer truncate the parked thread away before it
 *  is ever mentioned; the guarantee holds while every name line fits the
 *  cap (a few hundred threads; the marker reports beyond that). The
 *  second carries the bounded per-thread stacks: the calling thread
 *  first, budgeted to its own full-depth render; then suspects (threads
 *  whose stack carries an app-owned frame), each budgeted to its own
 *  identity prefix (header, top frame, elision marker, first app-owned
 *  frame) so the blocking step survives a fair share that has collapsed
 *  below it; then the rest on a fair share of the remaining room. The
 *  truncation markers count the dropped threads or the omitted stacks. */
private fun liveThreadStacks(): String {
    val current = Thread.currentThread()
    val stacks = Thread.getAllStackTraces()
    val ordered = stacks.entries.map { (thread, frames) -> DumpEntry(thread, frames) }
        .sortedWith(
            compareByDescending<DumpEntry> { it.thread === current }
                .thenByDescending { it.appIndex >= 0 }
                .thenByDescending { it.thread.state in TIMEOUT_DUMP_INTERESTING_STATES }
                .thenBy { it.thread.name }
        )
    val out = StringBuilder()
    out.append("states (").append(ordered.size).append("):\n")
    ordered.forEachIndexed { index, entry ->
        out.append(entry.headerLine)
        if (out.length >= TIMEOUT_DUMP_MAX_CHARS) {
            return truncatedMarker(out, ordered.size - index - 1, ordered.size, "dropped")
        }
    }
    out.append("stacks:\n")
    ordered.forEachIndexed { index, entry ->
        if (out.length >= TIMEOUT_DUMP_MAX_CHARS) {
            return truncatedMarker(out, ordered.size - index, ordered.size, "stacks omitted for")
        }
        val room = TIMEOUT_DUMP_MAX_CHARS - out.length
        val fair = room / (ordered.size - index)
        val share = when {
            entry.thread === current -> fullEntryChars(entry)
            entry.appIndex >= 0 -> maxOf(entry.reserveChars, fair)
            else -> fair
        }
        appendThreadEntry(out, entry, budgetChars = minOf(room, share))
    }
    return out.toString()
}

/** One live thread in the dump order. [headerLine] is rendered once so
 *  the states section and the stacks section agree byte-for-byte.
 *  [appIndex] is the index of the first app-owned frame (-1 when the
 *  stack holds none: pool and JVM plumbing). [reserveChars] is the
 *  suspect's identity prefix length: header, top frame, elision marker
 *  and the first app-owned frame, derived from this entry's own rendered
 *  lines so a JDK frame-width or naming drift cannot silently
 *  under-reserve it (TASK-1291). */
private class DumpEntry(
    val thread: Thread,
    val frames: Array<StackTraceElement>,
) {
    val headerLine = "\"${thread.name}\" ${thread.state}\n"
    val appIndex = frames.indexOfFirst { it.className.startsWith(APP_FRAME_PREFIX) }
    val reserveChars: Int = if (appIndex < 0) {
        0
    } else {
        val top = if (appIndex == 0) "" else dumpFrameLine(frames[0])
        val elision =
            if (appIndex > 1) "  ... ${appIndex - 1} frames elided\n" else ""
        headerLine.length + top.length + elision.length +
            dumpFrameLine(frames[appIndex]).length
    }
}

private fun truncatedMarker(out: StringBuilder, dropped: Int, total: Int, what: String): String =
    out.append("... thread dump truncated at ").append(TIMEOUT_DUMP_MAX_CHARS)
        .append(" chars, ").append(what).append(" ").append(dropped).append(" of ")
        .append(total).append(" threads\n")
        .toString()

private fun dumpFrameLine(frame: StackTraceElement) = "  at $frame\n"

/** The entry's full-depth render length: the calling thread's budget is
 *  what it actually needs, not a fitted slack. Over-reserving would
 *  starve the stacks section; under-covering would narrow the thread
 *  the await ran on, the pre-TASK-1291 symptom. */
private fun fullEntryChars(entry: DumpEntry): Int {
    val scratch = StringBuilder()
    appendThreadEntry(scratch, entry, budgetChars = Int.MAX_VALUE)
    return scratch.length
}

/** One dump entry inside a char budget: the header always renders (the
 *  name and state are the part that must survive a loaded runner), the
 *  top frame shows the blocking native call, and the first app-owned
 *  frame is never left to JDK filler (it is what names the blocking
 *  step, TASK-1291); the remaining budget fills sequential frames. */
private fun appendThreadEntry(
    out: StringBuilder,
    entry: DumpEntry,
    budgetChars: Int,
) {
    val start = out.length
    val frames = entry.frames
    fun fits(text: String) = out.length - start + text.length <= budgetChars
    out.append(entry.headerLine)
    var next = 0
    if (frames.isNotEmpty()) {
        val top = dumpFrameLine(frames[0])
        if (fits(top)) {
            out.append(top)
            next = 1
        }
    }
    if (entry.appIndex >= next) {
        val appLine = dumpFrameLine(frames[entry.appIndex])
        val elision =
            if (entry.appIndex > next) "  ... ${entry.appIndex - next} frames elided\n" else ""
        if (fits(elision + appLine)) {
            out.append(elision).append(appLine)
            next = entry.appIndex + 1
        }
    }
    while (next < frames.size && next < TIMEOUT_DUMP_FRAMES_PER_THREAD) {
        val line = dumpFrameLine(frames[next])
        if (!fits(line)) break
        out.append(line)
        next++
    }
    if (next < frames.size) {
        val marker = "  ... ${frames.size - next} more frames\n"
        if (fits(marker)) {
            out.append(marker)
        }
    }
}
