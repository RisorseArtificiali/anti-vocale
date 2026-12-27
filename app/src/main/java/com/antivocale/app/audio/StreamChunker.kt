package com.antivocale.app.audio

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
    private val maxChunkDurationSeconds: Int?,
) {
    private val accumulator = mutableListOf<FloatArray>()
    private var accumulatedSamples = 0

    /** Samples held past the last cut: under cap + lookahead after every
     *  append on CAPPED runs (the TASK-416 bound). With a null cap nothing
     *  ever cuts and the accumulator holds the whole stream until
     *  flushTail (the verbatim pre-factor whole-file shape). */
    val heldSamples: Int get() = accumulatedSamples

    /** Chunk size in OUTPUT samples; loop-invariant (both inputs are).
     * Unreachable-large when the backend chunks nothing (null cap).
     *
     * TASK-1321: clamped in Long so the append loop's cap + lookahead
     * sum can never wrap Int (the subtracted lookahead is the SAME
     * SEARCH_WINDOW_SECONDS the loop adds: if one moves, the other
     * must move with it). A non-null cap past that bound (~134216s at
     * 16 kHz and up; no shipped producer passes one since the llm
     * lane's whole-file sentinel answers null, TASK-1164) once
     * wrapped the threshold negative and crashed mergeAccumulated
     * with NegativeArraySizeException, or spun emitting empty chunks
     * at the exact boundary; an absurd cap is therefore read as
     * effectively uncapped: no mid-stream cut and the whole tail at
     * EOS, the closest Int-expressible meaning of "chunk nothing". */
    private val resampledChunkSamples: Int =
        minOf(
            outputSampleRate.toLong() * (maxChunkDurationSeconds ?: Int.MAX_VALUE / outputSampleRate),
            Int.MAX_VALUE.toLong() -
                (SilenceAwareCutPlacer.SEARCH_WINDOW_SECONDS * outputSampleRate.toLong()),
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
        // on uncapped runs.
        if (maxChunkDurationSeconds == null) return emptyList()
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
            if (maxChunkDurationSeconds == null || remaining.size <= resampledChunkSamples) {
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
