package com.antivocale.app.audio

/**
 * TASK-1041: the pure arithmetic of segment-based resume. Instead of
 * decode-and-discarding 0..offset (O(offset) of codec time), the remaining
 * input is remuxed at packet level into segment files, each decoded from its
 * own zero with a bounded overlap head that is discarded, so a multi-hour
 * resume costs O(remaining + ~30s per segment boundary) instead of O(offset).
 *
 * Everything here is in the pipeline's canonical timeline: 16 kHz OUTPUT
 * samples. The mapping between the container's packet grid and that timeline
 * is frame-exact for the fixed-frame codecs this path serves (every packet
 * decodes to a constant sample count, and AudioPreprocessor.resampleFloat
 * emits floor(size/ratio) outputs per buffer, so the full decode's output
 * counting is exactly frameIndex * floor(frameSamples * 16000 / inputRate)).
 * The resume offset itself was derived from that same counting, so planner
 * coordinates, the discard boundaries and the checkpoint ledger all speak
 * one arithmetic.
 *
 * Exactness contract: a segment decode differs from the uninterrupted decode
 * ONLY at its first output buffer (the resampler's out-of-window taps and
 * the decoder's warmup; interior buffers are the same packets decoded the
 * same way). The overlap+discard window is sized to place every boundary far
 * past that first buffer, so the assembled stream is sample-exact against
 * the uninterrupted baseline. The buffer-partition assumption (one
 * MediaCodec output buffer per packet frame) is a device-leg check
 * (TASK-1041 AC #6).
 *
 * Pure Kotlin, no Android imports: the StreamResume/AudioDurationPolicy
 * pattern, JVM-testable.
 
 * Per-format disposition: see [remuxSupported] (the canonical table).*/
object SegmentedResume {

    /** How much audio BEFORE each boundary the segment re-decodes and
     *  discards. 30s per the task's design; far past the one poisoned first
     *  buffer the exactness contract needs, cheap at ~30s per boundary. */
    const val OVERLAP_SECONDS = 30

    /** Nominal distance between boundaries. 10 minutes: the ~30s overlap is
     *  5% overhead, and a crash mid-segment loses only that segment's
     *  un-checkpointed chunk tail (chunks checkpoint as they are emitted,
     *  so the loss equals the old path's in-flight chunk in the common
     *  case). */
    const val SEGMENT_TARGET_SECONDS = 600

    /** The tail bound: a nominal boundary closer than this to the file end
     *  is not taken, and the running segment extends to EOF. Fragmenting
     *  the final minute into its own segment buys nothing. */
    const val MIN_SEGMENT_SECONDS = 60

    /** A discard below this cannot be trusted to cover the first poisoned
     *  buffer: plans whose FIRST discard would be smaller fall back to the
     *  plain decode-and-discard path (which is then cheaper anyway). */
    const val MIN_GUARD_OUTPUT_SAMPLES = 16000L

    /** Silence snapping, SilenceAwareCutPlacer-compatible: 20ms frames over
     *  the 16 kHz stream, a 2s backward-only window. */
    const val SILENCE_FRAME_OUTPUT_SAMPLES = 320L
    const val SNAP_WINDOW_SECONDS = SilenceAwareCutPlacer.SEARCH_WINDOW_SECONDS

    /**
     * The packet grid of a fixed-frame codec. [frameSamples] is the decoded
     * sample count of ONE container packet at the decoder's output rate;
     * [outputSamplesPerFrame] is its 16 kHz footprint under the per-buffer
     * resampler. Packet k starts at output sample k * outputSamplesPerFrame,
     * which is what both the full decode and every segment decode count.
     */
    class Timeline(val frameSamples: Int, val inputSampleRate: Int) {
        val outputSamplesPerFrame: Long = frameSamples.toLong() * 16000L / inputSampleRate

        init {
            require(frameSamples > 0 && inputSampleRate > 0)
        }

        /** Global output sample where packet [frameIndex] starts. */
        fun outOfFrame(frameIndex: Long): Long = frameIndex * outputSamplesPerFrame

        /** The packet containing global output sample [out] (floor). */
        fun frameOfOutput(out: Long): Long = out / outputSamplesPerFrame
    }

    /**
     * One segment: packets [decodeStartFrame, decodeEndFrameExclusive) are
     * remuxed into a container the decoder opens from its own zero; the
     * first [discardOutputSamples] decoded outputs are discarded, and
     * emission spans the global output range
     * [boundaryOutputSamples, endOutputSamples).
     */
    data class Segment(
        // Tiling invariant: boundaryOutputSamples == the previous segment's
        // endOutputSamples (pinned by boundaries_tileTheRemainingSpan_exactly).
        val decodeStartFrame: Long,
        /** Long.MAX_VALUE means "to the container's end" (the last segment). */
        val decodeEndFrameExclusive: Long,
        val boundaryOutputSamples: Long,
        val endOutputSamples: Long,
        val discardOutputSamples: Long,
    )

    class Plan(
        val segments: List<Segment>,
        val resumeOffsetSamples: Long,
        val totalOutputSamples: Long,
        val timeline: Timeline,
    ) {
        /** The overlap dividend: decoded-and-discarded seconds this resume
         *  pays BEYOND the remaining audio (the O(remaining + ~30s) bound's
         *  second term, measurable). */
        val extraDecodedSeconds: Double =
            segments.sumOf { it.discardOutputSamples.toDouble() } / 16000.0
    }

    /**
     * A silence map over the OUTPUT stream, 20ms frames (the
     * SilenceAwareCutPlacer frame). [isSilent] must answer for frame indexes
     * below [frameCount]; out-of-range queries mean "unknown, not silent".
     * Production supplies null (building a real map costs O(offset) of
     * decode, defeating the purpose): interior boundaries sit on the packet
     * grid either way (plan floors them onto it, the TASK-1041 carry's
     * no-split contract), and join quality no longer reaches the output
     * because the carried chunker places every cut on the global stream.
     * The seam exists so a cheap index (a recorder's VAD sidecar, a cached
     * energy map) can bias boundaries toward pauses without changing the
     * arithmetic.
     */
    interface SilenceIndex {
        val frameCount: Int
        fun isSilent(frameIndex: Int): Boolean
    }

    /**
     * Plans the segmented resume of [resumeOffsetSamples]..[totalOutputSamples]
     * over the fixed-frame packet grid [timeline], or null when the path is
     * inapplicable (not a resume, offset at or past the end, sub-frame grid):
     * null sends the caller to the plain decode-and-discard path, which for
     * an at-or-past-end offset carries the loud refusal the old path throws.
     */
    fun plan(
        frameSamples: Int,
        inputSampleRate: Int,
        totalOutputSamples: Long,
        resumeOffsetSamples: Long,
        silence: SilenceIndex? = null,
        timeline: Timeline = Timeline(frameSamples, inputSampleRate),
    ): Plan? {
        if (frameSamples <= 0 || inputSampleRate <= 0) return null
        val tl = timeline
        // Sub-frame grid guard (NOT dead: 1 frame at 48 kHz gives
        // 16000/48000 = 0 output samples per frame by integer division, and
        // every frameOfOutput below divides by it): null = fallback, per the
        // plan contract. Pinned live by plan_refusesDegenerateInputs.
        if (tl.outputSamplesPerFrame <= 0L) return null
        if (resumeOffsetSamples <= 0L) return null
        if (resumeOffsetSamples >= totalOutputSamples) return null

        val segments = mutableListOf<Segment>()
        var boundary = resumeOffsetSamples
        var decodeStartFrame = decodeStartFrameFor(boundary, tl, floorAt = 0L)
        // The first segment must owe a real discard; a tiny offset is served
        // cheaper (and identically) by the plain discard path.
        val firstDiscard = boundary - tl.outOfFrame(decodeStartFrame)
        if (firstDiscard < MIN_GUARD_OUTPUT_SAMPLES) return null

        while (true) {
            val nominal = boundary + SEGMENT_TARGET_SECONDS * 16000L
            if (nominal + MIN_SEGMENT_SECONDS * 16000L >= totalOutputSamples) {
                segments.add(Segment(
                    decodeStartFrame = decodeStartFrame,
                    decodeEndFrameExclusive = Long.MAX_VALUE,
                    boundaryOutputSamples = boundary,
                    endOutputSamples = totalOutputSamples,
                    discardOutputSamples = boundary - tl.outOfFrame(decodeStartFrame),
                ))
                break
            }
            val snapped = snap(nominal, silence)
                .let {
                    // TASK-1041 carry: the boundary must sit ON the packet
                    // grid. The carried chunker's silence floor is computed
                    // over whatever its accumulator holds when the emission
                    // threshold trips, and the threshold trips on an append
                    // boundary; a boundary inside a decoder buffer would let
                    // the resumed stream's budget cap split that buffer and
                    // trip the floor one piece early, shifting the cut off
                    // the baseline's grid. Flooring onto the grid moves a
                    // boundary at most one frame (<= perFrame output
                    // samples) earlier, never forward past the silence
                    // choice.
                    tl.outOfFrame(tl.frameOfOutput(it))
                }
                .let {
                    // The min-segment clamp runs AFTER the grid floor
                    // (review 2026-12-02): clamping before would let the
                    // floor pull the boundary back below the minimum.
                    // Silence may pull earlier, but never below one minimum
                    // segment away from the previous boundary.
                    maxOf(it, boundary + MIN_SEGMENT_SECONDS * 16000L)
                }
            val nextDecodeStart = decodeStartFrameFor(snapped, tl, floorAt = 0L)
            // This segment's packets run to the NEXT boundary itself (the
            // payload must reach its endOutputSamples); the overlap tail
            // [next boundary minus the window, next boundary) is what the
            // next segment re-decodes as its own discarded head.
            val decodeEnd = tl.frameOfOutput(snapped) + 1
            segments.add(Segment(
                decodeStartFrame = decodeStartFrame,
                decodeEndFrameExclusive = decodeEnd,
                boundaryOutputSamples = boundary,
                endOutputSamples = snapped,
                discardOutputSamples = boundary - tl.outOfFrame(decodeStartFrame),
            ))
            boundary = snapped
            decodeStartFrame = nextDecodeStart
        }
        return Plan(segments, resumeOffsetSamples, totalOutputSamples, tl)
    }

    /** The packet whose output position starts the decode for a boundary:
     *  one overlap window before it, floored at [floorAt] packets. The
     *  boundary lands strictly past the first packet (the discard is
     *  positive) because the overlap dwarfs one frame. */
    private fun decodeStartFrameFor(boundary: Long, tl: Timeline, floorAt: Long): Long =
        maxOf(tl.frameOfOutput(boundary - OVERLAP_SECONDS * 16000L), floorAt)

    /**
     * Silence-aware boundary snapping (AC #2): the silent 20ms frame whose
     * START is nearest the nominal cut, inside the backward-only window,
     * cut at the frame START exactly like SilenceAwareCutPlacer.chooseCut
     * (the semantic twin; this one reads a boolean SilenceIndex instead of
     * that placer's O(offset) RMS array - a pause's tail rides the segment
     * being closed). No qualifying frame, or no map: the nominal position
     * stands. The caller floors whatever this returns onto the packet grid
     * afterwards (the carry's no-split contract).
     */
    private fun snap(nominal: Long, silence: SilenceIndex?): Long {
        if (silence == null) return nominal
        val ideal = (nominal / SILENCE_FRAME_OUTPUT_SAMPLES).toInt()
        val windowFrames = (SNAP_WINDOW_SECONDS * 16000L / SILENCE_FRAME_OUTPUT_SAMPLES).toInt()
        var chosen = -1
        var bestDistance = Long.MAX_VALUE
        val first = maxOf(0, ideal - windowFrames)
        for (i in first..ideal) {
            if (i >= silence.frameCount) break
            if (!silence.isSilent(i)) continue
            val start = i.toLong() * SILENCE_FRAME_OUTPUT_SAMPLES
            val center = start + SILENCE_FRAME_OUTPUT_SAMPLES / 2
            val distance = Math.abs(center - nominal)
            if (distance < bestDistance) {
                bestDistance = distance
                chosen = i
            }
        }
        return if (chosen < 0) nominal else chosen.toLong() * SILENCE_FRAME_OUTPUT_SAMPLES
    }

    // ---- AC #3 decision table: which formats take the segmented path ----

    /**
     * Decoded OUTPUT sample count of one container packet, per codec:
     * AAC-LC 1024 (every profile), MP3 1152 (MPEG-1) or 576 (MPEG-2/2.5,
     * sample rates at or below 24 kHz), Opus 960 (MediaCodec's Opus decoder
     * always outputs 48 kHz). Null for anything else: the format falls back
     * to decode-and-discard with the limitation documented per format in
     * [remuxSupported]'s table.
     */
    fun frameSamplesFor(mime: String, inputSampleRate: Int): Int? = when (mime) {
        // MediaFormat.MIMETYPE_AUDIO_AAC (string literal: this file stays Android-free)
        "audio/mp4a-latm" -> 1024
        "audio/mpeg" -> if (inputSampleRate <= 24000) 576 else 1152
        "audio/opus" -> 960
        else -> null
    }

    /**
     * Whether packet-exact remux is supported for [mime] on [sdkInt]. The
     * per-format disposition (AC #3):
     *
     * - audio/mp4a-latm (m4a/aac): SEGMENTED. MP4 muxer, AAC frames are
     *   exactly 1024 samples, packet copy is frame-exact. The primary
     *   format of the WhatsApp/share pipelines.
     * - audio/mpeg (mp3): SEGMENTED. MP4 muxer carrying an MP3 track; MP3
     *   Layer III frames decode to a constant 1152/576 samples. MediaMuxer
     *   MP3-in-MP4 support is version-dependent on some OEM builds, so the
     *   remuxer treats ANY muxer failure as a per-run fallback, never an
     *   error (the same table entry covers both).
     * - audio/opus (ogg): SEGMENTED on API 29+ only (MUXER_OUTPUT_OGG);
     *   below that the fallback applies. Granule rewriting is MediaMuxer's
     *   job; the head discard absorbs the pre-skip semantics at the segment
     *   start. Pending the device leg (AC #6).
     * - audio/raw (wav): FALLBACK, by design, not by failure. There is no
     *   codec decode to skip: MediaCodec on audio/raw is a pass-through
     *   buffer copy, so decode-and-discard on a WAV costs IO and resampler
     *   time (seconds to tens of seconds for 3h), not the codec minutes the
     *   task targets; packet-exact block alignment for a remux is not
     *   exposed by the extractor. Documented limitation: WAV resumes stay
     *   on the current path deliberately.
     * - everything else (flac, vorbis, AMR, exotic): FALLBACK, no
     *   fixed-frame guarantee to plan against.
     */
    fun remuxSupported(mime: String, sdkInt: Int): Boolean = when (mime) {
        "audio/mp4a-latm" -> true
        "audio/mpeg" -> true
        "audio/opus" -> sdkInt >= 29
        else -> false
    }
}
