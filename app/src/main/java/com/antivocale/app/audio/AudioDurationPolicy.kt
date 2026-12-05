package com.antivocale.app.audio

/**
 * Single source of truth for audio-duration ceilings and the long-audio
 * warning decision (spec: docs/superpowers/specs/2026-09-01-audio-duration-cap-design.md).
 *
 * Pure Kotlin, no Android imports: memory readings enter as parameters so the
 * whole policy is JVM-testable.
 */
object AudioDurationPolicy {

    /**
     * TASK-1122 increment 4 (GH #190): the streaming path refuses NO
     * duration. The decode is chunked and stays heap-flat, marathon rows
     * spill to parts (TASK-1122 increments 1-3), and sessions checkpoint
     * and resume, so battery, free disk for checkpoints and patience are
     * the only real bounds; the whole-file clamp keeps its own absolute
     * ceiling ([SESSION_MAX_SECONDS]) so a big heap cannot invite an 8h
     * whole-file decode when the streaming path exists.
     */
    const val STREAM_NO_CEILING_SECONDS = Long.MAX_VALUE

    /**
     * The whole-file arm's absolute clamp ceiling. TASK-1037 chose the
     * value (4h); the CursorWindow row-math rationale it rested on was
     * replaced by the TASK-1122 parts spill, and what remains is policy:
     * a big heap must not invite an 8h whole-file decode when the
     * streaming path exists. Also the OpenTranscribe live-spool PCM bound
     * (TASK-930, its own disk-derived rationale, unchanged).
     */
    const val SESSION_MAX_SECONDS = 4 * 3600L

    /** Whole-file path clamp floor; also the fail-open value. */
    const val VAD_MIN_SECONDS = 600L

    /** Whole-file path clamp ceiling (see [SESSION_MAX_SECONDS]; reached only with a huge heap). */
    const val VAD_MAX_SECONDS = SESSION_MAX_SECONDS

    /** 16kHz mono FloatArray bytes per second of audio. */
    const val PCM_BYTES_PER_SECOND = 64 * 1024L

    /** Peak copies budgeted: merge peaks at 2x-of-final (final included) plus the VAD copy. */
    const val PCM_PEAK_COPIES = 3L

    enum class DecodePath { STREAMING, WHOLE_FILE_PCM }

    data class WarnDecision(
        val showDialog: Boolean,
        /** Estimated compute time, rounded UP to the minute. */
        val estimateMinutes: Long,
        /** Audio length, rounded UP to the minute; the dialog reads both from here. */
        val durationMinutes: Long,
        /** True when the estimate came from the cold-start fallback (fewer than 2 calibration samples). */
        val isRough: Boolean,
    )

    /**
     * WHOLE_FILE_PCM budgets the binding constraint. The decoded FloatArray lives
     * in the dalvik heap (no largeHeap in the manifest), so the heap, not system
     * RAM, caps large arrays: budget = min(availRam/4, maxHeap/2) over 3 PCM
     * copies, clamped to [VAD_MIN_SECONDS, VAD_MAX_SECONDS]. Either reading null
     * or <= 0 fails open to the floor, matching the pre-1.12 flat cap.
     */
    /**
     * Fable adversarial review (GH #91 class): the measured-decode overrun
     * decision. A container whose DECLARED duration under-reports the
     * stream passes both pre-decode gates on the lie, so the decode loop
     * decides on the DECODED sample count alone; this returns the measured
     * seconds when they exceed the ceiling, null while within budget.
     */
    fun overrunSeconds(decodedSamples: Int, sampleRate: Int, ceilingSeconds: Long): Double? {
        val measured = decodedSamples.toDouble() / sampleRate
        return if (measured > ceilingSeconds) measured else null
    }

    fun ceilingSeconds(path: DecodePath, availableRamBytes: Long?, maxHeapBytes: Long?): Long {
        // TASK-1122 increment 4 (GH #190): unbounded. The Long-typed
        // ceiling keeps [warnDecision]'s range check degenerate but sane
        // (the dialog then covers every duration above the threshold).
        if (path == DecodePath.STREAMING) return STREAM_NO_CEILING_SECONDS
        // The fail-open default (VAD_MIN_SECONDS of bytes / 3 copies = 200s,
        // coerced back up to the 600s floor) converges to the old direct
        // fail-open; the normal path is the same arithmetic.
        val budgetBytes = retentionBudgetBytes(availableRamBytes, maxHeapBytes)
        return (budgetBytes / (PCM_PEAK_COPIES * PCM_BYTES_PER_SECOND))
            .coerceIn(VAD_MIN_SECONDS, VAD_MAX_SECONDS)
    }

    /**
     * The heap-only half of the whole-file bound: the same divisor and
     * clamps as [ceilingSeconds] minus the RAM term of the min(), so the
     * result is a per-DEVICE constant (the dalvik heap limit never moves
     * for the process's life). The pre-copy gate classifies a duration
     * refusal against it: over this bound no memory recovery can admit
     * the file (terminal), between it and the RAM-derived ceiling the
     * refusal is pressure-bound and clears on retry. Null on an
     * unreadable heap is the fail-open SHAPE: with no stable bound to
     * compare against, the caller must treat the refusal as retryable.
     */
    fun heapOnlyCeilingSeconds(maxHeapBytes: Long?): Long? {
        if (maxHeapBytes == null || maxHeapBytes <= 0L) return null
        return ((maxHeapBytes / 2L) / (PCM_PEAK_COPIES * PCM_BYTES_PER_SECOND))
            .coerceIn(VAD_MIN_SECONDS, VAD_MAX_SECONDS)
    }

    /**
     * TASK-728: the RAW byte budget (min(ram/4, heap/2)) the whole-file
     * arm budgets over; consumers apply their own divisor. The runtime
     * retention guard divides by PCM_PEAK_COPIES like [ceilingSeconds]
     * (the 1.13.2 crash device died at ~77MB retained; the undivided
     * budget would trip too late to prevent it).
     * The runtime guard compares ACTUAL retained bytes against it, so no
     * metadata is needed and unreadable durations are covered. Fail-open
     * to the 10-minute equivalent when either reading is missing (the
     * policy's standing convention), still bounded.
     */
    fun retentionBudgetBytes(availableRamBytes: Long?, maxHeapBytes: Long?): Long {
        val ram = availableRamBytes ?: return VAD_MIN_SECONDS * PCM_BYTES_PER_SECOND
        val heap = maxHeapBytes ?: return (VAD_MIN_SECONDS * PCM_BYTES_PER_SECOND)
        if (ram <= 0L || heap <= 0L) return VAD_MIN_SECONDS * PCM_BYTES_PER_SECOND
        return minOf(ram / 4L, heap / 2L)
    }

    /** TASK-1060.4: how the speaker-labeling pass gets its audio. */
    enum class SpeakerPass {
        /** The run retains its decoded chunks and diarizes them whole. */
        WHOLE_FILE,
        /** The pass re-decodes the file and diarizes it window by window. */
        WINDOWED,
    }

    /**
     * TASK-1060.4: the TASK-597 gate as a decision. Retaining a streaming
     * run's chunks for the whole-file pass costs the whole-file PCM budget,
     * so a source longer than [wholeFileCeilingSeconds] takes the windowed
     * pass instead. An unreadable duration (null or non-positive) keeps the
     * whole-file pass: the TASK-728 runtime guard still measures what is
     * actually retained and switches the run to the windowed pass at the
     * budget.
     */
    fun speakerPass(sourceDurationSeconds: Double?, wholeFileCeilingSeconds: Long): SpeakerPass =
        if (sourceDurationSeconds != null && sourceDurationSeconds > wholeFileCeilingSeconds) SpeakerPass.WINDOWED
        else SpeakerPass.WHOLE_FILE

    /** Advisory dialog threshold, above 30 minutes. */
    const val WARN_THRESHOLD_SECONDS = 1800L

    /**
     * TASK-1037 (GH #190): the resumable-session engage threshold. Only a
     * pipelined run at least this long creates a transcription session
     * (shorter files re-run faster than a resume would save); the plan's
     * recommendation, equal to the warn threshold, so the runs that get
     * the "this will take a while" dialog are exactly the runs that can
     * now be paused and resumed. The streaming valve TASK-1037 raised is
     * gone entirely (TASK-1122 increment 4); this threshold stays:
     * sessions are about surviving kills, and a 40-minute run is already
     * worth checkpointing.
     */
    const val SESSION_MIN_SECONDS = WARN_THRESHOLD_SECONDS

    /** The usePipeline rule, single source: streaming needs VAD off AND a
     *  chunking backend; everything else decodes whole-file PCM. */
    fun decodePathFor(vadEnabled: Boolean, maxChunkDurationSeconds: Int?): DecodePath =
        if (!vadEnabled && maxChunkDurationSeconds != null) DecodePath.STREAMING
        else DecodePath.WHOLE_FILE_PCM

    /**
     * TASK-450: with VAD on (whole-file PCM path) the memory-derived ceiling
     * can refuse a file the streaming path would accept. That refusal is a
     * configuration trap, not a hardware limit, so when the backend can
     * stream, fall back to the streaming path for that request instead of
     * failing. Duration-only on purpose: backend capability (a chunk cap and
     * no forced VAD-aligned chunking) is the caller's fact and lives in the
     * orchestrator's guards around this call. Since TASK-1122 increment 4
     * (GH #190) the streaming path refuses no duration, so EVERY duration
     * above the whole-file ceiling falls back. A non-positive duration
     * (unreadable metadata) stays on the whole-file path, whose post-decode
     * backstop still catches those files.
     */
    fun shouldFallBackToStreaming(
        durationSeconds: Double,
        wholeFileCeilingSeconds: Long,
    ): Boolean =
        durationSeconds > wholeFileCeilingSeconds

    /**
     * [decodePathFor] in a null-shaped form so the orchestrator consumes the
     * decision instead of restating the null-ness rule for a smart cast: the
     * chunk cap when this request streams, null when it decodes whole-file.
     */
    fun streamingChunkSeconds(vadEnabled: Boolean, maxChunkDurationSeconds: Int?): Int? =
        if (decodePathFor(vadEnabled, maxChunkDurationSeconds) == DecodePath.STREAMING) maxChunkDurationSeconds
        else null

    /**
     * Estimate tiering: the on-device calibration (calibration-sufficient
     * samples, per TranscriptionCalibrator.CalibrationProfile.hasEstimate) wins
     * even when slower than the family fallback, because optimism is the
     * failure mode. A non-positive fallback RTF falls back to 1x real time
     * (rtfEstimate is a free constructor parameter; a bad value must not yield
     * Infinity).
     */
    fun resolveEstimateMsPerSec(calibratedMsPerSec: Float?, calibrated: Boolean, fallbackRtf: Float): Float =
        if (calibrated && calibratedMsPerSec != null && calibratedMsPerSec > 0f) calibratedMsPerSec
        else 1000f / fallbackRtf.coerceAtLeast(0.001f).coerceAtMost(1000f)

    /**
     * No dialog when duration exceeds the ceiling on the WHOLE-FILE path: the
     * pre-read refusal already carries the actionable message, and a dialog
     * there would promise a transcription that is then refused. The streaming
     * ceiling is unbounded (TASK-1122 increment 4), so on that path the
     * dialog covers every duration above the warn threshold; the arithmetic
     * stays exact with [STREAM_NO_CEILING_SECONDS] because the range check
     * only ever compares against it, never adds.
     */
    fun warnDecision(
        durationSeconds: Long,
        ceilingSeconds: Long,
        estimateMsPerSec: Float,
        dialogCapable: Boolean,
        calibrated: Boolean = true,
    ): WarnDecision {
        // Inclusive of the ceiling itself: validateDuration refuses only ABOVE
        // it, so a file exactly at the ceiling is transcribed and deserves the
        // advisory most (it is the longest accepted case).
        val show = dialogCapable &&
            durationSeconds in (WARN_THRESHOLD_SECONDS + 1)..ceilingSeconds
        if (!show) return WarnDecision(false, 0L, durationSeconds.ceilMinutes(), !calibrated)
        val minutes = kotlin.math.ceil(durationSeconds * estimateMsPerSec / 1000f / 60f)
        return WarnDecision(true, minutes.toLong(), durationSeconds.ceilMinutes(), !calibrated)
    }

    private fun Long.ceilMinutes(): Long = kotlin.math.ceil(this / 60.0).toLong()
}
