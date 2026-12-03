package com.antivocale.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1041: the segment-resume arithmetic (red-first). The planner is pure:
 * the decode of each segment from its own zero is modelled as a deterministic
 * baseline function of the global output index, with the segment's FIRST
 * buffer poisoned to garbage (the only position a segment decode can differ
 * from the uninterrupted decode; the overlap+discard window must absorb it).
 */
class SegmentedResumeTest {

    private val rate = 16000

    /** Deterministic baseline: the uninterrupted decode of the whole file. */
    private fun baseline(out: Long): Float =
        ((out * 2654435761L ushr 17) % 20001).toFloat() / 10000f - 1f

    /** A segment decode: baseline values from the segment's own zero, with
     *  the first frame's outputs (the resampler edge buffer) poisoned. */
    private fun decodeSegment(
        plan: SegmentedResume.Plan,
        segment: SegmentedResume.Segment,
        timeline: SegmentedResume.Timeline,
        totalOutputSamples: Long,
    ): FloatArray {
        val decodeStartOut = timeline.outOfFrame(segment.decodeStartFrame)
        val decodeEndOut = if (segment.decodeEndFrameExclusive == Long.MAX_VALUE) {
            totalOutputSamples
        } else timeline.outOfFrame(segment.decodeEndFrameExclusive)
        val size = (decodeEndOut - decodeStartOut).toInt()
        return FloatArray(size) { j ->
            if (j < timeline.outputSamplesPerFrame) 7.77f
            else baseline(decodeStartOut + j)
        }
    }

    /** The assembly the resume wrapper performs: per segment, drop the
     *  overlap head and append the emitted span. */
    private fun assemble(
        plan: SegmentedResume.Plan,
        timeline: SegmentedResume.Timeline,
        totalOutputSamples: Long,
    ): FloatArray {
        val out = FloatArray((plan.totalOutputSamples - plan.resumeOffsetSamples).toInt())
        var written = 0
        for (segment in plan.segments) {
            val decoded = decodeSegment(plan, segment, timeline, totalOutputSamples)
            val span = (segment.endOutputSamples - segment.boundaryOutputSamples).toInt()
            System.arraycopy(decoded, segment.discardOutputSamples.toInt(), out, written, span)
            written += span
        }
        assertEquals("assembly must fill exactly the remaining span", out.size, written)
        return out
    }

    private class StaticSilence(private val silent: LongRange) : SegmentedResume.SilenceIndex {
        override val frameCount = Int.MAX_VALUE
        override fun isSilent(frameIndex: Int): Boolean {
            val start = frameIndex.toLong() * SegmentedResume.SILENCE_FRAME_OUTPUT_SAMPLES
            return silent.contains(start)
        }
    }

    // ---- format table (AC #3) ----

    @Test
    fun frameSamples_table() {
        assertEquals(1024, SegmentedResume.frameSamplesFor("audio/mp4a-latm", 44100))
        assertEquals(1024, SegmentedResume.frameSamplesFor("audio/mp4a-latm", 48000))
        assertEquals(1152, SegmentedResume.frameSamplesFor("audio/mpeg", 44100))
        assertEquals(576, SegmentedResume.frameSamplesFor("audio/mpeg", 22050))
        assertEquals(960, SegmentedResume.frameSamplesFor("audio/opus", 48000))
        assertNull("audio/raw has no fixed frame (fallback format)", SegmentedResume.frameSamplesFor("audio/raw", 48000))
        assertNull("unknown mime falls back", SegmentedResume.frameSamplesFor("audio/flac", 44100))
    }

    @Test
    fun remuxSupport_table() {
        assertFalse("ogg muxer needs API 29+", SegmentedResume.remuxSupported("audio/opus", sdkInt = 26))
        assertTrue(SegmentedResume.remuxSupported("audio/opus", sdkInt = 29))
        assertTrue("aac-in-mp4 works on minSdk", SegmentedResume.remuxSupported("audio/mp4a-latm", sdkInt = 26))
        assertTrue(SegmentedResume.remuxSupported("audio/mpeg", sdkInt = 26))
        assertFalse("raw falls back to decode-and-discard", SegmentedResume.remuxSupported("audio/raw", sdkInt = 36))
        assertFalse("unsupported mime falls back", SegmentedResume.remuxSupported("audio/vorbis", sdkInt = 36))
    }

    // ---- planner guards ----

    @Test
    fun plan_refusesDegenerateInputs() {
        assertNull("zero offset is not a resume", SegmentedResume.plan(1024, 48000, 100_000L, 0L))
        assertNull("offset past the end falls back to the loud refusal path",
            SegmentedResume.plan(1024, 48000, 100_000L, 100_000L))
        assertNull("sub-frame output grid cannot be mapped",
            SegmentedResume.plan(1, 48000, 100_000L, 50_000L))
    }

    @Test
    fun plan_shortRemaining_isOneSegmentToEof() {
        val total = 90 * 16000L
        val plan = SegmentedResume.plan(1024, 48000, total, 60 * 16000L)!!
        assertEquals(1, plan.segments.size)
        assertEquals(Long.MAX_VALUE, plan.segments[0].decodeEndFrameExclusive)
        assertEquals(total, plan.segments[0].endOutputSamples)
    }

    // ---- boundary placement (AC #2) ----

    @Test
    fun boundaries_tileTheRemainingSpan_exactly() {
        val total = 3 * 3600 * 16000L
        val plan = SegmentedResume.plan(1024, 48000, total, 2 * 3600 * 16000L)!!
        var prevEnd = plan.resumeOffsetSamples
        for (segment in plan.segments) {
            assertEquals("segments tile without gaps", prevEnd, segment.boundaryOutputSamples)
            assertTrue("discard target strictly past the decode start",
                segment.discardOutputSamples > 0)
            prevEnd = segment.endOutputSamples
        }
        assertEquals("last segment runs to the file end", total, prevEnd)
    }

    @Test
    fun boundaries_areSilenceSnapped_whenAnIndexIsSupplied() {
        val total = 3 * 3600 * 16000L
        // A silent stretch 1s BEFORE the first nominal boundary (the snap
        // window is backward-only, the SilenceAwareCutPlacer convention).
        // Segment 0's boundary is the resume offset itself (fixed by the
        // store); the snapped boundary is segment 0's END (= segment 1's
        // boundary).
        val nominal = SegmentedResume.plan(1024, 48000, total, 2 * 3600 * 16000L,
            silence = null)!!.segments[0].endOutputSamples
        val silent = (nominal - 2 * 16000L)..(nominal - 16000L)
        val plan = SegmentedResume.plan(1024, 48000, total, 2 * 3600 * 16000L,
            silence = StaticSilence(silent))!!
        val snapped = plan.segments[0].endOutputSamples
        assertTrue("boundary moved onto the silent region (nominal=$nominal snapped=$snapped silent=$silent)", snapped in silent)
        assertTrue("snap window is bounded (2s backward, zero forward)",
            snapped >= nominal - SegmentedResume.SNAP_WINDOW_SECONDS * 16000L && snapped <= nominal)
        assertEquals("the snapped boundary is the next segment's start",
            snapped, plan.segments[1].boundaryOutputSamples)
    }

    @Test
    fun boundaries_fallBackToTheGrid_whenNoSilenceQualifies() {
        val total = 3 * 3600 * 16000L
        val grid = SegmentedResume.plan(1024, 48000, total, 2 * 3600 * 16000L)!!
        val snapped = SegmentedResume.plan(1024, 48000, total, 2 * 3600 * 16000L,
            silence = StaticSilence(LongRange.EMPTY))!!
        assertEquals(grid.segments.map { it.boundaryOutputSamples },
            snapped.segments.map { it.boundaryOutputSamples })
    }

    /**
     * TASK-1041 chunker-accumulator carry: interior boundaries (the
     * segment-to-segment joins) must sit ON the packet grid. The carried
     * chunker's silence floor is computed over whatever the accumulator
     * holds when the emission threshold trips, and the threshold trips on
     * an append boundary; a boundary inside a decoder buffer would let the
     * resumed stream's budget cap split that buffer and trip the floor one
     * piece early, shifting the cut off the baseline's grid (the
     * 195-vs-186 chunk drift of the first device leg). The nominal 600s
     * tile boundary is NOT frame-aligned for this timeline (341 output
     * samples per frame, 9,600,000 % 341 = 168), so this is red on a
     * planner that leaves nominal positions standing.
     */
    @Test
    fun interiorBoundaries_landOnThePacketGrid() {
        val total = 3 * 3600 * 16000L
        val offset = 2 * 3600 * 16000L
        val plan = SegmentedResume.plan(1024, 48000, total, offset)!!
        assertTrue("fixture must produce interior joins", plan.segments.size > 1)
        val perFrame = plan.timeline.outputSamplesPerFrame
        for (segment in plan.segments.dropLast(1)) {
            assertEquals("interior join must sit on the packet grid: ${segment.endOutputSamples}",
                0L, segment.endOutputSamples % perFrame)
        }
        // With a silence index supplied the snap choice is still floored
        // onto the grid afterwards (alignment never moves forward). The
        // anchor is this plan's own first join; the 2s snap window dwarfs
        // the one-frame alignment shift.
        val anchor = plan.segments[0].endOutputSamples
        val silenced = SegmentedResume.plan(1024, 48000, total, offset,
            silence = StaticSilence((anchor - 2 * 16000L)..(anchor - 16000L)))!!
        for (segment in silenced.segments.dropLast(1)) {
            assertEquals(0L, segment.endOutputSamples % perFrame)
        }
    }

    // ---- overlap + discard (AC #1 arithmetic) ----

    @Test
    fun discards_areBoundedOverlap_andGuarded() {
        val total = 3 * 3600 * 16000L
        val plan = SegmentedResume.plan(1024, 48000, total, 2 * 3600 * 16000L)!!
        for (segment in plan.segments) {
            val decodeStartOut = if (segment.decodeStartFrame == 0L) 0L
            else segment.decodeStartFrame * plan.timeline.outputSamplesPerFrame
            val overlap = segment.boundaryOutputSamples - decodeStartOut
            assertTrue("overlap stays within the bound",
                overlap <= (SegmentedResume.OVERLAP_SECONDS + SegmentedResume.SNAP_WINDOW_SECONDS) * 16000L)
            assertTrue("discard covers the poisoned first buffer",
                segment.discardOutputSamples >= SegmentedResume.MIN_GUARD_OUTPUT_SAMPLES)
            assertEquals("discard is exactly boundary minus decode start",
                overlap, segment.discardOutputSamples)
            // The segment's decode end never re-decodes past its own payload.
            val decodeEndOut = if (segment.decodeEndFrameExclusive == Long.MAX_VALUE) total
            else segment.decodeEndFrameExclusive * plan.timeline.outputSamplesPerFrame
            assertTrue("overlap head does not reach the payload end",
                decodeEndOut - segment.boundaryOutputSamples >= segment.endOutputSamples - segment.boundaryOutputSamples)
        }
    }

    @Test
    fun firstSegment_reusesTheResumeOffset_asItsDiscard_whenItSitsInsideTheOverlap() {
        // Offset 10s: the decode starts at packet zero, the discard IS the
        // old path's skip (bounded, cheap) - no separate fallback needed.
        val total = 2 * 3600 * 16000L
        val plan = SegmentedResume.plan(1024, 48000, total, 10 * 16000L)!!
        assertEquals(0L, plan.segments[0].decodeStartFrame)
        assertEquals(10 * 16000L, plan.segments[0].discardOutputSamples)
    }

    // ---- parity (AC #2/#6) ----

    @Test
    fun assembledStream_equalsUninterruptedBaseline() {
        val total = 47 * 60 * 16000L // prime-ish length: a ragged final segment
        val offset = 31 * 60 * 16000L
        val timeline = SegmentedResume.Timeline(1024, 48000)
        val plan = SegmentedResume.plan(1024, 48000, total, offset, timeline = timeline)!!
        assertTrue(plan.segments.size > 1)
        val assembled = assemble(plan, timeline, total)
        assertEquals((total - offset).toInt(), assembled.size)
        for (i in assembled.indices) {
            assertEquals("parity at global sample ${offset + i}",
                baseline(offset + i), assembled[i], 0f)
        }
    }

    @Test
    fun assembledStream_withSilenceSnapping_alsoParity() {
        val total = 3 * 3600 * 16000L
        val offset = 2 * 3600 * 16000L
        val timeline = SegmentedResume.Timeline(1024, 48000)
        val nominal = SegmentedResume.plan(1024, 48000, total, offset)!!.segments[0].boundaryOutputSamples
        val plan = SegmentedResume.plan(1024, 48000, total, offset, timeline = timeline,
            silence = StaticSilence((nominal + 16000L)..(nominal + 2 * 16000L)))!!
        val assembled = assemble(plan, timeline, total)
        for (i in assembled.indices) {
            assertEquals("parity at global sample ${offset + i}",
                baseline(offset + i), assembled[i], 0f)
        }
    }

    @Test
    fun plan_reportsTheExtraOverlapCost() {
        val total = 3 * 3600 * 16000L
        val plan = SegmentedResume.plan(1024, 48000, total, 2 * 3600 * 16000L)!!
        val remaining = (total - plan.resumeOffsetSamples).toDouble() / rate
        val extra = plan.extraDecodedSeconds
        assertTrue("overlap cost is a small fraction of the remaining audio",
            extra > 0.0 && extra < remaining * 0.15)
    }

    @Test
    fun timeline_mappingIsFrameExact() {
        val timeline = SegmentedResume.Timeline(1024, 48000)
        assertEquals("48000/16000 x 1024 = 341", 341L, timeline.outputSamplesPerFrame)
        assertEquals(0L, timeline.outOfFrame(0))
        assertEquals(341L, timeline.outOfFrame(1))
        assertEquals(1L, timeline.frameOfOutput(341))
        assertEquals(0L, timeline.frameOfOutput(340))
        val t2 = SegmentedResume.Timeline(960, 48000)
        assertEquals("opus: 960 @ 48k = 320 output samples", 320L, t2.outputSamplesPerFrame)
    }
}
