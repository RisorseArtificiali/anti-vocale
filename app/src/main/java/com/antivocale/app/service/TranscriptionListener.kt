package com.antivocale.app.service

import com.antivocale.app.transcription.TimedSegment

/**
 * Callback interface for transcription lifecycle events.
 * Implemented by the Android service layer to handle UI/Android-specific concerns
 * (notifications, broadcasts, clipboard). The orchestrator calls these methods
 * during transcription; the service translates them into Android actions.
 */
interface TranscriptionListener {

    /** Processing phase changed (e.g., "Processing audio...", "Generating text...") */
    fun onStatusUpdate(message: String)

    /** Indeterminate progress during model loading or preprocessing */
    fun onIndeterminateProgress(message: String)

    /** Determinate progress update during chunk processing */
    fun onProgress(
        contentText: String,
        progressPercent: Int,
        etaText: String,
        durationSeconds: Int,
        startTimeMillis: Long,
        queuedCount: Int
    )

    /**
     * Interim transcription result from progressive/VAD/pipeline mode.
     *
     * Chunk metadata (TASK-242) lets the listener offer prev/next navigation through
     * completed chunks on the in-progress notification. Defaults preserve the
     * "no chunk context" case (e.g. a single streaming partial).
     *
     * - [chunkIndex]: 0-based index of the chunk that just completed (-1 if not chunk-based).
     * - [chunkText]: that chunk's own text (null if not chunk-based).
     * - [totalChunks]: total chunk count for this job (0 if not chunk-based / unknown).
     */
    fun onInterimResult(
        contentText: String,
        bigText: String,
        subText: String,
        chunkIndex: Int = -1,
        chunkText: String? = null,
        totalChunks: Int = 0
    )

    /**
     * TASK-186: early-preview text from the head of chunk 0 on a multi-chunk
     * pipeline run. Interim-only by contract: it lands on no final state and
     * the real chunk 0 result (delivered through [onInterimResult] moments
     * later) replaces it on every surface. Deliberately carries NO chunk
     * metadata so an implementation cannot record it as a completed chunk.
     */
    fun onPreviewResult(chunkText: String) {}

    /**
     * TASK-1409 B2-fix2 (rule C): the run's deliverable row changed id
     * mid-flight (the engine-fallback rerun landed the session's partial
     * on the OLD row and continues on a NEW one, so the partial survives
     * beside the fresh transcript). Implementations that key bookkeeping
     * on the task id (the service's reply records, its in-flight cancel
     * target) follow the rename; there is no terminal meaning here, the
     * rerun keeps delivering through the normal callbacks under the new
     * id.
     */
    fun onTaskIdReassigned(fromTaskId: String, toTaskId: String) {}

    /** Transcription completed successfully */
    fun onSuccess(
        taskId: String,
        resultText: String,
        isShareRequest: Boolean,
        sourcePackage: String?,
        durationMs: Long,
        confidence: Float? = null,
        detectedLanguage: String? = null,
        isPartial: Boolean = false,
        failedChunkCount: Int = 0,
        /** TASK-450: the request was streamed without silence stripping after
         *  the VAD path would have refused it (device memory ceiling). */
        streamedWithoutVad: Boolean = false,
        /** GH #92: the subtitle cues (sentence-level when token timing exists,
         *  else one per chunk), empty when no honest timing exists. */
        segments: List<TimedSegment> = emptyList(),
        /** GH #43: the fast backend a two-pass run refined (its display
         *  name), or the DualRefinementPolicy.NOT_REFINED token when the first pass was
         *  delivered unrefined. Null on single-model runs. */
        refinementOutcome: String? = null,
        /** TASK-583 (GH #110): the delivered single-model transcript matched
         *  the repetition-loop detector; the result notification warns. */
        repetitionSuspected: Boolean = false,
    )

    /** Transcription or backend loading failed */
    fun onError(
        taskId: String,
        errorCode: String,
        errorMessage: String,
        isShareRequest: Boolean,
        isNoModelError: Boolean,
        durationMs: Long,
        /** TASK-625: a memory-class failure (typed, see
         * [com.antivocale.app.transcription.isMemoryClassFailure]); the error
         * notification offers the Memory-protection action for these. */
        isMemoryFailure: Boolean = false,
        /** TASK-785: the audio itself failed to decode (a
         * [com.antivocale.app.audio.AudioPreprocessor.PreprocessingError],
         * directly or as a PipelineFailure cause). The errorCode vocabulary
         * cannot express this (decode failures ride INFERENCE_ERROR like
         * every other inference failure), and the Open Transcribe contract
         * needs DECODE_FAILED separated from UNEXPECTED. */
        isDecodeError: Boolean = false,
        /** TASK-1105: the run had conclusive no-speech evidence; the notification picks the honest title. */
        noSpeech: Boolean = false,
        /** TASK-1409 B1: the failure is a TinyASR download offer (the heard
         *  language is covered only by a NON-installed pack); the error
         *  notification's action opens the Models screen. */
        isDownloadOfferError: Boolean = false,
        /** TASK-1409 B2-fix (rule 2): the honest set-aside error. The
         *  notification opens the Models screen too, but its action label
         *  must NEVER read as "download the pack": the pack is installed,
         *  and the retry card lives there. */
        isSetAsideError: Boolean = false,
    )

    companion object {
        /**
         * TASK-1409 B1-fix (review rule 7c): the errorCode the orchestrator
         * emits for the TYPED language refusals (a heard or pinned language
         * no installed pack covers, the download-offer class). The Open
         * Transcribe bridge matches this exact value to answer the
         * contract's UNSUPPORTED_LANGUAGE, so the two sides share one
         * constant instead of a cross-file literal.
         */
        const val ERROR_CODE_UNSUPPORTED_LANGUAGE = "UNSUPPORTED_LANGUAGE"
    }
}
