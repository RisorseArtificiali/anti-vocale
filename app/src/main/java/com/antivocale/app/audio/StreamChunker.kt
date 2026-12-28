package com.antivocale.app.audio

/**
 * TASK-1321/1326: the ONE cap-to-samples rule every chunking consumer
 * shares (the streaming chunker's emission threshold, the whole-file VAD
 * merge limit, and chunkFloatAudio's fixed-window boundary). The product
 * is computed and clamped in Long, so a cap no Int sample count can
 * express reads as effectively uncapped instead of wrapping Int negative
 * and crashing its consumer (the 27/12 device crash class TASK-1321
 * closed in the chunker; 1326 closed the sibling edges).
 *
 * [headroomSamples] is what the consumer ADDS to the product before
 * comparing: the chunker's append threshold sums the placer's search
 * window, so it passes that window or the clamped value would wrap again
 * at exactly that addition. Consumers that only compare the product
 * itself pass nothing.
 *
 * A non-positive [capSeconds] clamps to 0 because the product genuinely
 * is empty; consumers go further and read a non-positive cap as no cap
 * at all ([positiveCapSeconds] below, TASK-1332), since zero-length
 * chunks express nothing either.
 */
internal fun clampedCapSamples(sampleRate: Int, capSeconds: Int, headroomSamples: Long = 0L): Long =
    minOf(
        sampleRate.toLong() * capSeconds.toLong(),
        Int.MAX_VALUE.toLong() - headroomSamples,
    ).coerceAtLeast(0L)

/**
 * TASK-1332: the non-positive-cap READING half of the contract above,
 * extracted from the chunker so every consumer that WINDOWS audio
 * answers it the ONE way: a cap that bounds nothing is NO cap (the
 * whole-file shape), never a zero-length window. The chunker's emission
 * threshold, the placer's cut grid, and chunkFloatAudio's fixed windows
 * all normalize here; raw, a degenerate cap left the cut grid appending
 * forever (an allocation spin) or crashed a fixed window on an empty
 * range. Deliberate exception: the whole-file VAD merge limit
 * (AudioPreprocessor.vadMergeLimitSeconds) coerces a degenerate cap to
 * its own 1s grouping floor instead of no-cap, so it stays off this
 * rule. Direct-call defense only: every shipped producer guards cap > 0
 * (the TASK-1326 premise: catalog and family caps are
 * takeIf { it > 0 }, the RAM policy only tightens under them).
 */
internal fun positiveCapSeconds(capSeconds: Int?): Int? = capSeconds?.takeIf { it > 0 }

/**
 * TASK-1041 (chunker-accumulator carry): the streaming chunker factored out
 * of AudioPreprocessor.prepareAudioStream's decode loop. Owns the
 * accumulate/placeCut/emit rule and the EOS tail flush as plain state over
 * appended 16 kHz output buffers, so a resumed stint can hold ONE instance
 * across all its remuxed segments: the accumulator (the not-yet-cut tail)
 * carries across segment joins and cuts keep landing on the grid the
 * uninterrupted baseline used, instead of re-cutting at segment-local
 * silence (the 195-vs-186 chunk drift the first device leg measured).
 *
 * The no-split contract the carry relies on: cut placement depends only on
 * the appended sample stream and on where the emission threshold trips, and
 * the threshold trips on an append boundary; interior segment boundaries
 * therefore sit on the packet grid (SegmentedResume.plan snaps them), so
 * the resumed stream's per-segment budget cap never splits a decoder buffer
 * and its append boundaries coincide with the baseline's. A chunk that
 * straddles a join simply emits a moment later, once the next segment's
 * decode fills past the cap. Pinned by StreamChunkerTest's
 * split-vs-continuous property.
 *
 * Fresh-run shape unchanged: this is the same loop, the same
 * SilenceAwareCutPlacer calls, the same single-copy emission, factored
 * verbatim; StreamChunkerTest pins the equivalence against a reference copy
 * of the pre-factor code.
 */
internal class StreamChunker(
    private val outputSampleRate: Int,
    maxChunkDurationSeconds: Int?,
) {
    init {
        // TASK-1326: a zero rate used to surface as an ArithmeticException
        // from the null-cap elvis below (and a negative one as silently
        // negative thresholds); every production site passes
        // TARGET_SAMPLE_RATE, this pins the contract at the boundary.
        require(outputSampleRate > 0) {
            "outputSampleRate must be positive, was $outputSampleRate"
        }
    }

    private val accumulator = mutableListOf<FloatArray>()
    private var accumulatedSamples = 0

    /** TASK-1326: a non-positive cap bounds nothing, so it reads as NO cap
     *  (the whole-file shape) instead of spinning empty chunks at 0 or
     *  crashing NegativeArraySizeException on the first append: the low-end
     *  twin of the absurd-cap clamp below. No shipped producer passes one
     *  (catalog and family caps are takeIf { it > 0 }, the RAM policy only
     *  tightens under them); defense for the same class 1321 clamped. */
    private val cap: Int? = positiveCapSeconds(maxChunkDurationSeconds)

    /** Samples held past the last cut: under cap + lookahead after every
     *  append on CAPPED runs (the TASK-416 bound). With a null cap nothing
     *  ever cuts and the accumulator holds the whole stream until
     *  flushTail (the verbatim pre-factor whole-file shape). */
    val heldSamples: Int get() = accumulatedSamples

    /** Chunk size in OUTPUT samples; loop-invariant (both inputs are).
     * Unreachable-large when the backend chunks nothing (null cap).
     *
     * TASK-1321/1326: [clampedCapSamples] owns the Long-domain clamp; the
     * headroom here is the SAME SEARCH_WINDOW_SECONDS the append loop
     * adds, so if one moves the other must move with it. A non-null cap
     * past the clamp bound (~134216s at 16 kHz and up; no shipped producer
     * passes one since the llm lane's whole-file sentinel answers null,
     * TASK-1164) is read as effectively uncapped: no mid-stream cut and
     * the whole tail at EOS, the closest Int-expressible meaning of
     * "chunk nothing". */
    private val resampledChunkSamples: Int =
        clampedCapSamples(
            outputSampleRate,
            cap ?: Int.MAX_VALUE / outputSampleRate,
            SilenceAwareCutPlacer.SEARCH_WINDOW_SECONDS * outputSampleRate.toLong(),
        ).toInt()

    /**
     * Appends one decoded, resampled buffer and returns the chunks that
     * became ready (empty when none: the steady state allocates nothing).
     *
     * TASK-410 prototype A: do not flush at the exact cap. Hold the search
     * window of lookahead past it, then place the cut on the nearest
     * silence; all audio is kept. The placer reads the accumulator's own
     * segments (no merge copy) and the emission is ONE copy of the chunk.
     */
    fun append(decoded: FloatArray): List<FloatArray> {
        accumulator.add(decoded)
        accumulatedSamples += decoded.size
        // The null guard is the whole-file early-out, not an overflow
        // shield anymore: since the TASK-1321 clamp the threshold sum
        // always fits Int, so this only skips the loop's arithmetic
        // on uncapped runs (including a non-positive cap, TASK-1326).
        if (cap == null) return emptyList()
        val lookaheadSamples = SilenceAwareCutPlacer.SEARCH_WINDOW_SECONDS * outputSampleRate
        var ready: MutableList<FloatArray>? = null
        while (accumulatedSamples >= resampledChunkSamples + lookaheadSamples) {
            val cut = SilenceAwareCutPlacer.placeCut(
                accumulator, outputSampleRate, resampledChunkSamples, accumulatedSamples)
            val chunk = mergeAccumulated(accumulator, cut)
            accumulatedSamples -= chunk.size
            val list = ready ?: mutableListOf<FloatArray>().also { ready = it }
            list.add(chunk)
        }
        return ready ?: emptyList()
    }

    /**
     * Flushes the tail at end of stream and returns its pieces in order;
     * the LAST piece is the stream's final chunk (the caller marks it
     * isLast). Empty when nothing remains: the stream then ends on the last
     * mid-stream chunk, the pre-factor behavior.
     *
     * A tail larger than the cap is itself cut on silence here: the
     * mid-stream flush only fires once the lookahead fills, so a 30-32s
     * file under a 30s cap would otherwise hand the model one over-cap
     * chunk, which the fixed windower never did (TASK-410).
     */
    fun flushTail(): List<FloatArray> {
        var remaining = mergeAccumulated(accumulator, Int.MAX_VALUE)
        val pieces = mutableListOf<FloatArray>()
        while (remaining.isNotEmpty()) {
            if (cap == null || remaining.size <= resampledChunkSamples) {
                pieces.add(remaining)
                break
            }
            val cut = SilenceAwareCutPlacer.placeCut(
                listOf(remaining), outputSampleRate, resampledChunkSamples, remaining.size)
            pieces.add(remaining.copyOfRange(0, cut))
            remaining = remaining.copyOfRange(cut, remaining.size)
        }
        return pieces
    }

    /**
     * Merges accumulated FloatArray chunks and extracts up to [maxSamples]
     * samples. Remaining samples are left in the accumulator.
     */
    private fun mergeAccumulated(accumulator: MutableList<FloatArray>, maxSamples: Int): FloatArray {
        val totalSize = accumulator.sumOf { it.size }
        if (totalSize == 0) return FloatArray(0)

        val extractSize = minOf(maxSamples, totalSize)
        val result = FloatArray(extractSize)
        var written = 0
        val iter = accumulator.iterator()

        while (iter.hasNext() && written < extractSize) {
            val chunk = iter.next()
            val toWrite = minOf(chunk.size, extractSize - written)
            System.arraycopy(chunk, 0, result, written, toWrite)
            written += toWrite

            if (toWrite < chunk.size) {
                // Partial consumption: replace with the remaining portion.
                iter.remove()
                accumulator.add(0, chunk.copyOfRange(toWrite, chunk.size))
                break
            } else {
                iter.remove()
            }
        }

        return result
    }
}
