package com.antivocale.app.transcription

import android.util.Log
import kotlinx.coroutines.CancellationException

/**
 * TASK-1313: the engine decode lanes' failure fold, ONE shared shape for the
 * catch(Exception) blocks that answered a decode with
 * Result.failure(TranscriptionException.NativeError). A CancellationException
 * rethrows BEFORE the fold: the CE class is how a cancellation reaches the
 * engine (the caller's job, or a child scope aborting at a suspension point
 * inside the decode while the caller is alive), and folding it made the
 * orchestrator's failure arms count a cancellation as a failed chunk and
 * write an error row for it. The try-shaped sibling of
 * [com.antivocale.app.util.onFailureRethrowingCancel] (which owns the same
 * rule for Result-typed failure arms). The call sites keep their native
 * stream release in a finally OUTSIDE this helper, so the rethrow cannot
 * skip it.
 */
internal inline fun <T> decodeResultCatching(
    tag: String,
    logLabel: String = "Transcription failed",
    body: () -> Result<T>,
): Result<T> = try {
    body()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Log.e(tag, logLabel, e)
    Result.failure(TranscriptionException.NativeError(e.message ?: "unknown", e))
}
