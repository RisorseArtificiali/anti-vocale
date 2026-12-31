package com.antivocale.app.transcription

import android.util.Log
import org.json.JSONArray
import org.json.JSONException
import java.nio.charset.StandardCharsets

/**
 * TASK-1408/1409: the Kotlin seam over the TinyASR engine
 * (tinyasr_jni.cpp over the source-built libtinyasr.a,
 * scripts/build-tinyasr-engine.sh). No catalog entry knowledge lives
 * here: that is the backend's concern.
 *
 * NO HANDLE CROSSSES THE BOUNDARY. The engine is process-global inside
 * the bridge (one mutex), so this object has nothing to close or
 * double-free: [free] just clears the global models, and a call after it
 * comes back as a clean failure with [lastError], never a native
 * access. Every call is serialized by the bridge's mutex PER PIECE (the
 * same discipline as WhistleNative for load/free, extended to the
 * piecewise transcription), so a Kotlin cancellation between pieces and
 * a load/free landing between pieces both take effect within one piece.
 *
 * ENGINE CONTRACTS THIS SEAM ENFORCES (TASK-1383/1408 spike, measured):
 * - one language per recognition, exactly one of [languages]; the
 *   engine never guesses, and speech in the WRONG language comes back
 *   as NO TEXT and NO ERROR (one Italian clip, language=en), so an
 *   empty result must not be reported as "no speech" downstream.
 *   Language choice itself (tinylid or explicit) is
 *   [TinyAsrLanguageChoice].
 * - a damaged pack can load and decode garbage without an error, so
 *   the caller's sha256 pin before [load] is mandatory (the catalog's
 *   gunzip pins, like every other model family).
 */
internal object TinyAsrNative : TinyAsrEngine {

    private const val TAG = "TinyAsrNative"

    override val available: Boolean by lazy {
        runCatching {
            System.loadLibrary("tinyasr_jni")
            true
        }.getOrElse { e ->
            Log.w(TAG, "bridge unavailable: " + e.message)
            false
        }
    }

    /**
     * Loads the recognizer pack from disk (the streaming loader; the
     * .tzf is never held whole in RAM). asrPath is the uncompressed
     * pack, vadPath its silero_vad.onnx (the engine requires both).
     * False on failure; the engine's own reason is in [lastError].
     */
    override fun load(asrPath: String, vadPath: String): Boolean =
        available && loadNative(asrPath, vadPath)

    /** The loaded model's languages, in its own order. Empty when no
     * model is loaded; the reason is in [lastError]. */
    override fun languages(): List<String> =
        if (!available) emptyList() else languagesNative().toList()

    override fun beginTranscription(language: String, beam: Int): String? {
        if (!available) return null
        val fileLanguage = beginNative(language, beam) ?: run {
            Log.w(TAG, "begin failed: " + lastError())
            return null
        }
        return fileLanguage.ifBlank { language }
    }

    override fun pushChunk(pcm: FloatArray): List<TinyAsrEngine.Word>? {
        if (!available) return null
        val bytes = pushNative(pcm) ?: run {
            Log.w(TAG, "push failed: " + lastError())
            return null
        }
        return parseWords(String(bytes, StandardCharsets.UTF_8))
    }

    override fun finishTranscription(): List<TinyAsrEngine.Word>? {
        if (!available) return null
        val bytes = finishNative() ?: run {
            Log.w(TAG, "finish failed: " + lastError())
            return null
        }
        return parseWords(String(bytes, StandardCharsets.UTF_8))
    }

    override fun closeTranscription() {
        if (available) closeNative()
    }

    /** Engine parallelism; the pin-to-big-cores policy around it stays
     * a caller concern (deliberately out of this tranche). */
    override fun setThreads(threads: Int) {
        if (available) setThreadsNative(threads)
    }

    /**
     * Loads the tinylid language-id model and, when [vadPath] is given,
     * its Silero VAD (detection then hears only speech). False on
     * failure; the reason is in [lastError].
     */
    override fun loadLanguageId(lidPath: String, vadPath: String?): Boolean =
        available && lidLoadNative(lidPath, vadPath ?: "")

    /**
     * tinylid_detect: which of [candidates] ("en,ru,uz-Cyrl"; blank =
     * every language the model knows) the speech is in, with its
     * probability; the verdict's code is "" when the engine answers "no
     * speech / none of the candidates". Null on a real failure (the
     * reason then is in [lastError]). Callers must never treat "" as a
     * language.
     */
    override fun detectLanguage(
        pcm: FloatArray,
        candidates: String,
    ): TinyAsrLanguageChoice.Verdict? {
        if (!available) return null
        val pOut = FloatArray(1)
        val code = lidDetectNative(pcm, candidates, pOut) ?: return null
        return TinyAsrLanguageChoice.Verdict(code, pOut[0])
    }

    /** Releases both loaded models (closing any open transcription
     * first, the bridge's file-before-models rule). Idempotent. */
    override fun free() {
        if (available) freeNative()
    }

    /** The engine's (or the bridge's precondition) last error reason,
     * valid until the next engine call. Empty after success. */
    override fun lastError(): String =
        if (available) String(lastErrorNative() ?: ByteArray(0), StandardCharsets.UTF_8)
        else "bridge unavailable"

    /**
     * The piecewise output framing: each line one JSON array of word
     * objects as the engine emitted it. A malformed line fails the whole
     * parse (null): the engine's JSON contract is trusted no further
     * than this parser (the whistle review's rule), and a half-parsed
     * transcript is worse than a null the caller already handles.
     */
    private fun parseWords(raw: String): List<TinyAsrEngine.Word>? = try {
        buildList {
            raw.split('\n').forEach { line ->
                if (line.isBlank()) return@forEach
                val arr = JSONArray(line)
                for (i in 0 until arr.length()) {
                    val w = arr.getJSONObject(i)
                    add(TinyAsrEngine.Word(
                        text = w.getString("text"),
                        startSec = w.getDouble("start"),
                        endSec = w.getDouble("end"),
                    ))
                }
            }
        }
    } catch (e: JSONException) {
        Log.w(TAG, "malformed engine output: " + e.message)
        null
    }

    private external fun loadNative(asrPath: String, vadPath: String): Boolean
    private external fun languagesNative(): Array<String>
    private external fun beginNative(language: String, beam: Int): String?
    private external fun pushNative(pcm: FloatArray): ByteArray?
    private external fun finishNative(): ByteArray?
    private external fun closeNative()
    private external fun setThreadsNative(threads: Int)
    private external fun lidLoadNative(lidPath: String, vadPath: String): Boolean
    private external fun lidDetectNative(pcm: FloatArray, candidates: String, pOut: FloatArray): String?
    private external fun freeNative()
    private external fun lastErrorNative(): ByteArray?
}
