package com.antivocale.app.transcription.diarization

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1060.3: the window driver with fake segmenter and embedder. The
 * synthetic audio encodes its speaker in the sample VALUE (1.0 for A, 2.0
 * for B, 0.0 silence), so the fake embedder can recover identity from the
 * exact samples the driver hands it: a wrong window offset or slice shows
 * up as a wrong speaker.
 */
class WindowedDiarizerTest {

    private val rate = WindowedDiarizer.SAMPLE_RATE

    /** Small windows keep the arrays light: 60 s windows, 10 s overlap. */
    private val params = WindowedDiarizationParams(
        windowSec = 60.0, overlapSec = 10.0, pieceSec = 3.0, threshold = 0.8f, absorbFloorSec = 5.0,
        absorbFloorMinSec = 0.0)

    /** Speaker turns as (startSec, endSec, value) over [totalSec] of audio. */
    private fun audio(totalSec: Int, vararg turns: Triple<Int, Int, Float>): FloatArray {
        val samples = FloatArray(totalSec * rate)
        for ((start, end, value) in turns) samples.fill(value, start * rate, end * rate)
        return samples
    }

    private fun chunked(samples: FloatArray, chunkSec: Double): List<FloatArray> {
        val size = (chunkSec * rate).toInt()
        return (samples.indices step size).map {
            samples.copyOfRange(it, minOf(samples.size, it + size))
        }
    }

    /** Non-silent runs of the window, in seconds from the window's start. */
    private val segmentBySpeech: (FloatArray) -> List<TimeSpan> = { samples ->
        val spans = ArrayList<TimeSpan>()
        var start = -1
        for (i in 0..samples.size) {
            val speech = i < samples.size && samples[i] != 0f
            val boundary = i < samples.size && start >= 0 && samples[i] != samples[start]
            if (start >= 0 && (!speech || boundary)) {
                spans += TimeSpan(start.toDouble() / rate, i.toDouble() / rate)
                start = -1
            }
            if (speech && start < 0) start = i
        }
        spans
    }

    /** One-hot embedding of the slice's majority value: A and B are orthogonal. */
    private val embedByValue: (FloatArray, List<IntRange>, () -> Unit) -> List<FloatArray?> =
        { samples, ranges, _ ->
            ranges.map { range ->
                val values = range.map { samples[it] }.filter { it != 0f }
                if (values.isEmpty()) null else {
                    val a = values.count { it == 1f }
                    if (a * 2 >= values.size) floatArrayOf(1f, 0f) else floatArrayOf(0f, 1f)
                }
            }
        }

    @Test
    fun `coarsening keeps an exact turn change between the two voices`() = runTest {
        // A (0-9 s, three cuts) hands straight over to B (9-15 s, two cuts):
        // the turn boundary is one shared float. maxPieces 4 forces coarsening,
        // whose first halving pairs A's last cut with B's first; merging them
        // would average the voices and drag A's label past 9 s.
        val samples = audio(15, Triple(0, 9, 1f), Triple(9, 15, 2f))
        val result = WindowedDiarizer(params.copy(maxPieces = 4), segmentBySpeech, embedByValue)
            .diarize(flowOf(samples))

        assertEquals(3, result.stats.piecesAfterCoarsen)
        assertEquals(
            listOf(DiarizedSegment(0f, 9f, 0, null), DiarizedSegment(9f, 15f, 1, null)),
            result.segments,
        )
    }

    @Test
    fun `speakers keep one global id across windows`() = runTest {
        // A and B alternate across 150 s: three 60 s windows (0-60, 50-110, 100-150).
        val samples = audio(150,
            Triple(0, 20, 1f), Triple(21, 45, 2f), Triple(46, 70, 1f),
            Triple(71, 100, 2f), Triple(101, 130, 1f), Triple(131, 150, 2f))
        val progress = ArrayList<Pair<Int, Int?>>()
        val diarizer = WindowedDiarizer(params, segmentBySpeech, embedByValue)

        val segments = diarizer.diarize(
            flowOf(*chunked(samples, 7.3).toTypedArray()), samples.size.toLong()) { done, total ->
            progress += done to total
        }.segments

        assertEquals(listOf(1 to 3, 2 to 3, 3 to 3), progress)
        assertEquals(
            listOf(
                DiarizedSegment(0f, 20f, 0, null), DiarizedSegment(21f, 45f, 1, null),
                DiarizedSegment(46f, 70f, 0, null), DiarizedSegment(71f, 100f, 1, null),
                DiarizedSegment(101f, 130f, 0, null), DiarizedSegment(131f, 150f, 1, null),
            ),
            segments,
        )
    }

    @Test
    fun `a segment in an overlap is kept once`() = runTest {
        // 51-58 sits in the first overlap (50-60): both windows see it whole,
        // each keeps only its core half (51-55, 55-58) and assembly rejoins them.
        val samples = audio(100, Triple(10, 40, 1f), Triple(51, 58, 2f), Triple(70, 95, 2f))
        val windows = ArrayList<Int>()
        val counting: (FloatArray) -> List<TimeSpan> = { windows += it.size; segmentBySpeech(it) }
        val segments = WindowedDiarizer(params, counting, embedByValue)
            .diarize(flowOf(samples)).segments

        assertEquals(listOf(60 * rate, 50 * rate), windows)
        assertEquals(1, segments.count { it.startSec < 58f && it.endSec > 51f })
        assertEquals(DiarizedSegment(51f, 58f, 1, null), segments[1])
        assertEquals(setOf(0, 1), segments.map { it.speaker }.toSet())
    }

    @Test
    fun `the buffer grows to the window whatever the decode length claims`() = runTest {
        // An unknown, an undercounted and an exact length must cut the same
        // windows from the same audio: the buffer grows instead of truncating.
        val samples = audio(150, Triple(0, 40, 1f), Triple(41, 100, 2f), Triple(101, 150, 1f))
        suspend fun cut(totalSamples: Long?): Pair<List<Int>, List<DiarizedSegment>> {
            val windows = ArrayList<Int>()
            val counting: (FloatArray) -> List<TimeSpan> = { windows += it.size; segmentBySpeech(it) }
            val segments = WindowedDiarizer(params, counting, embedByValue)
                .diarize(flowOf(*chunked(samples, 7.3).toTypedArray()), totalSamples).segments
            return windows to segments
        }
        val exact = cut(samples.size.toLong())
        assertEquals(listOf(60 * rate, 60 * rate, 50 * rate), exact.first)
        assertEquals(exact, cut(null))
        assertEquals(exact, cut(10L * rate))
    }

    @Test
    fun `an unknown length on a window larger than the initial buffer cuts the known-length windows and segments`() = runTest {
        // A 150 s window starts an unknown-length buffer at 60 s, below it,
        // so the buffer must grow (60, then straight to 150). The test
        // guards window and segment equivalence only; buffer sizes are not
        // observable here.
        val wide = params.copy(windowSec = 150.0)
        val samples = audio(330,
            Triple(0, 70, 1f), Triple(71, 160, 2f), Triple(161, 250, 1f), Triple(251, 330, 2f))
        suspend fun cut(totalSamples: Long?): Pair<List<Int>, List<DiarizedSegment>> {
            val windows = ArrayList<Int>()
            val counting: (FloatArray) -> List<TimeSpan> = { windows += it.size; segmentBySpeech(it) }
            val segments = WindowedDiarizer(wide, counting, embedByValue)
                .diarize(flowOf(*chunked(samples, 7.3).toTypedArray()), totalSamples).segments
            return windows to segments
        }
        val known = cut(samples.size.toLong())
        assertEquals(listOf(150 * rate, 150 * rate, 50 * rate), known.first)
        assertEquals(setOf(0, 1), known.second.map { it.speaker }.toSet())
        assertEquals(known, cut(null))
    }

    @Test
    fun `pieces the embedder rejects are dropped and empty audio yields nothing`() = runTest {
        val samples = audio(30, Triple(0, 9, 1f))
        val rejectAll: (FloatArray, List<IntRange>, () -> Unit) -> List<FloatArray?> = { _, r, _ -> r.map { null } }
        assertTrue(WindowedDiarizer(params, segmentBySpeech, rejectAll)
            .diarize(flowOf(samples)).segments.isEmpty())
        assertTrue(WindowedDiarizer(params, segmentBySpeech, embedByValue)
            .diarize(flowOf()).segments.isEmpty())
    }

    @Test
    fun `audio exactly one window long is one last window`() = runTest {
        val samples = audio(60, Triple(5, 55, 1f))
        val progress = ArrayList<Pair<Int, Int?>>()
        val segments = WindowedDiarizer(params, segmentBySpeech, embedByValue)
            .diarize(flowOf(samples)) { done, total -> progress += done to total }.segments
        assertEquals(listOf(1 to null), progress)
        assertEquals(listOf(DiarizedSegment(5f, 55f, 0, null)), segments)
    }

    @Test
    fun `the centroids name the same global speakers across windows`() = runTest {
        val samples = audio(150, Triple(0, 40, 1f), Triple(41, 100, 2f), Triple(101, 150, 1f))
        val diarizer = WindowedDiarizer(params, segmentBySpeech, embedByValue)
        val result = diarizer.diarize(flowOf(samples), samples.size.toLong())

        assertEquals(3, diarizer.windowCount(samples.size.toLong()))
        assertArrayEquals(floatArrayOf(1f, 0f), result.centroids.getValue(0), 1e-6f)
        assertArrayEquals(floatArrayOf(0f, 1f), result.centroids.getValue(1), 1e-6f)
    }

    @Test
    fun `a non-finite embedding is dropped instead of poisoning the clustering`() = runTest {
        val samples = audio(30, Triple(0, 9, 1f), Triple(10, 20, 2f))
        // The first speaker's pieces embed as NaN; the second embeds normally.
        val nanForFirst: (FloatArray, List<IntRange>, () -> Unit) -> List<FloatArray?> = { window, ranges, check ->
            embedByValue(window, ranges, check).map { e ->
                if (e != null && e[0] > e[1]) floatArrayOf(Float.NaN, 0f) else e
            }
        }
        val result = WindowedDiarizer(params, segmentBySpeech, nanForFirst).diarize(flowOf(samples))
        assertTrue(result.segments.all { it.startSec >= 10f })
        assertTrue(result.segments.isNotEmpty())
        assertTrue("dropped pieces are counted", result.stats.unusableEmbeddings > 0)
        assertTrue(
            "unembeddable speech votes for no speaker",
            result.unlabeledSpans.any { it.startSec <= 1.0 && it.endSec >= 8.0 })
        // A zero vector and a Float-overflowing norm are unusable too.
        assertTrue(!WindowedDiarizer.isUsable(floatArrayOf(0f, 0f)))
        assertTrue(!WindowedDiarizer.isUsable(floatArrayOf(3e19f, 0f)))
        assertTrue(WindowedDiarizer.isUsable(floatArrayOf(0.3f, 0.4f)))
    }

    @Test
    fun `an absorb-dropped voice rejoins the nearest merged centroid`() = runTest {
        // CONTRACT CHANGED BY TASK-1085 reassignment (deliberate): C (value 3)
        // talks 3 s, under the 5 s floor and past the 0.45 absorb gate from A
        // and B. It used to reach the result as an unlabeled span; it now
        // reassigns to the nearest merged centroid. Its one-hot embedding is
        // tilted 0.2 toward A so the nearest centroid is deterministic.
        val samples = audio(60, Triple(0, 20, 1f), Triple(21, 41, 2f), Triple(42, 45, 3f))
        val oneHot: (FloatArray, List<IntRange>, () -> Unit) -> List<FloatArray?> = { window, ranges, _ ->
            ranges.map { range ->
                val value = range.map { window[it] }.firstOrNull { it != 0f }
                value?.let { v ->
                    if (v.toInt() == 3) floatArrayOf(0.2f, 0f, 1f)
                    else FloatArray(3).also { it[v.toInt() - 1] = 1f }
                }
            }
        }
        val result = WindowedDiarizer(params.copy(absorbFloorMinSec = 5.0), segmentBySpeech, oneHot)
            .diarize(flowOf(samples))

        assertTrue("no unlabeled span remains after reassignment", result.unlabeledSpans.isEmpty())
        assertEquals(setOf(0, 1), result.centroids.keys)
        assertEquals(1, result.stats.reassignedPieces)
        // C's span now carries A's voice.
        assertTrue(result.segments.any { it.startSec <= 42.0 && it.endSec >= 45.0 && it.speaker == 0 })
    }

    @Test
    fun `a cancel during the embed stage stops the pass within one piece`() = runTest {
        // TASK-1072: the embed seam carries the pass's cancel check, and the
        // fake mirrors the native embedWindow's per-piece placement. The job
        // cancels after the first piece of the first window: the next check
        // must throw before any further piece, window, or the final
        // clustering runs (measured on the RMX3853: a whole window was
        // 72 s, the worst 179 s).
        val samples = audio(150,
            Triple(0, 40, 1f), Triple(41, 100, 2f), Triple(101, 150, 1f))
        lateinit var pass: Deferred<WindowedDiarization>
        var windowsEmbedded = 0
        var piecesEmbedded = 0
        val embed: (FloatArray, List<IntRange>, () -> Unit) -> List<FloatArray?> =
            { window, ranges, checkCancelled ->
                windowsEmbedded++
                val out = ArrayList<FloatArray?>(ranges.size)
                for (range in ranges) {
                    checkCancelled()
                    out += embedByValue(window, listOf(range), checkCancelled).first()
                    piecesEmbedded++
                    if (piecesEmbedded == 1) pass.cancel()
                }
                out
            }
        pass = async(start = CoroutineStart.LAZY) {
            WindowedDiarizer(params, segmentBySpeech, embed)
                .diarize(flowOf(*chunked(samples, 7.3).toTypedArray()), samples.size.toLong())
        }

        val failure = runCatching { pass.await() }.exceptionOrNull()

        assertTrue(failure is CancellationException)
        assertEquals("no second window embeds", 1, windowsEmbedded)
        assertEquals("cancel lands within one piece embedding", 1, piecesEmbedded)
    }

    @Test
    fun `a cancel during the window segmentation stops before any piece embeds`() = runTest {
        // TASK-1072: the native segmentation is the cancellation floor
        // (sherpa ignores the progress callback's return value), so a cancel
        // that lands while it runs takes effect at the check between the
        // segment and embed stages: the window never embeds a piece.
        val samples = audio(60, Triple(0, 55, 1f))
        lateinit var pass: Deferred<WindowedDiarization>
        val segmenting: (FloatArray) -> List<TimeSpan> = { window ->
            val spans = segmentBySpeech(window)
            pass.cancel()
            spans
        }
        var embedCalls = 0
        val embed: (FloatArray, List<IntRange>, () -> Unit) -> List<FloatArray?> = { _, _, _ ->
            embedCalls++
            emptyList()
        }
        pass = async(start = CoroutineStart.LAZY) {
            WindowedDiarizer(params, segmenting, embed).diarize(flowOf(samples))
        }

        val failure = runCatching { pass.await() }.exceptionOrNull()

        assertTrue(failure is CancellationException)
        assertEquals("the embed stage never starts", 0, embedCalls)
    }

    @Test
    fun `the windowed segment-only arm skips the silhouette pass`() {
        // TASK-1069: the native() per-window diarizer keeps the clustering
        // cut threshold-identical (numClusters = 1 would collapse
        // overlapping-speech segments and change the piece set) and turns
        // off only the confidence/silhouette pass, whose values this arm
        // discards. SpeakerDiarizer.create's own default stays true for the
        // full-file arm.
        // SCOPE OF THIS PIN (code review, 2026-12-07): this asserts the
        // CONSTANT only, not the wiring: it cannot prove native() still
        // passes computeConfidence = SEGMENT_ONLY_CONFIDENCE into
        // SpeakerDiarizer.create, because engine construction needs the
        // native library and cannot run on the JVM. A silent reversion of
        // the call site would survive this test; the review-dispensed
        // alternative was dropping the pseudo-test, kept because the
        // constant's existence (and the KDoc on native()) is the recorded
        // decision this test at least keeps visible. Re-javap the AAR on
        // sherpa bumps (TASK-1141): a segmentation-only entry point retires
        // this whole discussion.
        assertEquals(false, WindowedDiarizer.SEGMENT_ONLY_CONFIDENCE)
    }
}
