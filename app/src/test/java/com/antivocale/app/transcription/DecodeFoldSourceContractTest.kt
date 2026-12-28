package com.antivocale.app.transcription

import com.antivocale.app.testing.RepoFiles
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * TASK-1313 (review F2): the source-shape pin for the engine decode folds.
 * The decodeResultCatching WIRING inside the two sherpa backends cannot be
 * executed on the JVM (the AAR classes' static init loads the JNI library,
 * so no recognizer-bearing body runs; the shared seam itself is pinned by
 * DecodeResultFoldTest and the wiring is device territory). Without a
 * contract, a future catch (Exception) or runCatching around a decode body
 * compiles clean and silently reopens the TASK-1313 fold (a cancellation
 * answered as NativeError, the error-row bug). Reading source from disk
 * follows the LadderRoutingContractTest precedent.
 */
class DecodeFoldSourceContractTest {

    private fun source(name: String) =
        RepoFiles.resolve("src/main/java/com/antivocale/app/transcription/$name").readText()

    @Test
    fun `every sherpa decode fold routes through decodeResultCatching and keeps its release`() {
        source("SherpaBackend.kt").let { src ->
            assertEquals(
                "SherpaBackend owns exactly two decode folds (offline + streaming); a new " +
                    "decode site must join decodeResultCatching, not grow a private fold",
                2, Regex("decodeResultCatching\\(TAG").findAll(src).count())
            assertEquals(
                "the decode-failure log label must live ONLY in decodeResultCatching; a " +
                    "private fold here reopens the TASK-1313 cancellation fold (the " +
                    "initialize lanes' own catch arms are not decode folds)",
                0, Regex("Log\\.e\\(TAG, \"Transcription failed\"").findAll(src).count())
            assertEquals(
                "both decode lanes release their native stream in a finally OUTSIDE the fold",
                2, Regex("stream\\?\\.release\\(\\)").findAll(src).count())
        }
    }

    @Test
    fun `every external decode fold routes through decodeResultCatching and keeps its release`() {
        source("ExternalSherpaBackend.kt").let { src ->
            assertEquals(
                "ExternalSherpaBackend owns exactly two decode folds (offline batch + " +
                    "streaming batch); a new decode site must join decodeResultCatching",
                2, Regex("decodeResultCatching\\(TAG").findAll(src).count())
            assertEquals(
                "the two decode-failure log labels must live ONLY in decodeResultCatching",
                0, Regex("Log\\.e\\(TAG, \"External (streaming )?transcription failed\"").findAll(src).count())
            assertEquals(
                "both decode lanes release their native stream in a finally OUTSIDE the fold",
                2, Regex("stream\\?\\.release\\(\\)").findAll(src).count())
        }
    }

    @Test
    fun `the decode fold shape exists exactly once, in the shared helper`() {
        val src = source("DecodeResultFold.kt")
        assertEquals(
            "the ONE decode fold lives in decodeResultCatching; count drift means a second " +
                "fold was born somewhere",
            1, Regex("Log\\.e\\(tag, logLabel, e\\)").findAll(src).count())
        assertEquals(
            "the helper's own CE rethrow arm is the contract; its removal is a red-flag " +
                "regression of the whole task (see the archived stub-revert proof)",
            1, Regex("catch \\(e: CancellationException\\) \\{\\s*throw e").findAll(src).count())
    }
}
