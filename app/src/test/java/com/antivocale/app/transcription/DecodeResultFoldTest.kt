package com.antivocale.app.transcription

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1313: the decode lanes' shared fold seam. The SherpaBackend and
 * ExternalSherpaBackend decode bodies cannot run on the JVM (the AAR
 * classes' static init loads the JNI library), so the fold they all share
 * is pinned HERE directly: a CancellationException rethrows before the
 * NativeError failure, an ordinary exception folds typed, a successful
 * body passes through. The red side of this contract is proven by the
 * archived stub-revert patch (the seam is born with the fix; the technique
 * is the TASK-1326 one).
 */
class DecodeResultFoldTest {

    @Test
    fun `a CancellationException rethrows before the NativeError fold`() {
        val outcome = runCatching {
            decodeResultCatching<TranscriptionResult>("DecodeResultFoldTest") {
                throw CancellationException("child scope cancelled mid-decode")
            }
        }
        assertTrue(
            "the cancellation must propagate, never fold into a failure answer",
            outcome.exceptionOrNull() is CancellationException)
    }

    @Test
    fun `an ordinary exception still folds into the typed NativeError`() {
        val result = decodeResultCatching<TranscriptionResult>("DecodeResultFoldTest") {
            throw IllegalStateException("engine died")
        }
        val error = result.exceptionOrNull()
        assertTrue("expected NativeError, got: $error", error is TranscriptionException.NativeError)
        // The typed exception prefixes its own copy; the original must ride
        // the message tail and stay the cause.
        assertTrue("the original message must survive the fold: ${error!!.message}",
            error.message!!.endsWith("engine died"))
        assertEquals("the original exception must stay the cause",
            "engine died", error.cause?.message)
    }

    @Test
    fun `a successful body passes through untouched`() {
        val sentinel = Result.success(TranscriptionResult(text = "ok"))
        val result = decodeResultCatching<TranscriptionResult>("DecodeResultFoldTest") { sentinel }
        assertEquals(sentinel, result)
    }
}
