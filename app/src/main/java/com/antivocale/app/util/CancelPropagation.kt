package com.antivocale.app.util

import kotlinx.coroutines.CancellationException

/**
 * TASK-1137: the ONE cancel-rethrow guard for runCatching failure arms
 * (the TASK-1132 house contract, centralized). A CancellationException
 * propagates BEFORE the failure action runs, so a cancelled job can never
 * be logged, degraded, or recovered as an ordinary failure. Each call
 * site keeps its own failure handling in [action]; this owns only the
 * rethrow, so a future run-terminal arm cannot forget the guard (the
 * silent cancellation-swallow class TASK-1132 fixed). Returns the
 * receiver unchanged so chains (.getOrNull, .getOrElse, .fold) continue.
 */
inline fun <T> Result<T>.onFailureRethrowingCancel(
    action: (Throwable) -> Unit = {},
): Result<T> {
    val error = exceptionOrNull() ?: return this
    if (error is CancellationException) throw error
    action(error)
    return this
}
