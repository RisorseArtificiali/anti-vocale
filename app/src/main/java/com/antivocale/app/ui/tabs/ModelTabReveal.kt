package com.antivocale.app.ui.tabs

/**
 * TASK-1308: the decision core ModelTab's two reveal effects share (the
 * models:gemma token and the models:<entry id> card token), extracted so
 * the reveal contract is JVM-pinnable; the composition itself stays an
 * emulator proof (the task holds the exact sequence).
 */
internal data class PendingReveal(
    /** The originating NavRequest's seq counter: the request identity. */
    val seq: Long,
    /** What to scroll to: a bundled-catalog entry id, or MODEL_KEY_GEMMA
     * (the gemma arm ignores this: its effect reads the dedicated llm
     * coords array, not the per-entry map). */
    val target: String,
)

/**
 * Whether arming [incoming] relaunches the reveal effect given [armed] is
 * currently pending: the effects key on the armed state and a
 * LaunchedEffect relaunches on key CHANGE only, so this predicate is the
 * relaunch rule the ModelTab keying must satisfy. Keyed on the request
 * identity (the seq; NavRequest.next hands every request a fresh one),
 * never the target alone: a second request for the same entry while a
 * reveal is still pending is a new attempt, not a value-equal no-op that
 * silently swallows it (TASK-1308, the same rationale ScrollRequest's
 * KDoc states for the seq it carries).
 */
internal fun rearmsReveal(armed: PendingReveal?, incoming: PendingReveal): Boolean =
    armed != incoming

/** One reveal launch's decision over the target's held coordinates. */
internal sealed interface RevealAction<out T> {
    /** Scroll the held coordinates and consume the armed request. */
    data class ScrollAndConsume<T>(val coords: T) : RevealAction<T>

    /** Keep the request armed: the target is hidden or disposed. */
    data object StayPending : RevealAction<Nothing>
}

/**
 * Consume only on coordinates that are both present and attached: a
 * filter-hidden or disposed target leaves detached coordinates behind and
 * the reveal stays pending (the documented contract; the flag consumes on
 * success alone).
 */
internal fun <T> revealAction(coords: T?, attached: (T) -> Boolean): RevealAction<T> =
    if (coords != null && attached(coords)) RevealAction.ScrollAndConsume(coords)
    else RevealAction.StayPending
