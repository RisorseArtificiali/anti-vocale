package com.antivocale.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin
import kotlin.random.Random

/**
 * TASK-1041 chunker-accumulator carry: the streaming chunker factored out
 * of AudioPreprocessor.prepareAudioStream's decode loop, pinned here two
 * ways. (1) EQUIVALENCE: the chunker must reproduce the pre-factor inline
 * loop exactly, for arbitrary buffer partitions (the fresh-run behavior is
 * the same code, factored not rewritten; [referenceChunks] is a verbatim
 * copy of what the loop did). (2) THE CARRY PROPERTY: the same sample
 * stream fed continuously and fed as a resumed stint (partial first buffer
 * at an arbitrary cut, an interior packet-grid join with the budget cap,
 * tail flushed only at the end) must produce IDENTICAL cuts; the property
 * whose absence re-cut chunks at segment-local silence and produced the
 * 195-vs-186 chunk drift on the first device leg.
 */
class StreamChunkerTest {

    private val sr = 16000

    // ---- synthetic audio ----

    private fun tone(seconds: Double): FloatArray =
        FloatArray((seconds * sr).toInt()) { (0.5 * sin(2.0 * Math.PI * 440.0 * it / sr)).toFloat() }

    private fun silence(seconds: Double): FloatArray = FloatArray((seconds * sr).toInt())

    /** Speech-like fixture: (9.5s tone + 0.5s pause) x [cycles]. A pause
     *  straddles every 10s multiple, so the placer finds real silence in
     *  every search window under a 10s cap. */
    private fun speechLike(cycles: Int): FloatArray {
        val burst = tone(9.5)
        val pause = silence(0.5)
        val out = FloatArray(cycles * (burst.size + pause.size))
        var w = 0
        repeat(cycles) {
            System.arraycopy(burst, 0, out, w, burst.size); w += burst.size
            System.arraycopy(pause, 0, out, w, pause.size); w += pause.size
        }
        return out
    }

    /** The fixed packet grid: one buffer per packet (371 output samples is
     *  the AAC@44.1kHz shape, deliberately NOT the 320-sample placer frame,
     *  so cuts land off the packet grid like they do in production). */
    private fun packets(content: FloatArray, packet: Int = 371): List<FloatArray> {
        val out = ArrayList<FloatArray>(content.size / packet + 1)
        var off = 0
        while (off < content.size) {
            val end = minOf(off + packet, content.size)
            out.add(content.copyOfRange(off, end))
            off = end
        }
        return out
    }

    /** Chunk ends as running sample positions; the comparable form of a chunk sequence. */
    private fun cutPositions(chunks: List<FloatArray>): List<Int> {
        val cuts = mutableListOf<Int>()
        var acc = 0
        for (c in chunks) { acc += c.size; cuts.add(acc) }
        return cuts
    }

    private fun assertChunksEqual(expected: List<FloatArray>, actual: List<FloatArray>, label: String) {
        assertEquals("$label: chunk count", expected.size, actual.size)
        for (i in expected.indices) {
            assertTrue("$label: chunk $i content differs", expected[i].contentEquals(actual[i]))
        }
    }

    // ---- the pre-factor reference: verbatim copy of the loop ----

    /**
     * The accumulate/placeCut/emit loop and the EOS tail flush exactly as
     * they lived inline in AudioPreprocessor.prepareAudioStream before the
     * TASK-1041 factor. Any behavioral difference between this and
     * [StreamChunker] on the caps the equivalence sweep drives (10, 30,
     * null) is a fresh-run regression; wrap-band caps deliberately
     * diverge since the TASK-1321 clamp, because this reference keeps
     * the raw Int multiply that used to crash there.
     */
    private fun referenceChunks(buffers: List<FloatArray>, cap: Int?): List<FloatArray> {
        val outputSampleRate = sr
        val resampledChunkSamples = outputSampleRate * (cap ?: Int.MAX_VALUE / outputSampleRate)
        val accumulator = mutableListOf<FloatArray>()
        var accumulatedSamples = 0
        val out = mutableListOf<FloatArray>()
        for (decoded in buffers) {
            accumulator.add(decoded)
            accumulatedSamples += decoded.size

            val lookaheadSamples = SilenceAwareCutPlacer.SEARCH_WINDOW_SECONDS * outputSampleRate
            while (cap != null &&
                accumulatedSamples >= resampledChunkSamples + lookaheadSamples) {
                val cut = SilenceAwareCutPlacer.placeCut(
                    accumulator, outputSampleRate, resampledChunkSamples, accumulatedSamples)
                val chunk = referenceMerge(accumulator, cut)
                out.add(chunk)
                accumulatedSamples -= chunk.size
            }
        }
        var remaining = referenceMerge(accumulator, Int.MAX_VALUE)
        while (remaining.isNotEmpty()) {
            if (cap == null || remaining.size <= resampledChunkSamples) {
                out.add(remaining)
                break
            }
            val cut = SilenceAwareCutPlacer.placeCut(
                listOf(remaining), outputSampleRate, resampledChunkSamples, remaining.size)
            out.add(remaining.copyOfRange(0, cut))
            remaining = remaining.copyOfRange(cut, remaining.size)
        }
        return out
    }

    /** Verbatim copy of the old AudioPreprocessor.mergeAccumulated. */
    private fun referenceMerge(accumulator: MutableList<FloatArray>, maxSamples: Int): FloatArray {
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
                iter.remove()
                accumulator.add(0, chunk.copyOfRange(toWrite, chunk.size))
                break
            } else {
                iter.remove()
            }
        }

        return result
    }

    // ---- (1) equivalence with the pre-factor loop ----

    @Test
    fun `chunker equals the pre-factor inline loop on random partitions`() {
        val content = speechLike(8) // 80s
        for (cap in listOf<Int?>(10, 30, null)) {
            for (seed in 1..3) {
                val rnd = Random(seed)
                val buffers = mutableListOf<FloatArray>()
                var off = 0
                while (off < content.size) {
                    val len = minOf(rnd.nextInt(1, 2000), content.size - off)
                    buffers.add(content.copyOfRange(off, off + len))
                    off += len
                }
                val chunker = StreamChunker(sr, cap)
                val got = mutableListOf<FloatArray>()
                for (b in buffers) got.addAll(chunker.append(b))
                got.addAll(chunker.flushTail())
                assertChunksEqual(referenceChunks(buffers, cap), got, "cap=$cap seed=$seed")
            }
        }
    }

    // ---- (2) the carry property ----

    /**
     * THE TASK-1041 proof: one buffer sequence fed CONTINUOUSLY versus fed
     * as a resumed stint: partial first buffer (the discard lands mid-
     * packet at the park's chunk cut), an interior packet-grid join where
     * the per-segment budget stops the appends exactly at the boundary, and
     * the tail flushed only after the final phase: must produce IDENTICAL
     * cuts. The no-carry shape (per-phase tail flush + fresh chunker, the
     * pre-carry wrapper) is asserted to drift, documenting why the carry
     * exists.
     */
    @Test
    fun `split at an aligned boundary keeps the continuous chunk grid`() {
        val cap = 10
        val packet = 371
        val content = speechLike(12) // 120s
        val packets = packets(content, packet)

        // Baseline: one continuous chunker over the whole packet sequence.
        val baselineChunker = StreamChunker(sr, cap)
        val baselineChunks = mutableListOf<FloatArray>()
        for (p in packets) baselineChunks.addAll(baselineChunker.append(p))
        baselineChunks.addAll(baselineChunker.flushTail())
        assertTrue("fixture must cut more than once", baselineChunks.size > 3)

        // The park: the stint boundary r is chunk 0's cut (silence-placed,
        // a 320-sample placer frame that is NOT on the 371-sample packet
        // grid). The resumed decode discards to r, so its first kept buffer
        // is the straddling packet's tail: exactly the baseline's
        // accumulator leftover at that cut.
        val r = baselineChunks[0].size
        assertTrue("fixture: the stint cut must sit inside a packet (r=$r)", r % packet != 0)
        val firstKeptEnd = (r / packet + 1) * packet
        val firstKept = content.copyOfRange(r, firstKeptEnd)

        // The interior join: a packet boundary P mid-stream, past several
        // cuts, that is not itself a cut position.
        val joinIndex = run {
            val cuts = cutPositions(baselineChunks).toSet()
            var j = (40 * sr + packet - 1) / packet
            while (j * packet in cuts) j++
            j
        }
        val joinP = joinIndex * packet
        assertTrue("fixture: the join must sit mid-stream", joinP in (r + 1) until content.size)
        assertTrue("fixture: the join must not be a cut", joinP !in cutPositions(baselineChunks).toSet())

        fun driveCarried(flushAtJoin: Boolean, freshPerPhase: Boolean): MutableList<FloatArray> {
            val chunks = mutableListOf<FloatArray>()
            var chunker = StreamChunker(sr, cap)
            // Phase 1: partial first buffer, then packets up to the join,
            // each append capped at the remaining segment budget (the
            // wrapper's rule; the join is packet-grid aligned so a whole
            // packet is always the last append, never a split piece).
            var budget = (joinP - r).toLong()
            if (firstKept.isNotEmpty() && budget > 0L) {
                val take = minOf(firstKept.size.toLong(), budget).toInt()
                chunks.addAll(chunker.append(firstKept.copyOfRange(0, take)))
                budget -= take
            }
            for (i in firstKeptEnd / packet until joinIndex) {
                if (budget <= 0L) break
                val take = minOf(packet.toLong(), budget).toInt()
                chunks.addAll(chunker.append(packets[i].copyOfRange(0, take)))
                budget -= take
            }
            if (flushAtJoin) {
                chunks.addAll(chunker.flushTail())
                if (freshPerPhase) chunker = StreamChunker(sr, cap)
            }
            // Phase 2: the next segment's decode re-supplies from exactly
            // the join (its whole-buffer discard), to the end of stream.
            for (i in joinIndex until packets.size) {
                chunks.addAll(chunker.append(packets[i]))
            }
            chunks.addAll(chunker.flushTail())
            return chunks
        }

        // The carry: NO flush at the join, ONE chunker across both phases.
        val carried = driveCarried(flushAtJoin = false, freshPerPhase = false)
        assertChunksEqual(baselineChunks.drop(1), carried, "carried stint vs baseline tail")
        assertEquals("no audio lost or duplicated across the join",
            content.size - r, carried.sumOf { it.size })

        // The pre-carry shape: flush at the join plus a fresh chunker per
        // phase re-cuts on a segment-local grid and drifts (the
        // 195-vs-186 class). If this ever equals the baseline the fixture
        // has stopped discriminating and must be tightened.
        val recut = driveCarried(flushAtJoin = true, freshPerPhase = true)
        assertEquals("the recut shape still keeps all audio", content.size - r, recut.sumOf { it.size })
        assertNotEquals("the no-carry shape must drift off the baseline grid (fixture check)",
            cutPositions(baselineChunks.drop(1)), cutPositions(recut))
    }

    // ---- shape pins ----

    /**
     * TASK-1339 AC#2, condition 1 (coordinator directive): NO planned chunk
     * ever exceeds the cap, even when the silence search finds NOTHING. A
     * pure tone carries no silence for the placer anywhere, so every cut
     * degrades to the fixed cap boundary; a >cap tail flushes through the
     * same rule. Run at the cohere lane's own cap (600s) over 700s of
     * unbroken tone: two chunks, both under the cap, every sample kept.
     */
    @Test
    fun `no planned chunk ever exceeds the cap even with no silence anywhere`() {
        val cap = 600
        val content = tone(cap + 100.0)
        val chunker = StreamChunker(sr, cap)
        val chunks = mutableListOf<FloatArray>()
        for (b in packets(content)) chunks.addAll(chunker.append(b))
        chunks.addAll(chunker.flushTail())
        assertTrue("fixture: an unbroken 700s tone under a 600s cap must cut", chunks.size >= 2)
        for ((i, chunk) in chunks.withIndex()) {
            assertTrue("chunk $i exceeds the ${cap}s cap", chunk.size <= cap * sr)
        }
        assertTrue("the tail must not be swallowed", chunks.last().size > 0)
        assertEquals("all audio kept", content.size, chunks.sumOf { it.size })
    }

    @Test
    fun `flush tail cuts an over-cap tail on silence`() {
        // 21s under a 10s cap: one mid-stream chunk fires at the 12s
        // threshold; the ~11s tail exceeds the cap and the flush must cut
        // it on the pause at 19.5-20s instead of handing the model one
        // over-cap chunk (the TASK-410 tail rule).
        val content = speechLike(2) + tone(1.0)
        val chunker = StreamChunker(sr, 10)
        val midStream = mutableListOf<FloatArray>()
        for (b in packets(content)) midStream.addAll(chunker.append(b))
        assertTrue("fixture: the mid-stream loop must fire", midStream.isNotEmpty())
        val tail = chunker.flushTail()
        assertEquals(2, tail.size)
        assertTrue("first tail piece must respect the cap", tail[0].size <= 10 * sr)
        assertEquals("all audio kept",
            content.size, midStream.sumOf { it.size } + tail.sumOf { it.size })
    }

    @Test
    fun `null cap never cuts mid-stream and flushes one whole chunk`() {
        val content = speechLike(3)
        val chunker = StreamChunker(sr, null)
        var midStream = 0
        for (b in packets(content)) midStream += chunker.append(b).size
        assertEquals(0, midStream)
        val tail = chunker.flushTail()
        assertEquals(1, tail.size)
        assertTrue(tail[0].contentEquals(content))
    }

    @Test
    fun `held samples stay under cap plus lookahead after every append`() {
        // The TASK-416 buffering bound: the accumulator's steady state is
        // cap + the placer's 2s search window, never the whole file.
        val content = speechLike(12)
        val chunker = StreamChunker(sr, 10)
        val bound = (10 + SilenceAwareCutPlacer.SEARCH_WINDOW_SECONDS) * sr
        for (b in packets(content)) {
            chunker.append(b)
            assertTrue("held ${chunker.heldSamples} exceeds the buffering bound",
                chunker.heldSamples < bound)
        }
    }

    // ---- TASK-1321: absurd-cap arithmetic ----

    @Test
    fun `an absurdly large non-null cap behaves as effectively uncapped`() {
        // The unfixed arithmetic on 200000s wrapped the product negative
        // and the first append crashed in mergeAccumulated: the 27/12
        // device crash shape, full story in StreamChunker's KDoc.
        val content = speechLike(3)
        val chunker = StreamChunker(sr, 200000)
        val got = mutableListOf<FloatArray>()
        for (b in packets(content)) got.addAll(chunker.append(b))
        assertTrue("an absurd cap never cuts mid-stream", got.isEmpty())
        val tail = chunker.flushTail()
        assertEquals(1, tail.size)
        assertTrue("the whole stream rides one tail chunk", tail[0].contentEquals(content))

        // The absurd cap equals the null-cap whole-file convention for any
        // stream that fits memory: the closest Int-expressible reading.
        val uncapped = StreamChunker(sr, null)
        val expected = mutableListOf<FloatArray>()
        for (b in packets(content)) expected.addAll(uncapped.append(b))
        expected.addAll(uncapped.flushTail())
        assertChunksEqual(expected, got + tail, "absurd cap vs null cap")
    }

    @Test(timeout = 10_000L)
    fun `caps in the wrap bands are clamped, not spun or silently re-cut`() {
        // The dose-response pin over the two non-crashing wrap bands:
        // Int.MAX_VALUE / 16000 seconds is the largest cap whose sample
        // count still fits Int, but adding the 2s lookahead wrapped the
        // append threshold negative, so the unfixed loop spanned emitting
        // empty chunks forever; 268436s is the first cap whose wrap lands
        // positive again (16000 * 268436 - 2^32 = 8704 samples), which
        // silently re-chunked everything at ~0.5s. The timeout keeps a
        // regression a fast failure instead of a hung build.
        for (cap in listOf(Int.MAX_VALUE / sr, 268436)) {
            val chunker = StreamChunker(sr, cap)
            var midStream = 0
            for (b in packets(speechLike(2))) midStream += chunker.append(b).size
            assertEquals("cap=$cap: never cuts mid-stream", 0, midStream)
            assertEquals("cap=$cap: the whole tail rides one chunk", 1, chunker.flushTail().size)
        }
    }

    // ---- TASK-1326: the low end and the constructor contract ----

    @Test
    fun `the shared cap rule is identity on shipped caps and clamps past the wrap band`() {
        // Every cap a producer can ship (catalog 29/30/60, external family
        // caps <= 60, the RAM policy only tightening under them) computes
        // to the plain product; past the Int-expressible sample counts the
        // rule clamps to the largest safe value instead of wrapping, with
        // the caller's headroom subtracted when its consumer ADDS to the
        // product before comparing (the chunker's 2s lookahead).
        for (cap in listOf(1, 10, 29, 30, 60, Int.MAX_VALUE / sr)) {
            assertEquals("cap=$cap", sr.toLong() * cap, clampedCapSamples(sr, cap))
        }
        assertEquals(Int.MAX_VALUE.toLong(), clampedCapSamples(sr, 200000))
        assertEquals(
            Int.MAX_VALUE.toLong() - 2L * sr,
            clampedCapSamples(sr, 200000, 2L * sr),
        )
        assertEquals(0L, clampedCapSamples(sr, 0))
        assertEquals(0L, clampedCapSamples(sr, -5))
    }

    @Test(timeout = 10_000L)
    fun `a zero cap reads as no cap instead of spinning empty chunks`() {
        // The unfixed append loop tripped its threshold with a zero chunk
        // size at every append past the lookahead, emitted one empty chunk
        // per iteration and never consumed the accumulator: an allocation
        // spin to OOM. The timeout keeps a regression a fast failure
        // instead of a hung build.
        val content = speechLike(2)
        val chunker = StreamChunker(sr, 0)
        var midStream = 0
        for (b in packets(content)) midStream += chunker.append(b).size
        assertEquals("cap=0 never cuts mid-stream", 0, midStream)
        val tail = chunker.flushTail()
        assertEquals("the whole stream rides one tail chunk", 1, tail.size)
        assertTrue(tail[0].contentEquals(content))
    }

    @Test(timeout = 10_000L)
    fun `a negative cap reads as no cap instead of crashing the first append`() {
        // The unfixed first append crashed NegativeArraySizeException in
        // mergeAccumulated: the wrapped negative cap sized the FloatArray.
        // The timeout bounds the narrower regression too: with only the
        // null-normalization lost (clamp kept), the negative cap coerces
        // to a zero chunk size and spins exactly like the zero-cap twin.
        val content = speechLike(2)
        val chunker = StreamChunker(sr, -5)
        var midStream = 0
        for (b in packets(content)) midStream += chunker.append(b).size
        assertEquals("a negative cap never cuts mid-stream", 0, midStream)
        val tail = chunker.flushTail()
        assertEquals("the whole stream rides one tail chunk", 1, tail.size)
        assertTrue(tail[0].contentEquals(content))
    }

    @Test
    fun `a non-positive sample rate fails fast at construction`() {
        // A zero rate used to surface as ArithmeticException from the
        // null-cap elvis (Int.MAX_VALUE / 0), a negative one as silently
        // negative thresholds; the constructor now owns the contract with
        // the standard require shape before any audio arrives.
        assertThrows(IllegalArgumentException::class.java) { StreamChunker(0, null) }
        assertThrows(IllegalArgumentException::class.java) { StreamChunker(0, 30) }
        assertThrows(IllegalArgumentException::class.java) { StreamChunker(-16000, 30) }
    }

    // ---- TASK-1332: the shared non-positive-cap reading ----

    @Test
    fun `the shared cap reading keeps every shipped cap and reads degenerate ones as no cap`() {
        // The rule's own contract; its consumers' behavior is pinned in
        // SilenceAwareCutPlacerTest and AudioPreprocessorTest (identity on
        // every cap a producer can ship, no cap at or below zero).
        for (cap in listOf(1, 10, 29, 30, 60, Int.MAX_VALUE / sr)) {
            assertEquals("cap=$cap", cap, positiveCapSeconds(cap))
        }
        assertNull(positiveCapSeconds(0))
        assertNull(positiveCapSeconds(-1))
        assertNull(positiveCapSeconds(null))
    }
}
