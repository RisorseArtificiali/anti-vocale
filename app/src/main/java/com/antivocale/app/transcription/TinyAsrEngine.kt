package com.antivocale.app.transcription

/**
 * TASK-1409: the engine seam [TinyAsrBackend] drives. [TinyAsrNative] is
 * the production implementation (JNI over the source-built libtinyasr);
 * the interface exists so the backend's discipline (the single-flight
 * bracket, the file-before-models close ordering, the language choice)
 * is JVM-testable with a fake engine, the pattern the JVM suite runs
 * with the real engine absent (TASK-1408's proven shape).
 */
internal interface TinyAsrEngine {

    /** One word of the engine's output: text with its times in seconds. */
    data class Word(
        val text: String,
        val startSec: Double,
        val endSec: Double,
    )

    val available: Boolean

    fun load(asrPath: String, vadPath: String): Boolean

    fun languages(): List<String>

    /**
     * Opens ONE piecewise transcription in [language] (exactly one of
     * [languages]). Returns the file's own code for that language, or
     * null on failure (the reason then is in [lastError]).
     */
    fun beginTranscription(language: String, beam: Int): String?

    /**
     * Feeds one piece of mono 16 kHz float audio and returns the words
     * the engine has ready (times in seconds from the transcription's
     * start). Null on failure.
     */
    fun pushChunk(pcm: FloatArray): List<Word>?

    /** Ends the audio and returns the final ready words. Null on failure. */
    fun finishTranscription(): List<Word>?

    /** Closes the open transcription. Idempotent; safe at any point. */
    fun closeTranscription()

    fun setThreads(threads: Int)

    fun loadLanguageId(lidPath: String, vadPath: String?): Boolean

    /**
     * tinylid_detect over [candidates] ("" when the verdict is no speech
     * / none of the candidates), or null on a real failure. The verdict
     * pairs the code with its probability: the JNI out-parameter never
     * crosses this seam.
     */
    fun detectLanguage(pcm: FloatArray, candidates: String): TinyAsrLanguageChoice.Verdict?

    fun free()

    fun lastError(): String
}
