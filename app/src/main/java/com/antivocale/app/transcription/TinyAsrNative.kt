package com.antivocale.app.transcription

import android.util.Log
import org.json.JSONArray
import org.json.JSONException
import java.nio.charset.StandardCharsets

/**
 * TASK-1408 (TinyASR 1/4): the Kotlin seam over the TinyASR engine
 * (tinyasr_jni.cpp over the source-built libtinyasr.a,
 * scripts/build-tinyasr-engine.sh). No backend, catalog entry or
 * string lives here: those are TASK-1409. This class is the load /
 * whole-file recognition / languages / free seam plus the tinylid
 * language-id seam the next slice needs.
 *
 * NO HANDLE CROSSSES THE BOUNDARY. The engine is process-global inside
 * the bridge (one mutex), so this object has nothing to close or
 * double-free: [free] just clears the global model, and a call after it
 * comes back as a clean failure with [lastError], never a native
 * access. Every call is serialized by the bridge's mutex (the same
 * discipline as WhistleNative).
 *
 * ENGINE CONTRACTS THIS SEAM ENFORCES (TASK-1383/1408 spike, measured):
 * - one language per recognition, exactly one of [languages]; the
 *   engine never guesses, and speech in the WRONG language comes back
 *   as NO TEXT and NO ERROR (one Italian clip, language=en), so an
 *   empty result must not be reported as "no speech" downstream.
 *   Language choice itself (tinylid or explicit) is TASK-1409.
 * - a damaged pack can load and decode garbage without an error, so
 *   the caller's sha256 pin before [load] is mandatory (TASK-1409's
 *   download path, like every other model family).
 */
internal object TinyAsrNative {

    private const val TAG = "TinyAsrNative"

    /** One word of the engine's {"text","start","end"} output. */
    data class Word(
        val text: String,
        val startSec: Double,
        val endSec: Double,
    )

    /** Whole-audio result: the recognized words with their times, and
     * the model's own code for the language it recognized in. */
    data class Transcription(
        val words: List<Word>,
        val language: String,
    )

    val available: Boolean by lazy {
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
    fun load(asrPath: String, vadPath: String): Boolean =
        available && loadNative(asrPath, vadPath)

    /** The loaded model's languages, in its own order. Empty when no
     * model is loaded; the reason is in [lastError]. */
    fun languages(): List<String> =
        if (!available) emptyList() else languagesNative().toList()

    /**
     * Whole-audio recognition of mono 16 kHz float [pcm] in [language]
     * (exactly one of [languages]; ISO codes are matched
     * case-insensitively). [beam] is the full-context beam width (1 =
     * greedy and fastest; 0 = the engine default of 4). Null on any
     * failure, with the reason in [lastError]. An EMPTY words list is a
     * successful decode that produced no words: given the wrong-language
     * contract above, "no words" never implies "no speech".
     */
    fun transcribe(pcm: FloatArray, language: String, beam: Int = 4): Transcription? {
        if (!available) return null
        val bytes = transcribeNative(pcm, language, beam) ?: run {
            Log.w(TAG, "transcribe failed: " + lastError())
            return null
        }
        return parse(String(bytes, StandardCharsets.UTF_8))
    }

    /** Engine parallelism in the header's recommended shape; the
     * pin-to-big-cores policy around it is the caller's (TASK-1409). */
    fun setThreads(threads: Int) {
        if (available) setThreadsNative(threads)
    }

    /**
     * Loads the tinylid language-id model and, when [vadPath] is given,
     * its Silero VAD (detection then hears only speech). False on
     * failure; the reason is in [lastError].
     */
    fun loadLanguageId(lidPath: String, vadPath: String?): Boolean =
        available && lidLoadNative(lidPath, vadPath ?: "")

    /**
     * tinylid_detect: which of [candidates] ("en,ru,uz-Cyrl") the
     * speech is in; its probability lands in [pOut][0] when given.
     * Returns the detected code, "" when the verdict is "no speech /
     * none of the candidates", or null on a real failure (the reason
     * then is in [lastError]). Callers must never treat "" as a
     * language.
     */
    fun detectLanguage(pcm: FloatArray, candidates: String, pOut: FloatArray): String? {
        if (!available) return null
        return lidDetectNative(pcm, candidates, pOut)
    }

    /** Releases both loaded models. Idempotent: a second call is a
     * no-op, and calls after it fail cleanly in [lastError]. */
    fun free() {
        if (available) freeNative()
    }

    /** The engine's (or the bridge's precondition) last error reason,
     * valid until the next engine call. Empty after success. */
    fun lastError(): String =
        if (available) String(lastErrorNative() ?: ByteArray(0), StandardCharsets.UTF_8)
        else "bridge unavailable"

    /**
     * The bridge's transcribe output: line 1 is the file language,
     * each further line one JSON array of word objects as the engine
     * emitted it. A malformed line fails the whole parse: the engine's
     * JSON contract is trusted no further than this parser (the
     * whistle review's rule), and a half-parsed transcript is worse
     * than a null the caller already handles.
     */
    private fun parse(raw: String): Transcription? = try {
        val lines = raw.split('\n')
        val language = lines.first()
        val words = buildList {
            lines.drop(1).forEach { line ->
                val arr = JSONArray(line)
                for (i in 0 until arr.length()) {
                    val w = arr.getJSONObject(i)
                    add(Word(
                        text = w.getString("text"),
                        startSec = w.getDouble("start"),
                        endSec = w.getDouble("end"),
                    ))
                }
            }
        }
        Transcription(words = words, language = language)
    } catch (e: JSONException) {
        Log.w(TAG, "malformed engine output: " + e.message)
        null
    }

    private external fun loadNative(asrPath: String, vadPath: String): Boolean
    private external fun languagesNative(): Array<String>
    private external fun transcribeNative(pcm: FloatArray, language: String, beam: Int): ByteArray?
    private external fun setThreadsNative(threads: Int)
    private external fun lidLoadNative(lidPath: String, vadPath: String): Boolean
    private external fun lidDetectNative(pcm: FloatArray, candidates: String, pOut: FloatArray): String?
    private external fun freeNative()
    private external fun lastErrorNative(): ByteArray?
}
