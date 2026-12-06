package com.antivocale.app.transcription.diarization

import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1060.3: the pure core of the windowed diarization pass. The
 * clustering port is pinned against piece-clustering-oracle.json: 240 real
 * titanet-small piece embeddings with the partitions sherpa-onnx 2.0.2's
 * own FastClustering produced at three thresholds.
 */
class PieceClusteringTest {

    private val params = WindowedDiarizationParams()
    private val rate = 16000

    private fun span(start: Double, end: Double) = TimeSpan(start, end)

    private var nextSegment = 0L

    /** A one-cut segment of its own. */
    private fun piece(start: Double, end: Double, vararg embedding: Float) =
        Piece(span(start, end), PieceClustering.normalized(embedding), segment = nextSegment++)

    /** [count] consecutive [pieceSec] cuts of one new segment starting at [start]. */
    private fun segmentPieces(start: Double, count: Int, vararg embedding: Float, pieceSec: Double = 3.0): List<Piece> {
        val segment = nextSegment++
        return (0 until count).map {
            Piece(span(start + it * pieceSec, start + (it + 1) * pieceSec), PieceClustering.normalized(embedding),
                segment = segment)
        }
    }

    /** Same co-membership for every pair: label values themselves are opaque. */
    private fun assertSamePartition(expected: IntArray, actual: IntArray, message: String) {
        assertEquals(message, expected.size, actual.size)
        for (i in expected.indices) for (j in i + 1 until expected.size) {
            assertEquals(
                "$message: pair ($i, $j)",
                expected[i] == expected[j], actual[i] == actual[j])
        }
    }

    @Test
    fun `complete linkage reproduces sherpa FastClustering on the oracle at every threshold`() {
        val text = javaClass.classLoader!!
            .getResourceAsStream("diarization/piece-clustering-oracle.json")!!
            .bufferedReader().use { it.readText() }
        val oracle = JSONObject(text)
        val pieces = oracle.getJSONArray("pieces")
        val embeddings = List(pieces.length()) { i ->
            val emb = pieces.getJSONObject(i).getJSONArray("emb")
            FloatArray(emb.length()) { emb.getDouble(it).toFloat() }
        }
        val cases = oracle.getJSONArray("cases")
        assertEquals(3, cases.length())
        for (c in 0 until cases.length()) {
            val case = cases.getJSONObject(c)
            val threshold = case.getDouble("threshold").toFloat()
            val json = case.getJSONArray("labels")
            val expected = IntArray(json.length()) { json.getInt(it) }
            val actual = PieceClustering.completeLinkage(embeddings, threshold)
            assertSamePartition(expected, actual, "threshold $threshold")
            assertEquals(expected.toSet().size, actual.toSet().size)
        }
    }

    @Test
    fun `merges at or above the threshold stay apart and those below join`() {
        // Pairwise cosine distances: a-b 0, a-c 1, b-c 1 (orthogonal).
        val a = floatArrayOf(1f, 0f)
        val c = floatArrayOf(0f, 1f)
        assertSamePartition(intArrayOf(0, 0, 1),
            PieceClustering.completeLinkage(listOf(a, a, c), 1.0f), "distance 1 at threshold 1")
        assertSamePartition(intArrayOf(0, 0, 0),
            PieceClustering.completeLinkage(listOf(a, a, c), 1.01f), "distance 1 below threshold 1.01")
    }

    @Test
    fun `complete linkage handles empty and single inputs`() {
        assertEquals(0, PieceClustering.completeLinkage(emptyList(), 0.8f).size)
        assertArrayEquals(intArrayOf(0),
            PieceClustering.completeLinkage(listOf(floatArrayOf(1f, 2f)), 0.8f))
    }

    @Test
    fun `the clustering loops honor the cancellation check`() {
        // TASK-1072: a cancel must stop the linkage mid-loop, not wait out
        // the O(n^2) pass over up to 5000 pieces. The check throws on its
        // second call: one row of the distance matrix completed, the next
        // aborts.
        val rows = (0 until 8).map { floatArrayOf(it.toFloat(), 1f) }
        var checks = 0
        val check = { if (++checks > 1) throw CancellationException("cancelled") }
        val failure = runCatching { PieceClustering.completeLinkage(rows, 0.8f, check) }.exceptionOrNull()

        assertTrue(failure is CancellationException)
        assertEquals(2, checks)
    }

    @Test
    fun `a segment is cut into pieces from its start`() {
        assertEquals(listOf(span(10.0, 13.0), span(13.0, 16.0)),
            PieceClustering.cutPieces(span(10.0, 16.0), 3.0))
        assertEquals(listOf(span(0.0, 3.0), span(3.0, 4.2)),
            PieceClustering.cutPieces(span(0.0, 4.2), 3.0))
    }

    @Test
    fun `a leftover under one second joins the previous piece`() {
        assertEquals(listOf(span(0.0, 3.0), span(3.0, 6.9)),
            PieceClustering.cutPieces(span(0.0, 6.9), 3.0))
        assertEquals(listOf(span(0.0, 3.5)), PieceClustering.cutPieces(span(0.0, 3.5), 3.0))
    }

    @Test
    fun `a short segment is one piece and one under half a second is dropped`() {
        assertEquals(listOf(span(2.0, 2.8)), PieceClustering.cutPieces(span(2.0, 2.8), 3.0))
        assertEquals(emptyList<TimeSpan>(), PieceClustering.cutPieces(span(2.0, 2.4), 3.0))
    }

    @Test
    fun `windows step by window minus overlap and own their core regions`() {
        val total = 25L * 60 * rate
        val plans = PieceClustering.planWindows(total, rate, params)
        assertEquals(3, plans.size)
        assertEquals(listOf(0L, 570L * rate, 1140L * rate), plans.map { it.startSample })
        assertEquals(listOf(600L * rate, 1170L * rate, total), plans.map { it.endSample })
        assertEquals(0.0, plans[0].coreLoSec, 1e-9)
        assertEquals(585.0, plans[0].coreHiSec, 1e-9)
        assertEquals(585.0, plans[1].coreLoSec, 1e-9)
        assertEquals(1155.0, plans[1].coreHiSec, 1e-9)
        assertEquals(1155.0, plans[2].coreLoSec, 1e-9)
        assertEquals(1500.0, plans[2].coreHiSec, 1e-9)
    }

    @Test
    fun `audio no longer than one window is a single window owning everything`() {
        val short = PieceClustering.planWindows(90L * rate, rate, params)
        assertEquals(listOf(WindowPlan(0, 90L * rate, 0.0, 90.0)), short)
        val exact = PieceClustering.planWindows(600L * rate, rate, params)
        assertEquals(listOf(WindowPlan(0, 600L * rate, 0.0, 600.0)), exact)
        assertEquals(emptyList<WindowPlan>(), PieceClustering.planWindows(0, rate, params))
    }

    @Test
    fun `a window ending exactly on the audio end is the last`() {
        val plans = PieceClustering.planWindows(1170L * rate, rate, params)
        assertEquals(2, plans.size)
        assertEquals(1170.0, plans[1].coreHiSec, 1e-9)
    }

    @Test
    fun `a segment crossing a core boundary is split between the two windows`() {
        val plans = PieceClustering.planWindows(25L * 60 * rate, rate, params)
        // The first core ends at 585 (600 - overlap/2); the core is half-open.
        assertEquals(
            listOf(span(580.0, 585.0), span(585.0, 589.0), null),
            plans.map { it.clip(span(580.0, 589.0)) })
        assertEquals(listOf(span(570.0, 584.0), null, null), plans.map { it.clip(span(570.0, 584.0)) })
    }

    @Test
    fun `a cluster below the talk floor joins the nearest large cluster`() {
        val pieces = listOf(
            piece(0.0, 20.0, 1f, 0f, 0f),
            piece(20.0, 40.0, 0f, 1f, 0f),
            piece(40.0, 43.0, 0.9f, 0.1f, 0f),
            piece(43.0, 46.0, 0.1f, 0.9f, 0.2f),
        )
        val absorbed = PieceClustering.absorbSmall(
            listOf(0, 1, 2, 3), pieces, floorSec = 15.0, maxDistance = 0.45)
        assertEquals(listOf(0, 1, 0, 1), absorbed.labels)
        assertEquals(2, absorbed.absorbedClusters)
        assertEquals(6.0, absorbed.absorbedSec, 1e-9)
        assertEquals(0, absorbed.droppedClusters)
    }

    @Test
    fun `labels stay unchanged when no cluster reaches the floor`() {
        val pieces = listOf(piece(0.0, 3.0, 1f, 0f), piece(3.0, 6.0, 0f, 1f))
        assertEquals(listOf(0, 1),
            PieceClustering.absorbSmall(listOf(0, 1), pieces, floorSec = 30.0, maxDistance = 0.45).labels)
    }

    @Test
    fun `a small cluster far from every big one is dropped instead of absorbed`() {
        // Two big speakers on x and y; a short z voice is orthogonal to both
        // (cosine distance 1), a short x-leaning one sits within 0.45 of x.
        val pieces = listOf(
            piece(0.0, 40.0, 1f, 0f, 0f),
            piece(40.0, 80.0, 0f, 1f, 0f),
            piece(80.0, 83.0, 0f, 0f, 1f),
            piece(83.0, 86.0, 1f, 0.3f, 0f),
        )
        val absorbed = PieceClustering.absorbSmall(
            listOf(0, 1, 2, 3), pieces, floorSec = 30.0, maxDistance = 0.45)
        assertEquals(listOf(0, 1, null, 0), absorbed.labels)
        assertEquals(1, absorbed.absorbedClusters)
        assertEquals(1, absorbed.droppedClusters)
        assertEquals(3.0, absorbed.droppedSec, 1e-9)
    }

    @Test
    fun `an absorb-dropped piece rejoins the nearest merged centroid`() {
        // 203 s of talk puts the floor at its 10 s minimum: the 3 s z voice is small
        // and far (past the 0.45 absorb gate), so absorb drops it and TASK-1085
        // reassignment puts its pieces on the nearest merged centroid (x: its
        // embedding leans 0.196 toward x, 0 toward y, deterministic).
        val pieces = listOf(
            piece(0.0, 100.0, 1f, 0f, 0f),
            piece(100.0, 200.0, 0f, 1f, 0f),
            piece(200.0, 203.0, 0.2f, 0f, 1f),
        )
        val result = PieceClustering.diarize(pieces, params.copy(threshold = 0.2f))

        assertEquals(
            listOf(
                DiarizedSegment(0f, 100f, 0, null),
                DiarizedSegment(100f, 200f, 1, null),
                DiarizedSegment(200f, 203f, 0, null),
            ),
            result.segments)
        assertEquals(setOf(0, 1), result.centroids.keys)
        assertEquals(1, result.stats.reassignedPieces)
        assertEquals(3.0, result.stats.reassignedSec, 1e-9)
        // A cue over the reassigned instants now carries the nearest voice.
        val cues = listOf(com.antivocale.app.transcription.TimedSegment(200_500L, 202_500L, "ciao"))
        assertEquals(listOf<Int?>(0), SpeakerLabeler.label(cues, result.segments))
    }

    @Test
    fun `reassigned dropped pieces form a segment of their nearest voice, not an unlabeled span`() {
        // CONTRACT CHANGED BY TASK-1085 reassignment (deliberate): the two
        // contiguous z pieces (6 s, under the 10 s floor, past the absorb
        // gate) used to render as one unlabeled span that outvoted a
        // neighbor's sliver; they now rejoin the nearest merged centroid
        // (both lean toward x) and form a segment of x's voice instead.
        val pieces = listOf(
            piece(0.0, 100.0, 1f, 0f, 0f),
            piece(100.0, 200.0, 0f, 1f, 0f),
            piece(200.0, 203.0, 0.2f, 0f, 1f),
            piece(203.0, 206.0, 0.25f, 0f, 1f),
        )
        val result = PieceClustering.diarize(pieces, params.copy(threshold = 0.2f))

        assertTrue("no unlabeled span remains after reassignment", result.unlabeledSpans.isEmpty())
        assertEquals(2, result.stats.reassignedPieces)
        assertEquals(6.0, result.stats.reassignedSec, 1e-9)
        // A cue over 0.2 s of y and 5 s of the rejoined voice now carries x.
        val cues = listOf(com.antivocale.app.transcription.TimedSegment(199_800L, 205_000L, "ciao"))
        assertEquals(listOf<Int?>(0), SpeakerLabeler.label(cues, result.segments, result.unlabeledSpans))
    }

    @Test
    fun `stage two merges same-voice fragments within the gate into one speaker`() {
        // f is 103 s of talk (above the floor, so absorb leaves it alone) and
        // sits 0.21 cosine from x: past the 0.2 clustering threshold but
        // inside the 0.22 stage-two gate. The merge is the fagioli shape.
        val pieces = listOf(
            piece(0.0, 100.0, 1f, 0f, 0f),
            piece(100.0, 200.0, 0f, 1f, 0f),
            piece(200.0, 303.0, 0.79f, 0.613f, 0f),
        )
        val result = PieceClustering.diarize(pieces, params.copy(threshold = 0.2f))

        assertEquals(2, result.segments.map { it.speaker }.distinct().size)
        assertEquals(1, result.stats.stage2Merges)
        assertEquals(setOf(0, 1), result.centroids.keys)
    }

    @Test
    fun `clusters beyond the stage-two gate never merge`() {
        val pieces = listOf(
            piece(0.0, 100.0, 1f, 0f, 0f),
            piece(100.0, 200.0, 0f, 1f, 0f),
        )
        val result = PieceClustering.diarize(pieces, params.copy(threshold = 0.2f))

        assertEquals(0, result.stats.stage2Merges)
        assertEquals(setOf(0, 1), result.centroids.keys)
    }

    @Test
    fun `a declared count cuts the dendrogram to exactly k speakers`() {
        // The device overshoot shape, made INTENTIONAL by the hint: f sits
        // past the clustering threshold, so the automatic path renders 3
        // fragments; the declared count of 2 cuts the hierarchy so the
        // closest pair merges and y stays its own branch. Stage-2 is
        // skipped under the hint: the cut is the labeling.
        val pieces = listOf(
            piece(0.0, 100.0, 1f, 0f, 0f),
            piece(100.0, 200.0, 0f, 1f, 0f),
            piece(200.0, 303.0, 0.76f, 0.65f, 0f),
        )
        val auto = PieceClustering.diarize(pieces, params.copy(threshold = 0.2f))
        assertEquals(3, auto.segments.map { it.speaker }.distinct().size)

        val hinted = PieceClustering.diarize(
            pieces, params.copy(threshold = 0.2f, speakerCountHint = 2))
        assertEquals(2, hinted.segments.map { it.speaker }.distinct().size)
        assertEquals(0, hinted.stats.stage2Merges)
    }

    @Test
    fun `under the hint absorption stays on as the orphan mitigation`() {
        // CONTRACT (Fable 2026-12-01): absorption runs WITH the floor after
        // the cut, so a sub-floor noise branch that stole a cut slot is
        // absorbed (the measured panel case: a 1 s orphan at k=5). The 3 s
        // z voice here is sub-floor: the hint of 3 cuts to 3 clusters, then
        // absorption drops z back to 2 - the declared-short-voice-under-
        // the-floor case is the documented limitation pending a real-voice
        // test (TASK-1084 #8).
        val pieces = listOf(
            piece(0.0, 100.0, 1f, 0f, 0f),
            piece(100.0, 200.0, 0f, 1f, 0f),
            piece(200.0, 203.0, 0f, 0f, 1f),
        )
        val hinted = PieceClustering.diarize(
            pieces, params.copy(threshold = 0.2f, speakerCountHint = 3))
        assertEquals(2, hinted.segments.map { it.speaker }.distinct().size)
        assertEquals(1, hinted.stats.droppedClusters)
    }

    @Test
    fun `a count hint above the row count degenerates to one cluster per row`() {
        // Fable edge case: the cut cannot create more clusters than rows.
        val pieces = listOf(
            piece(0.0, 100.0, 1f, 0f, 0f),
            piece(100.0, 200.0, 0f, 1f, 0f),
        )
        val hinted = PieceClustering.diarize(
            pieces, params.copy(threshold = 0.2f, speakerCountHint = 5))
        assertEquals(2, hinted.segments.map { it.speaker }.distinct().size)
        assertEquals(0, hinted.stats.stage2Merges)
    }

    @Test
    fun `the anti-collapse guard refuses the merge that would fuse every voice`() {
        // The device catastrophe shape: B-C merge first (0.084), then the
        // A-(BC) union sits 0.208 from A - inside the 0.22 gate but past the
        // 0.19 anti-collapse guard, because that merge would leave ONE
        // speaker for a two-voice recording. With the guard it stops at 2.
        val a = floatArrayOf(1f, 0f)
        val b = floatArrayOf(0.9f, 0.436f)
        val c = floatArrayOf(0.65f, 0.76f)
        val pieces = listOf(
            piece(0.0, 50.0, *a), piece(50.0, 100.0, *a),
            piece(100.0, 150.0, *b), piece(150.0, 200.0, *b),
            piece(200.0, 250.0, *c), piece(250.0, 300.0, *c),
        )
        val labels = listOf(0, 0, 1, 1, 2, 2)
        val merged = PieceClustering.mergeStageTwo(
            labels, pieces, maxDistance = 0.22, antiCollapseMaxDistance = 0.19)

        assertEquals(2, merged.labels.distinct().size)
        assertEquals(1, merged.merges)
    }

    @Test
    fun `a 12 s single-voice clip renders exactly one speaker`() {
        // TASK-1087: a 12.24 s solo voice note rendered 0 speakers ON DEVICE.
        // The core must give exactly one: 4 pieces of one voice form a single
        // 12 s cluster, above the 10 s floor. A failure here pins a core bug;
        // a pass moves the device diagnosis to the extraction/embedding arms.
        val pieces = segmentPieces(0.0, 4, 1f, 0f, 0f, pieceSec = 3.0)
        val result = PieceClustering.diarize(pieces, params.copy(threshold = 0.2f))

        assertEquals(1, result.segments.map { it.speaker }.distinct().size)
        assertEquals(setOf(0), result.centroids.keys)
        assertEquals(0, result.stats.unusableEmbeddings)
    }

    @Test
    fun `the count hint with k=1 is the escape hatch past the anti-collapse guard`() {
        // The same two-fragment solo the guard holds at 2: with a declared
        // count of 1 the count merge runs WITHOUT the guard (the hint is the
        // user's own declaration), so it collapses to one speaker.
        val pieces = listOf(
            piece(0.0, 100.0, 1f, 0f, 0f),
            piece(100.0, 200.0, 0.79f, 0.613f, 0f),
        )
        val hinted = PieceClustering.diarize(
            pieces, params.copy(threshold = 0.2f, speakerCountHint = 1))
        assertEquals(1, hinted.segments.map { it.speaker }.distinct().size)
    }

    @Test
    fun `the anti-collapse guard keeps a two-fragment solo at two speakers`() {
        // CONTRACT CHANGED BY the anti-collapse guard (TASK-1060.8, deliberate):
        // two 100 s fragments of one voice 0.21 cosine apart used to collapse
        // to one speaker; the 2->1 merge now faces the 0.19 guard, so a solo
        // file whose fragments sit in the (0.19, 0.22] band renders two
        // labels. Real within-voice fragments measured 0.172 or less on
        // device, so the band is narrow; and the TASK-1084 count hint (k=1)
        // is the escape hatch, since the count merge runs without the guard.
        val pieces = listOf(
            piece(0.0, 100.0, 1f, 0f, 0f),
            piece(100.0, 200.0, 0.79f, 0.613f, 0f),
        )
        val result = PieceClustering.diarize(pieces, params.copy(threshold = 0.2f))

        assertEquals(2, result.segments.map { it.speaker }.distinct().size)
        assertEquals(0, result.stats.stage2Merges)
    }

    @Test
    fun `stage two keeps merging while some pair stays within the gate`() {
        // Hand-set labels bypass clustering: A-B sit 0.10 cosine apart and
        // the A-B union sits 0.143 from C (while A alone sits 0.28 from C,
        // past the gate), so TWO sequential merges happen and the loop stops
        // only when every pair is past the gate.
        val a = floatArrayOf(1f, 0f)
        val b = floatArrayOf(0.9f, 0.436f)
        val c = floatArrayOf(0.72f, 0.694f)
        val pieces = listOf(
            piece(0.0, 50.0, *a), piece(50.0, 100.0, *a),
            piece(100.0, 150.0, *b), piece(150.0, 200.0, *b),
            piece(200.0, 250.0, *c), piece(250.0, 300.0, *c),
        )
        val labels = listOf(0, 0, 1, 1, 2, 2)
        val merged = PieceClustering.mergeStageTwo(labels, pieces, maxDistance = 0.22)

        assertTrue(merged.labels.all { it == merged.labels[0] })
        assertEquals(2, merged.merges)
        // Deterministic: a second run produces the identical result.
        assertEquals(merged.labels, PieceClustering.mergeStageTwo(labels, pieces, maxDistance = 0.22).labels)
    }

    @Test
    fun `stage two never merges past the gate and null labels are never candidates`() {
        // A and B sit 0.28 cosine apart (past the 0.25 gate): no merge. The
        // null-labeled pieces lean 0.02 from A, closer than anything kept:
        // they must stay null, never dragged into a candidate cluster.
        val a = floatArrayOf(1f, 0f)
        val b = floatArrayOf(0.72f, 0.694f)
        val close = floatArrayOf(0.98f, 0.199f)
        val pieces = listOf(
            piece(0.0, 50.0, *a), piece(50.0, 100.0, *a),
            piece(100.0, 150.0, *b), piece(150.0, 200.0, *b),
            piece(200.0, 250.0, *close), piece(250.0, 300.0, *close),
        )
        val labels = listOf(0, 0, 1, 1, null, null)
        val merged = PieceClustering.mergeStageTwo(labels, pieces, maxDistance = 0.22)

        assertEquals(listOf(0, 0, 1, 1, null, null), merged.labels)
        assertEquals(0, merged.merges)
    }

    @Test
    fun `reassignment joins the nearest merged centroid and never touches subsample nulls`() {
        // Pieces 2 and 3 were absorb-dropped (original cluster labels, now
        // null): piece 2 leans to A, piece 3 to B, so each rejoins its own
        // nearest voice. Piece 4's original label is null (subsample
        // fallback): it stays unlabeled whatever its embedding says.
        val a = floatArrayOf(1f, 0f)
        val b = floatArrayOf(0f, 1f)
        val leanA = floatArrayOf(0.6f, 0.2f)
        val leanB = floatArrayOf(0.2f, 0.6f)
        val anywhere = floatArrayOf(0.7071f, 0.7071f)
        val pieces = listOf(
            piece(0.0, 50.0, *a), piece(50.0, 100.0, *a),
            piece(100.0, 150.0, *b), piece(150.0, 200.0, *b),
            piece(200.0, 250.0, *leanA),
            piece(250.0, 300.0, *leanB),
            piece(300.0, 350.0, *anywhere),
        )
        val labels = listOf<Int?>(0, 0, 1, 1, null, null, null)
        val original = listOf<Int?>(0, 0, 1, 1, 2, 3, null)
        val reassigned = PieceClustering.reassignDropped(labels, pieces, original)

        assertEquals(listOf<Int?>(0, 0, 1, 1, 0, 1, null), reassigned.labels)
        assertEquals(2, reassigned.pieces)
        assertEquals(100.0, reassigned.sec, 1e-9)
    }

    @Test
    fun `a null label stays null and changes no cluster's floor status or centroid`() {
        // The null row's 30 s of y would lift cluster 1 over the floor, and
        // its embedding would pull centroid 0 away from cluster 1's (0.6, 0.8).
        val withNull = listOf(
            piece(0.0, 20.0, 1f, 0f),
            piece(20.0, 25.0, 0.6f, 0.8f),
            piece(25.0, 55.0, 0f, 1f),
        )
        val absorbed = PieceClustering.absorbSmall(listOf(0, 1, null), withNull, floorSec = 15.0, maxDistance = 0.45)
        val without = PieceClustering.absorbSmall(listOf(0, 1), withNull.take(2), floorSec = 15.0, maxDistance = 0.45)

        assertEquals(listOf(0, 0, null), absorbed.labels)
        assertEquals(without.labels + listOf<Int?>(null), absorbed.labels)
        assertEquals(without.absorbedClusters, absorbed.absorbedClusters)
        assertEquals(without.absorbedSec, absorbed.absorbedSec, 1e-9)
        assertEquals(without.droppedClusters, absorbed.droppedClusters)
    }

    @Test
    fun `the relative floor keeps a short real speaker and absorbs a fragment of its voice`() {
        // 124 s of talk: 2 percent is 2.48 s, so the 10 s minimum sets the
        // floor, well under the 30 s cap. The 10 s y speaker survives; a 4 s
        // y-leaning fragment clusters apart at 0.05 but sits within the gate
        // of y, so it joins y instead of becoming a third speaker.
        val pieces = (0 until 10).map { piece(it * 11.0, it * 11.0 + 11, 1f, 0f) } +
            (0 until 5).map { piece(200 + it * 2.0, 202 + it * 2.0, 0f, 1f) } +
            piece(300.0, 304.0, 0.5f, 1f)
        val result = PieceClustering.diarize(pieces, params.copy(threshold = 0.05f))

        assertEquals(2, result.centroids.size)
        assertEquals(
            listOf(DiarizedSegment(200f, 210f, 1, null), DiarizedSegment(300f, 304f, 1, null)),
            result.segments.takeLast(2))
        assertEquals(1, result.stats.absorbedClusters)
        assertEquals(4.0, result.stats.absorbedSec, 1e-9)
        assertEquals(0, result.stats.droppedClusters)
    }

    @Test
    fun `the floor is the fraction of talk between the minimum and the cap`() {
        assertEquals(10.0, params.absorbFloorFor(120.0), 1e-9)
        assertEquals(20.0, params.absorbFloorFor(1000.0), 1e-9)
        assertEquals(30.0, params.absorbFloorFor(10_000.0), 1e-9)
        // A minimum above the cap: the cap wins.
        assertEquals(5.0, WindowedDiarizationParams(absorbFloorSec = 5.0).absorbFloorFor(120.0), 1e-9)
    }

    @Test
    fun `clustering never receives more rows than maxPieces`() {
        val embeddings = (0 until 8).map { if (it % 2 == 0) floatArrayOf(1f, 0f) else floatArrayOf(0f, 1f) }
        val seen = ArrayList<Int>()
        val labels = PieceClustering.clusterBounded(embeddings, 0.5f, maxPieces = 4, maxDistance = 0.45) { rows, threshold, _ ->
            seen += rows.size
            PieceClustering.completeLinkage(rows, threshold)
        }.labels
        assertEquals(listOf(4), seen)
        assertEquals(8, labels.size)
    }

    @Test
    fun `alternating turns coarsen cannot shrink are subsampled and each piece keeps its voice`() {
        // Six separate 5 s turns alternate x and y, so no contiguous pair
        // merges. maxPieces 4 clusters a subsample of four rows, which holds
        // both voices (only three rows are x); the other two rows join their
        // nearest centroid.
        val pieces = (0 until 6).map {
            if (it % 2 == 0) piece(it * 10.0, it * 10.0 + 5, 1f, 0.05f) else piece(it * 10.0, it * 10.0 + 5, 0.05f, 1f)
        }
        val result = PieceClustering.diarize(pieces, params.copy(maxPieces = 4))

        assertEquals(6, result.stats.piecesAfterCoarsen)
        assertEquals(2, result.stats.rawClusters)
        assertEquals(listOf(0, 1, 0, 1, 0, 1), result.segments.map { it.speaker })
    }

    @Test
    fun `a subsample of half the rows keeps both voices of strictly alternating turns`() {
        // n = 2 x maxPieces: an evenly spaced subsample would take only the
        // even rows, so one voice would never reach the clustering.
        val embeddings = (0 until 100).map { if (it % 2 == 0) floatArrayOf(1f, 0f) else floatArrayOf(0f, 1f) }
        val labels = PieceClustering.clusterBounded(embeddings, 0.5f, maxPieces = 50, maxDistance = 0.45).labels

        val even = labels.filterIndexed { i, _ -> i % 2 == 0 }.toSet()
        val odd = labels.filterIndexed { i, _ -> i % 2 == 1 }.toSet()
        assertEquals(1, even.size)
        assertEquals(1, odd.size)
        assertTrue("both voices survive", even != odd)
    }

    /** The rows clusterBounded's seeded subsample takes for [n] rows: it depends only on the count. */
    private fun sampledRows(n: Int, maxPieces: Int): Set<Int> {
        val probe = (0 until n).map { floatArrayOf(it.toFloat(), 1f) }
        val sampled = HashSet<Int>()
        PieceClustering.clusterBounded(probe, 0.5f, maxPieces, maxDistance = 0.45) { rows, threshold, _ ->
            rows.forEach { row -> sampled += probe.indexOfFirst { it === row } }
            PieceClustering.completeLinkage(rows, threshold)
        }
        return sampled
    }

    /** Alternating A and B rows with [placed] embeddings put in unsampled rows, in index order. */
    private fun withUnsampled(n: Int, maxPieces: Int, placed: List<FloatArray>): Pair<List<FloatArray>, List<Int>> {
        val dim = placed.first().size
        val a = FloatArray(dim).also { it[0] = 1f }
        val b = FloatArray(dim).also { it[1] = 1f }
        val sampled = sampledRows(n, maxPieces)
        val rows = (0 until n).filter { it !in sampled }.take(placed.size)
        val embeddings = (0 until n).map { i ->
            val k = rows.indexOf(i)
            if (k >= 0) placed[k] else if (i % 2 == 0) a.copyOf() else b.copyOf()
        }
        return embeddings to rows
    }

    @Test
    fun `an unsampled row of a voice the subsample missed is unlabeled, never put on a speaker`() {
        // 20 separate 5 s pieces of alternating A and B, maxPieces 10: half
        // are sampled. Four unsampled rows hold a voice C orthogonal to both
        // (cosine distance 1, past the 0.45 gate); one unsampled row leans
        // to A at distance 0.6, inside the 0.8 threshold but past the gate.
        val c = floatArrayOf(0f, 0f, 1f, 0f)
        val leaning = floatArrayOf(0.4f, 0f, 0f, 0.9165f)
        val (embeddings, rows) = withUnsampled(20, 10, listOf(c, c, c, c, leaning))
        val pieces = embeddings.mapIndexed { i, e -> piece(i * 10.0, i * 10.0 + 5, *e) }
        val result = PieceClustering.diarize(pieces, params.copy(maxPieces = 10))

        for (row in rows) {
            val start = row * 10f
            assertTrue("no speaker over unsampled row $row",
                result.segments.none { it.startSec < start + 5f && it.endSec > start })
        }
        assertEquals("only A and B have centroids", 2, result.centroids.size)
        assertEquals("every other piece keeps a speaker", 15, result.segments.size)
        assertEquals(5, result.stats.unlabeledUnsampled)
        assertEquals(25.0, result.stats.unlabeledUnsampledSec, 1e-9)
        assertEquals(false, result.stats.subsampleRefused)
    }

    @Test
    fun `an unsampled row of a sampled voice within the gate gets that voice`() {
        // Cosine distance 0.04 and 0.44 from A, 1 from B: both inside 0.45.
        val close = floatArrayOf(1f, 0.3f, 0f, 0f)
        val edge = floatArrayOf(0.56f, 0f, 0f, 0.8285f)
        val (embeddings, rows) = withUnsampled(20, 10, listOf(close, edge))
        val labels = PieceClustering.clusterBounded(embeddings, 0.8f, maxPieces = 10, maxDistance = 0.45).labels

        val aLabel = labels[(0 until 20).first { it !in rows && it % 2 == 0 }]
        assertEquals(listOf(aLabel, aLabel), rows.map { labels[it] })
        assertTrue("A is labeled", aLabel != null)
    }

    @Test
    fun `more than twice maxPieces after coarsen leaves every piece unlabeled`() {
        // 21 separate turns cannot coarsen; a subsample of 10 would be under half.
        val pieces = (0 until 21).map {
            if (it % 2 == 0) piece(it * 10.0, it * 10.0 + 5, 1f, 0f) else piece(it * 10.0, it * 10.0 + 5, 0f, 1f)
        }
        val result = PieceClustering.diarize(pieces, params.copy(maxPieces = 10))

        assertEquals(emptyList<DiarizedSegment>(), result.segments)
        assertEquals(emptyMap<Int, FloatArray>(), result.centroids)
        assertTrue(result.stats.subsampleRefused)
        assertEquals(21, result.stats.unlabeledUnsampled)
        assertEquals(105.0, result.stats.unlabeledUnsampledSec, 1e-9)
        var linked = 0
        PieceClustering.clusterBounded(pieces.map { it.embedding }, 0.8f, maxPieces = 10, maxDistance = 0.45) { rows, t, _ ->
            linked++
            PieceClustering.completeLinkage(rows, t)
        }
        assertEquals("nothing is clustered", 0, linked)
    }

    @Test
    fun `stats count pieces, clusters, absorbed and dropped talk`() {
        // Six contiguous x pieces coarsen pairwise into three to fit 5.
        // 185 s of talk puts the floor at its 10 s minimum: the 3 s x-leaning cluster
        // is close (absorbed), the 2 s z cluster is far (dropped).
        val pieces = segmentPieces(0.0, 6, 1f, 0f, 0f, pieceSec = 30.0) + listOf(
            piece(200.0, 203.0, 1f, 0.5f, 0f),
            piece(210.0, 212.0, 0f, 0f, 1f),
        )
        val stats = PieceClustering.diarize(
            pieces, params.copy(threshold = 0.05f, maxPieces = 5)).stats

        assertEquals(
            WindowedDiarizationStats(
                piecesIn = 8, piecesAfterCoarsen = 5, rawClusters = 3,
                absorbedClusters = 1, absorbedSec = 3.0,
                droppedClusters = 1, droppedSec = 2.0, maxPieces = 5,
                // TASK-1085: the dropped z piece rejoins the only merged
                // centroid (x); stage two has no kept pair within the gate.
                stage2Merges = 0,
                reassignedPieces = 1, reassignedSec = 2.0),
            stats)
    }

    @Test
    fun `budget-derived bounds hit their floors on a small budget and caps on a large one`() {
        val small = WindowedDiarizationParams.forRetentionBudget(512L * 1024, rate)
        assertEquals(500, small.maxPieces)
        assertEquals(300.0, small.windowSec, 1e-9)

        val large = WindowedDiarizationParams.forRetentionBudget(1024L * 1024 * 1024, rate)
        assertEquals(5000, large.maxPieces)
        assertEquals(600.0, large.windowSec, 1e-9)

        // 64 MiB: sqrt(16 Mi) pieces, whose float matrix fits half the budget.
        val budget = 64L * 1024 * 1024
        val mid = WindowedDiarizationParams.forRetentionBudget(budget, rate)
        assertEquals(4096, mid.maxPieces)
        assertTrue(mid.maxPieces.toLong() * (mid.maxPieces - 1) / 2 * 4 <= budget / 2)
        // 100 MB: the window buffer (64000 B/s) gets a quarter of the budget.
        assertEquals(390.0, WindowedDiarizationParams.forRetentionBudget(100_000_000L, rate).windowSec, 1e-9)
    }

    @Test
    fun `assembly merges touching same-speaker pieces and densifies ids by first appearance`() {
        val pieces = listOf(
            piece(6.0, 9.0, 1f),
            piece(0.0, 3.0, 1f),
            piece(3.0, 6.0, 1f),
            piece(10.0, 13.0, 1f),
            piece(13.0, 15.0, 1f),
        )
        val segments = PieceClustering.assemble(pieces, intArrayOf(7, 4, 4, 4, 7))
        assertEquals(
            listOf(
                DiarizedSegment(0f, 6f, 0, null),
                DiarizedSegment(6f, 9f, 1, null),
                DiarizedSegment(10f, 13f, 0, null),
                DiarizedSegment(13f, 15f, 1, null),
            ),
            segments,
        )
    }

    @Test
    fun `same-speaker pieces separated by a gap stay separate`() {
        val pieces = listOf(piece(0.0, 3.0, 1f), piece(4.0, 7.0, 1f))
        assertEquals(2, PieceClustering.assemble(pieces, intArrayOf(0, 0)).size)
        assertTrue(PieceClustering.assemble(emptyList(), IntArray(0)).isEmpty())
    }

    @Test
    fun `touching pieces at non-representable boundaries rejoin into one turn`() {
        // A segment at 593.1 s: its Double cut points round DOWN as Float, so a
        // Float-rounded end compared with the next exact start split the turn.
        val cuts = PieceClustering.cutPieces(span(590.1, 602.1), 3.0)
        val pieces = cuts.map { Piece(it, PieceClustering.normalized(floatArrayOf(1f, 0f)), segment = 0) }
        val segments = PieceClustering.assemble(pieces, IntArray(pieces.size))
        assertEquals(1, segments.size)
        assertEquals(590.1f, segments.single().startSec)
        assertEquals(602.1f, segments.single().endSec)
    }

    @Test
    fun `an overlapping piece of another speaker does not break a turn`() {
        val pieces = listOf(
            piece(0.0, 3.0, 1f, 0f), piece(1.0, 2.0, 0f, 1f), piece(3.0, 6.0, 1f, 0f))
        val segments = PieceClustering.assemble(pieces, intArrayOf(0, 1, 0))
        assertEquals(
            listOf(DiarizedSegment(0f, 6f, 0, null), DiarizedSegment(1f, 2f, 1, null)),
            segments)
    }

    @Test
    fun `coarsening halves contiguous pieces until the count fits`() {
        // Two segments of four 3 s pieces each, with a gap between them.
        val pieces = segmentPieces(0.0, 4, 1f, 0f) + segmentPieces(20.0, 4, 0f, 1f)
        val coarse = PieceClustering.coarsen(pieces, 4)
        assertEquals(4, coarse.size)
        assertEquals(listOf(span(0.0, 6.0), span(6.0, 12.0), span(20.0, 26.0), span(26.0, 32.0)),
            coarse.map { it.span })
        assertEquals(pieces, PieceClustering.coarsen(pieces, 8))
        // Nothing contiguous left to merge: returned as is, never looping.
        val isolated = listOf(piece(0.0, 3.0, 1f, 0f), piece(5.0, 8.0, 1f, 0f))
        assertEquals(isolated, PieceClustering.coarsen(isolated, 1))
    }

    @Test
    fun `coarsening never merges abutting pieces of two different segments`() {
        // Speaker x's segment ends exactly where speaker y's starts (sherpa's
        // frame-quantized boundaries are equal floats): the touching pieces
        // belong to different voices and must keep their own embeddings. One
        // x piece puts the turn inside the first pair the halving visits.
        val pieces = segmentPieces(0.0, 1, 1f, 0f) + segmentPieces(3.0, 2, 0f, 1f)
        val coarse = PieceClustering.coarsen(pieces, 2)
        assertEquals(listOf(span(0.0, 3.0), span(3.0, 9.0)), coarse.map { it.span })
        assertEquals(1f, coarse[0].embedding[0], 1e-6f)
        assertEquals(1f, coarse[1].embedding[1], 1e-6f)
        // Overlapped speech: y (7-13 s) lost its first cut, so its second cut
        // touches x's last one at 10 s. A later cut of ITS OWN segment is
        // still a different voice from x.
        val overlapped = segmentPieces(0.0, 1, 1f, 0f, pieceSec = 10.0) + segmentPieces(10.0, 1, 0f, 1f)
        assertEquals(listOf(span(0.0, 10.0), span(10.0, 13.0)),
            PieceClustering.coarsen(overlapped, 1).map { it.span })
        // A merged half of one segment still merges with a raw cut of it:
        // three cuts halve to [0-6, 6-9], which then must join into [0-9].
        val three = segmentPieces(0.0, 3, 1f, 0f)
        assertEquals(listOf(span(0.0, 9.0)), PieceClustering.coarsen(three, 1).map { it.span })
    }

    @Test
    fun `parameters that would stall or drop every piece are rejected`() {
        for (bad in listOf(
            { WindowedDiarizationParams(windowSec = 30.0, overlapSec = 29.5) },
            { WindowedDiarizationParams(pieceSec = 0.4) },
        )) {
            assertTrue(runCatching { bad() }.exceptionOrNull() is IllegalArgumentException)
        }
    }

    @Test
    fun `diarize keys each speaker's centroid by its dense id`() {
        // Speaker B (y axis) speaks first, so it is dense id 0; its pieces
        // lean either side of the axis, so the centroid is their normalized sum.
        val pieces = listOf(
            piece(0.0, 3.0, 0.1f, 1f),
            piece(3.0, 6.0, -0.1f, 1f),
            piece(10.0, 13.0, 1f, 0f),
            piece(13.0, 16.0, 1f, 0f),
        )
        val result = PieceClustering.diarize(pieces, params.copy(absorbFloorSec = 1.0))

        assertEquals(listOf(0, 1), result.segments.map { it.speaker })
        assertEquals(setOf(0, 1), result.centroids.keys)
        assertArrayEquals(floatArrayOf(0f, 1f), result.centroids.getValue(0), 1e-6f)
        assertArrayEquals(floatArrayOf(1f, 0f), result.centroids.getValue(1), 1e-6f)
    }

    @Test
    fun `an absorbed speaker's pieces count toward the centroid of the speaker it joined`() {
        // The short x-leaning turn clusters alone at 0.2, is under the floor,
        // and joins the long x speaker (closer by cosine than y).
        val pieces = listOf(
            piece(0.0, 3.0, 1f, 0f),
            piece(3.0, 6.0, 1f, 0f),
            piece(6.0, 7.0, 1f, 0.8f),
            piece(10.0, 40.0, 0f, 1f),
        )
        val result = PieceClustering.diarize(pieces, params.copy(threshold = 0.2f, absorbFloorSec = 5.0))

        assertEquals(setOf(0, 1), result.centroids.keys)
        val x = result.centroids.getValue(0)
        assertTrue("the absorbed piece pulls the centroid off the axis", x[1] > 0f)
        assertEquals(1.0, kotlin.math.sqrt((x[0] * x[0] + x[1] * x[1]).toDouble()), 1e-5)
    }
}
