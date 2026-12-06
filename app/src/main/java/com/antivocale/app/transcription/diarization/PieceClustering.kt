package com.antivocale.app.transcription.diarization

import kotlin.math.sqrt

/**
 * TASK-1060.3: the parameters of the windowed diarization pass. The
 * [windowSec] range, [overlapSec], [pieceSec] and [threshold] are the
 * TASK-1060.2 spike's recommendation (zero merges on all six window x
 * composite cells at threshold 0.8; the first merge appears a full 0.1 step
 * higher) and [absorbMaxDistance] is measured on the same composites; the
 * KDoc of each other knob says where it comes from. TASK-1060.7: the
 * orchestrator derives [windowSec] and [maxPieces] from the device's memory
 * budget through [forRetentionBudget].
 */
data class WindowedDiarizationParams(
    val windowSec: Double = MAX_WINDOW_SEC,
    val overlapSec: Double = 30.0,
    val pieceSec: Double = 3.0,
    val threshold: Float = SpeakerDiarizer.AUTO_THRESHOLD,
    /**
     * A cluster with less talk than the floor [absorbFloorFor] derives is
     * absorbed or dropped. This is the floor's cap (TASK-1061).
     */
    val absorbFloorSec: Double = 30.0,
    /**
     * TASK-1060.7: the floor scales with the file's total piece talk, so a
     * short two-person note does not lose a real speaker to the 30 s cap.
     * UNMEASURED: no spike number stands behind 0.02; the TASK-1060.8
     * real-audio ground truth measures it.
     */
    val absorbFloorFraction: Double = 0.02,
    /**
     * TASK-1060.7: the floor never drops below this, so complete-linkage
     * fragments of one voice (3 to 6 s on a short run) still face the
     * [absorbMaxDistance] gate instead of becoming speakers of their own,
     * while a real 10 s speaker in a short note survives. A real speaker
     * with less than 10 s of talk in a short note is dropped: its pieces
     * then rejoin the nearest POST-MERGE centroid through
     * [reassignDropped] (TASK-1085, the measured no-cap variant: these
     * pieces carry a real cluster centroid from their own audio, unlike
     * subsample-fallback nulls which no voice's clustering ever saw), so
     * the old "its cues stay unlabeled, never put on another speaker"
     * guarantee holds only past the reassignment's reach. UNMEASURED: no
     * spike number stands behind 10 s; the TASK-1060.8 real-audio ground
     * truth decides the value. A value above [absorbFloorSec] is legal:
     * the cap wins.
     */
    val absorbFloorMinSec: Double = 10.0,
    /**
     * TASK-1060.7: a sub-floor cluster joins its nearest big cluster only
     * within this cosine distance of the two normalized centroids;
     * otherwise its pieces are dropped and carry no speaker. On the
     * TASK-1060.2 VoxPopuli composites with a 30 s floor, ungated
     * absorption put 33 of 71 small clusters on the wrong speaker; at 0.45
     * only 2 of 24 accepted were wrong, agreement rose from
     * 0.9928/0.9934/0.9921 to 0.996/0.9971/0.9954 for 0.5 pt of coverage,
     * merges stayed 0.
     */
    val absorbMaxDistance: Double = 0.45,
    /**
     * TASK-1060.8/1085 second stage: after absorption, same-voice fragment
     * clusters merge while the cosine distance between their normalized
     * centroids stays within this gate (greedy closest pair, relabel only,
     * never split). Measured on the fagioli 2-voice real recording
     * (eval/second_stage_merge_probe.py + eval/stage2_full_coverage.py):
     * 0.25 collapses 17 desktop fragment ids to the exact 2-voice truth,
     * processo 6 -> 2, panel 6 -> 5, zero reference merges; 0.35 overshoots
     * fagioli to 1 id. DEVICE CALIBRATION 2026-11-30: on the RMX3853 the
     * same recording's cross-voice centroid distance is 0.242 (the desktop
     * value is above 0.25), so 0.25 fused BOTH voices into one speaker;
     * 0.22 sits between the device's within-voice maximum (0.172) and the
     * cross-voice pair (0.242), and on the desktop only fagioli's last
     * fragment merge (0.236) is lost, degrading gracefully to 3 fragments.
     * The asymmetry picks the tighter value: an under-merge is catastrophic
     * (one speaker for everything), an extra fragment is the old status
     * quo. The distance gate IS the guard: no talk-fraction or piece-count
     * caps, which would refuse the legitimate dominant-voice fragment
     * merges this stage exists to make (Fable design review 2026-11-30).
     */
    val stage2MaxDistance: Double = 0.22,
    /**
     * TASK-1084: a user-declared speaker count for the retranscribe flow
     * (0 = auto, the default; k >= 1 = AT MOST k speakers: exactly k at
     * the cut, but the post-cut absorption can merge a sub-floor declared
     * voice, and the chip copy must not promise more). With a hint the
     * clustering becomes the dendrogram cut [completeLinkageK] (the first
     * n-k merges in height order: exactly k by construction), then
     * absorption runs WITH its floor as the orphan mitigation (a sub-floor
     * noise fragment is absorbed into its nearest cluster; a declared voice
     * above the floor survives), while the gated stage-2 merge and the
     * reassignment pass are SKIPPED (the cut is the labeling; stage-2 could
     * re-fuse a forced split of similar voices). k <= 1 labels everything
     * as one speaker; more clusters than rows degenerates to one cluster
     * per row. The subsample path applies the cut to the sample and
     * unsampled rows keep the centroid-gate rule. The clustering refusal
     * path (more than twice maxPieces) is unaffected: a hint cannot
     * override it, and every cue stays unlabeled.
     */
    val speakerCountHint: Int = 0,
    /**
     * TASK-1060.8 anti-collapse guard: the merge that would collapse the
     * recording to ONE speaker faces this tighter gate instead of
     * [stage2MaxDistance]. Device evidence 2026-11-30: on the RMX3853 the
     * 2-voice interview's final cross-voice merge sat at 0.242 (inside the
     * 0.25 gate then) and fused both voices; every within-voice merge on
     * the same device stayed at or under 0.172, so 0.19 blocks the
     * catastrophic transition at no measured cost (the desktop probe at
     * 0.22/0.19 runs inert on all three real files: no merge ever reaches
     * the 2->1 step inside the window). The asymmetric-risk constant: an
     * extra fragment is the old status quo, one speaker for everything is
     * the worst render the pass can produce.
     */
    val antiCollapseMaxDistance: Double = 0.19,
    /**
     * Bound on the rows of the clustering's condensed distance matrix
     * (n(n-1)/2 floats, about 50 MB at the 5000 cap). [forRetentionBudget]
     * derives it from the memory budget, 500..5000. Above it, adjacent
     * pieces of one segment are merged pairwise (embeddings averaged); when
     * that cannot reach it, PieceClustering.clusterBounded subsamples up to
     * twice the cap and leaves every piece unlabeled past that.
     */
    val maxPieces: Int = MAX_PIECES,
) {
    init {
        // At least a second of stride, so neither the planner nor the
        // streaming driver can stall on a window that never advances.
        require(overlapSec >= 0 && windowSec - overlapSec >= 1.0) {
            "the window must exceed the overlap by at least 1 s"
        }
        require(pieceSec >= 1.0) { "pieces under 1 s would all be dropped as too short" }
        require(maxPieces >= 2) { "maxPieces must allow a clustering" }
        require(absorbMaxDistance in 0.0..2.0) { "cosine distance lies in 0..2" }
        require(stage2MaxDistance in 0.0..2.0) { "cosine distance lies in 0..2" }
        require(speakerCountHint >= 0) { "the speaker count hint cannot be negative" }
        require(antiCollapseMaxDistance in 0.0..2.0) { "cosine distance lies in 0..2" }
        require(absorbFloorFraction in 0.0..1.0) { "the floor fraction lies in 0..1" }
        require(absorbFloorMinSec >= 0) { "the floor's minimum cannot be negative" }
    }

    /**
     * The talk floor for a file whose pieces total [talkSec]: all coarsened
     * talk, labeled or not (PieceClustering.diarize says why).
     */
    fun absorbFloorFor(talkSec: Double): Double =
        minOf(absorbFloorSec, maxOf(absorbFloorMinSec, absorbFloorFraction * talkSec))

    companion object {
        const val MAX_PIECES = 5000
        const val MIN_PIECES = 500
        const val MAX_WINDOW_SEC = 600.0
        const val MIN_WINDOW_SEC = 300.0

        /**
         * TASK-1060.7: bounds from the raw retention budget
         * (AudioDurationPolicy.retentionBudgetBytes). The piece cap keeps
         * the condensed float matrix (about 2 n^2 bytes) within half the
         * budget and the window's float buffer gets a quarter of it, but the
         * [MIN_PIECES] and [MIN_WINDOW_SEC] floors override a tiny budget so
         * the pass still clusters at a usable resolution. The buffer itself
         * never exceeds one window; two transients briefly hold an old and
         * a new array: growing the buffer (doubling while the decode length
         * is unknown or undercounted, straight to the window past half of
         * it) holds at most 1.5 windows, or under 2 when the first buffer
         * was sized to an undercounted estimate above half a window, and
         * the final partial window's exact-size copy under 2 windows. The
         * window clamps to 5..10 min (the TASK-1060.2 spike measured 5-min
         * and 10-min windows equivalent at threshold 0.8).
         */
        fun forRetentionBudget(budgetBytes: Long, sampleRate: Int): WindowedDiarizationParams {
            require(sampleRate > 0) { "the sample rate must be positive" }
            val budget = budgetBytes.coerceAtLeast(0L)
            val windowBytesPerSec = sampleRate * Float.SIZE_BYTES.toLong()
            return WindowedDiarizationParams(
                windowSec = (budget / (4 * windowBytesPerSec)).toDouble()
                    .coerceIn(MIN_WINDOW_SEC, MAX_WINDOW_SEC),
                maxPieces = sqrt(budget / 4.0).toInt().coerceIn(MIN_PIECES, MAX_PIECES),
            )
        }
    }
}

/** A time span in absolute seconds from the audio's start. */
data class TimeSpan(val startSec: Double, val endSec: Double) {
    val durationSec: Double get() = endSec - startSec
}

/**
 * One window of the decode timeline. The window owns its core region
 * [coreLoSec, coreHiSec): the overlap halves belong to its neighbours, and
 * every segment is clipped to the core, so a turn crossing an overlap is
 * covered exactly once, its two halves embedded by the two windows (the
 * midpoint ownership the spike first measured could keep a truncated turn
 * in both windows; clipping measured equal or better, TASK-1060.3 notes).
 */
data class WindowPlan(
    val startSample: Long,
    val endSample: Long,
    val coreLoSec: Double,
    val coreHiSec: Double,
) {
    fun clip(segment: TimeSpan): TimeSpan? {
        val start = maxOf(segment.startSec, coreLoSec)
        val end = minOf(segment.endSec, coreHiSec)
        return if (end > start) TimeSpan(start, end) else null
    }
}

/** One embedded piece of a segment; [embedding] is L2-normalized. */
class Piece(
    val span: TimeSpan,
    val embedding: FloatArray,
    /** The segment this piece was cut from, unique per run; [PieceClustering.coarsen] merges only within one. */
    val segment: Long,
)

/**
 * TASK-1060.4: the windowed pass's output. [centroids] maps each dense
 * speaker id of [segments] to the L2-normalized sum of that speaker's piece
 * embeddings: the windowed pass never holds the whole file's samples, so
 * the naming pass matches these voiceprints instead of re-embedding audio.
 * TASK-1060.9: [unlabeledSpans] is the speech of every piece left without a
 * speaker, in time order with touching or overlapping spans merged, so the
 * cue join can count it as a vote for no speaker instead of a gap.
 * WindowedDiarizer adds the pieces that got no usable embedding. Known,
 * accepted gap: segments under the 0.5 s piece minimum never become pieces
 * and stay a plain gap (mostly backchannels, judged acceptable in the
 * Fable second opinion); deriving the coverage as "all speech minus labeled
 * segments" was tried (e0d846d5) and reverted because it turned Float edge
 * remnants, overlapped speech and window-boundary tails into false unknowns.
 */
class WindowedDiarization(
    val segments: List<DiarizedSegment>,
    val centroids: Map<Int, FloatArray>,
    val stats: WindowedDiarizationStats,
    val unlabeledSpans: List<TimeSpan> = emptyList(),
    /** TASK-1084: the pass's effective params as a compact k=v string,
     * filled by the production seam (the params are built inside it); null
     * on test doubles. Rides here so [speakerPassStats] can carry it onto
     * the row. */
    val paramsSummary: String? = null,
)

/**
 * TASK-1060.7: what the global clustering did, so a bad device result can
 * be diagnosed from the log. Seconds are piece talk time. [rawClusters]
 * counts complete linkage's clusters (of the subsample past maxPieces), so
 * a high value is over-segmentation.
 */
data class WindowedDiarizationStats(
    val piecesIn: Int,
    val piecesAfterCoarsen: Int,
    val rawClusters: Int,
    val absorbedClusters: Int,
    val absorbedSec: Double,
    val droppedClusters: Int,
    val droppedSec: Double,
    /** Pieces whose embedding was non-finite or unnormalizable, dropped before clustering. */
    val unusableEmbeddings: Int = 0,
    /**
     * TASK-1087: pieces whose embedding extraction returned null (piece too
     * short, or an extraction failure) at the WindowedDiarizer stage. A
     * distinct null arm from [unusableEmbeddings]: with both at zero and
     * every cue unlabeled, the clustering input itself was empty.
     */
    val nullEmbeddingDrops: Int = 0,
    /**
     * TASK-1060.9: pieces the subsample fallback left without a speaker
     * (unsampled and past the gate of every sampled voice, or every piece
     * when [subsampleRefused]), and their talk: the fallback's cost.
     */
    val unlabeledUnsampled: Int = 0,
    val unlabeledUnsampledSec: Double = 0.0,
    /** TASK-1060.9: more than twice maxPieces after coarsen, so nothing was clustered. */
    val subsampleRefused: Boolean = false,
    /** The piece cap the pass ran with, so a refusal can be logged against it. */
    val maxPieces: Int = 0,
    /** TASK-1060.8 stage two: same-voice fragment clusters merged by centroid distance. */
    val stage2Merges: Int = 0,
    /** TASK-1060.8: one line per merge (labels, distance, merged talk) for the log. */
    val stage2Detail: List<String> = emptyList(),
    /** TASK-1085: absorb-dropped pieces re-assigned to the nearest merged centroid. */
    val reassignedPieces: Int = 0,
    val reassignedSec: Double = 0.0,
)

/**
 * TASK-1060.7: [clusterBounded]'s per-row labels (null for a row the
 * fallback leaves unlabeled) and how many clusters complete linkage found.
 */
class BoundedClusters(val labels: List<Int?>, val linkageClusters: Int, val refused: Boolean = false)

/**
 * TASK-1060.7: [labels] holds each piece's cluster after absorption, null
 * for a piece whose small cluster was too far from every big one or that
 * the subsample fallback left unlabeled.
 */
class Absorption(
    val labels: List<Int?>,
    val absorbedClusters: Int,
    val absorbedSec: Double,
    val droppedClusters: Int,
    val droppedSec: Double,
    /** Pieces whose embedding was non-finite or unnormalizable, dropped before clustering. */
    val unusableEmbeddings: Int = 0,
)

/** TASK-1060.8: the stage-two centroid-merge result. [detail] lines feed the stats log. */
class Stage2Merge(
    val labels: List<Int?>,
    val detail: List<String>,
) {
    val merges: Int get() = detail.size
}

/** TASK-1085: absorb-dropped pieces re-assigned to the nearest merged centroid. */
class Reassignment(
    val labels: List<Int?>,
    val pieces: Int,
    val sec: Double,
)

/**
 * TASK-1060.3: the pure core of the windowed diarization pass (TASK-1060.2
 * verdict): windows give segmentation only, core-region segments are cut
 * into short pieces, and ONE global clustering over every piece of the file
 * assigns the speakers. Reference behavior: eval/diarization_windowed.py
 * (`embed_pieces`, `absorb_small`).
 */
object PieceClustering {

    /** A final piece shorter than this joins the previous one. */
    private const val MIN_LEFTOVER_SEC = 1.0

    /** Pieces shorter than this are dropped (too short to embed reliably). */
    private const val MIN_PIECE_SEC = 0.5

    /** Fixed, so one input always yields one subsample and one labeling. */
    private const val SUBSAMPLE_SEED = 1060L

    fun window(
        startSample: Long,
        endSample: Long,
        isLast: Boolean,
        sampleRate: Int,
        params: WindowedDiarizationParams,
    ): WindowPlan {
        val half = params.overlapSec / 2
        return WindowPlan(
            startSample = startSample,
            endSample = endSample,
            coreLoSec = startSample.toDouble() / sampleRate + if (startSample > 0) half else 0.0,
            coreHiSec = endSample.toDouble() / sampleRate - if (isLast) 0.0 else half,
        )
    }

    /** The windows covering [totalSamples], each starting one overlap before the previous end. */
    fun planWindows(
        totalSamples: Long,
        sampleRate: Int,
        params: WindowedDiarizationParams,
    ): List<WindowPlan> {
        val windowSamples = windowSamples(sampleRate, params)
        val overlapSamples = overlapSamples(sampleRate, params)
        val plans = ArrayList<WindowPlan>()
        var start = 0L
        while (start < totalSamples) {
            val end = minOf(totalSamples, start + windowSamples)
            plans += window(start, end, isLast = end == totalSamples, sampleRate, params)
            start = end - overlapSamples
            if (end == totalSamples) break
        }
        return plans
    }

    fun windowSamples(sampleRate: Int, params: WindowedDiarizationParams): Int =
        (params.windowSec * sampleRate).toInt()

    /** The one overlap derivation the planner and the streaming driver share. */
    fun overlapSamples(sampleRate: Int, params: WindowedDiarizationParams): Int =
        (params.overlapSec * sampleRate).toInt()

    /**
     * Cuts a segment into pieces of [pieceSec] from its start; a final
     * leftover under 1 s joins the previous piece and pieces under 0.5 s
     * are dropped.
     */
    fun cutPieces(segment: TimeSpan, pieceSec: Double): List<TimeSpan> {
        val cuts = ArrayList<Double>()
        var t = segment.startSec
        while (t < segment.endSec) {
            cuts += t
            t = segment.startSec + cuts.size * pieceSec
        }
        cuts += segment.endSec
        if (cuts.size > 2 && cuts[cuts.size - 1] - cuts[cuts.size - 2] < MIN_LEFTOVER_SEC) {
            cuts.removeAt(cuts.size - 2)
        }
        return cuts.zipWithNext { a, b -> TimeSpan(a, b) }
            .filter { it.durationSec >= MIN_PIECE_SEC }
    }

    /**
     * Port of sherpa-onnx v2.0.2 FastClustering with a threshold
     * (fast-clustering.cc): row-normalize, cosine dissimilarity 1 - dot
     * clamped at 0, fastcluster's nearest-neighbor-chain COMPLETE linkage,
     * then cutree_cdist, which applies exactly the merges whose height is
     * STRICTLY below the threshold (it stops at the first `height >= cdist`).
     * O(n^2) time and one condensed float matrix of n(n-1)/2 entries.
     * TASK-1072: [checkCancelled] runs per matrix row and per chain merge,
     * so a cancel stops the linkage (the up-to-5000-piece final pass)
     * instead of waiting it out.
     *
     * @return a cluster label per row; only the partition is meaningful.
     */
    fun completeLinkage(
        embeddings: List<FloatArray>,
        threshold: Float,
        checkCancelled: (() -> Unit)? = null,
    ): IntArray {
        val n = embeddings.size
        if (n <= 1) return IntArray(n)
        val merges = nnChainComplete(
            n, condensedCosineDistances(n, embeddings.map(::normalized), checkCancelled), checkCancelled)
        // Complete linkage heights are monotone up the dendrogram, so the
        // merges below the threshold form closed subtrees and their union
        // is the cutree_cdist partition, whatever order the chain found them.
        return applyMerges(n, merges.filter { it.height < threshold.toDouble() })
    }

    /** The condensed cosine-distance matrix over normalized rows, i<j
     *  order (the index layout [nnChainComplete] consumes). Float distances
     *  (sherpa keeps doubles): halves the matrix; only a height within float
     *  rounding of a threshold could cut differently. */
    private fun condensedCosineDistances(
        n: Int,
        rows: List<FloatArray>,
        checkCancelled: (() -> Unit)? = null,
    ): FloatArray {
        val pairs = n.toLong() * (n - 1) / 2
        require(pairs <= Int.MAX_VALUE) { "too many pieces for one condensed matrix: $n" }
        val distances = FloatArray(pairs.toInt())
        var k = 0
        for (i in 0 until n) {
            checkCancelled?.invoke()
            for (j in i + 1 until n) {
                distances[k++] = (1.0 - dot(rows[i], rows[j])).coerceAtLeast(0.0).toFloat()
            }
        }
        return distances
    }

    /** Union-find application of [merges] over the n original rows. Every
     *  NN-chain merge joins two ACTIVE-SET representatives below n (the
     *  chain removes the lower index and the higher keeps representing the
     *  union), so a row-sized parent array is the whole structure; the
     *  returned labels are the representatives after applying [merges]. */
    private fun applyMerges(n: Int, merges: List<Merge>): IntArray {
        val parent = IntArray(n) { it }
        fun find(x: Int): Int {
            var r = x
            while (parent[r] != r) r = parent[r]
            var c = x
            while (parent[c] != r) c = parent[c].also { parent[c] = r }
            return r
        }
        for (merge in merges) {
            parent[find(merge.a)] = find(merge.b)
        }
        return IntArray(n) { find(it) }
    }

    private class Merge(val a: Int, val b: Int, val height: Double)

    /**
     * TASK-1084: the dendrogram cut at exactly [k] clusters. The same
     * hierarchy [completeLinkage] builds (NN-chain, complete linkage
     * farthest-pair), but the stopping rule is a declared speaker count
     * instead of a distance: apply the first n-k merges IN HEIGHT ORDER
     * (the chain emits them in chain order, so sort first - Fable review
     * 2026-12-01; the height-ordered prefix is exactly fastcluster's
     * cutree at k). Measured on the real files: fagioli k=2 yields the two
     * true voices (1387s at 0.90 purity + 1201s at 0.52), processo k=3 the
     * exact 3-voice reference, while the centroid-based count merge fused
     * everything into one blob - the height order is what keeps noise
     * fragments inside their natural branches and the voice boundary at
     * the top. k <= 1 labels every row as one cluster. More clusters than
     * rows degenerates to one cluster per row.
     */
    fun completeLinkageK(embeddings: List<FloatArray>, k: Int, checkCancelled: (() -> Unit)? = null): IntArray {
        val n = embeddings.size
        if (n <= 1 || k <= 1) return IntArray(n)
        val merges = nnChainComplete(
            n, condensedCosineDistances(n, embeddings.map(::normalized), checkCancelled), checkCancelled)
            .sortedBy { it.height }
            .take((n - k).coerceAtLeast(0))
        return applyMerges(n, merges)
    }

    /** fastcluster's NN_chain_core for METHOD_METR_COMPLETE, tie-breaks included. */
    private fun nnChainComplete(n: Int, d: FloatArray, checkCancelled: (() -> Unit)? = null): List<Merge> {
        fun index(i: Int, j: Int): Int =
            (n.toLong() * i - i.toLong() * (i + 1) / 2 + j - i - 1).toInt()
        val succ = IntArray(n + 1) { it + 1 }
        val pred = IntArray(n + 1) { it - 1 }
        var activeStart = 0
        fun remove(idx: Int) {
            if (idx == activeStart) {
                activeStart = succ[idx]
            } else {
                succ[pred[idx]] = succ[idx]
                pred[succ[idx]] = pred[idx]
            }
        }

        val chain = IntArray(n)
        var tip = 0
        val merges = ArrayList<Merge>(n - 1)
        repeat(n - 1) {
            checkCancelled?.invoke()
            var idx1: Int
            var idx2: Int
            var min: Float
            if (tip <= 3) {
                idx1 = activeStart
                chain[0] = idx1
                tip = 1
                idx2 = succ[idx1]
                min = d[index(idx1, idx2)]
                var i = succ[idx2]
                while (i < n) {
                    if (d[index(idx1, i)] < min) {
                        min = d[index(idx1, i)]
                        idx2 = i
                    }
                    i = succ[i]
                }
            } else {
                tip -= 3
                idx1 = chain[tip - 1]
                idx2 = chain[tip]
                min = if (idx1 < idx2) d[index(idx1, idx2)] else d[index(idx2, idx1)]
            }
            do {
                chain[tip] = idx2
                var i = activeStart
                while (i < idx2) {
                    if (d[index(i, idx2)] < min) {
                        min = d[index(i, idx2)]
                        idx1 = i
                    }
                    i = succ[i]
                }
                i = succ[idx2]
                while (i < n) {
                    if (d[index(idx2, i)] < min) {
                        min = d[index(idx2, i)]
                        idx1 = i
                    }
                    i = succ[i]
                }
                idx2 = idx1
                idx1 = chain[tip++]
            } while (idx2 != chain[tip - 2])

            merges += Merge(idx1, idx2, min.toDouble())
            val lo = minOf(idx1, idx2)
            val hi = maxOf(idx1, idx2)
            remove(lo)
            var i = activeStart
            while (i < lo) {
                val target = index(i, hi)
                d[target] = maxOf(d[target], d[index(i, lo)])
                i = succ[i]
            }
            while (i < hi) {
                val target = index(i, hi)
                d[target] = maxOf(d[target], d[index(lo, i)])
                i = succ[i]
            }
            i = succ[hi]
            while (i < n) {
                val target = index(hi, i)
                d[target] = maxOf(d[target], d[index(lo, i)])
                i = succ[i]
            }
        }
        return merges
    }

    /**
     * Per-cluster embedding sums over the non-null labels. The null skip is
     * load-bearing and lives here once: a null label counts toward no
     * cluster, in absorption, the stage-two merge and reassignment alike.
     */
    private fun sumByLabel(labels: List<Int?>, pieces: List<Piece>): HashMap<Int, FloatArray> {
        val sums = HashMap<Int, FloatArray>()
        labels.forEachIndexed { i, label ->
            if (label == null) return@forEachIndexed
            val sum = sums.getOrPut(label) { FloatArray(pieces[i].embedding.size) }
            val e = pieces[i].embedding
            for (k in sum.indices) sum[k] += e[k]
        }
        return sums
    }

    /**
     * TASK-1061 absorption, gated by TASK-1060.7: a cluster whose total
     * piece time is under [floorSec] joins the large cluster whose
     * normalized centroid is closest by cosine to its own, but only within
     * [maxDistance]; otherwise its pieces get no speaker HERE (an unlabeled
     * cue is honest, a wrong speaker is not), and after the stage-two merge
     * [reassignDropped] may give them the nearest merged centroid. When no
     * cluster reaches the floor, every label is kept. A null label stays
     * null and counts toward no cluster.
     */
    fun absorbSmall(labels: List<Int?>, pieces: List<Piece>, floorSec: Double, maxDistance: Double): Absorption {
        val sums = sumByLabel(labels, pieces)
        val talk = LinkedHashMap<Int, Double>()
        labels.forEachIndexed { i, label ->
            if (label == null) return@forEachIndexed
            talk[label] = (talk[label] ?: 0.0) + pieces[i].span.durationSec
        }
        val big = talk.filterValues { it >= floorSec }.keys.toList()
        if (big.isEmpty()) return Absorption(labels, 0, 0.0, 0, 0.0)
        val centroids = big.map { normalized(sums.getValue(it)) }
        val target = HashMap<Int, Int?>()
        var absorbedSec = 0.0
        var droppedSec = 0.0
        for ((label, sec) in talk) {
            if (sec >= floorSec) continue
            val nearest = nearestWithinGate(centroids, normalized(sums.getValue(label)), maxDistance)
            target[label] = nearest?.let(big::get)
            if (nearest != null) absorbedSec += sec else droppedSec += sec
        }
        val absorbed = target.values.count { it != null }
        return Absorption(
            labels = labels.map { if (it != null && it in target) target[it] else it },
            absorbedClusters = absorbed,
            absorbedSec = absorbedSec,
            droppedClusters = target.size - absorbed,
            droppedSec = droppedSec,
        )
    }

    /**
     * TASK-1060.8 stage two, Fable-reviewed 2026-11-30: greedily merge the
     * two kept clusters whose normalized centroids are closest while that
     * cosine distance stays within the gate; the smaller-talking side
     * relabels into the larger (tie: the lower raw label, deterministic).
     * Candidates are distinct non-null labels only, so a null label
     * (subsample fallback or absorb-dropped) is never a candidate and never
     * revived; the pass relabels and never splits. Merging happens AFTER
     * absorption, the exact order the desktop bench measured. A merged
     * cluster is at or above the absorb floor whenever absorption ran its
     * normal path; when NO cluster reaches the floor (absorbSmall keeps
     * every label), stage two can merge sub-floor clusters. The pass
     * relabels and never splits, and a null label is never a candidate, so
     * a dropped cluster cannot be re-inflated.
     */
    fun mergeStageTwo(
        labels: List<Int?>,
        pieces: List<Piece>,
        maxDistance: Double,
        antiCollapseMaxDistance: Double = maxDistance,
    ): Stage2Merge {
        val sums = sumByLabel(labels, pieces)
        val talk = LinkedHashMap<Int, Double>()
        labels.forEachIndexed { i, label ->
            if (label == null) return@forEachIndexed
            talk[label] = (talk[label] ?: 0.0) + pieces[i].span.durationSec
        }
        val out = labels.toMutableList()
        val detail = ArrayList<String>()
        // Centroids and pairwise distances update incrementally: each merge
        // touches only the surviving cluster's centroid and its distances,
        // so a fragment-heavy file pays O(k) per merge instead of a full
        // k-by-k rescan (code-review 2026-11-30).
        val cents = sums.mapValues { (_, sum) -> normalized(sum) }.toMutableMap()
        val dists = HashMap<Long, Double>()
        fun key(a: Int, b: Int) = if (a < b) a.toLong().shl(32) or b.toLong() else b.toLong().shl(32) or a.toLong()
        fun refresh(a: Int) {
            for (b in talk.keys) if (b != a) {
                dists[key(a, b)] = 1.0 - dot(cents.getValue(a), cents.getValue(b))
            }
        }
        for (a in talk.keys) refresh(a)
        while (talk.size > 1) {
            var best = 2.0
            var bestA = -1
            var bestB = -1
            val ids = talk.keys.toList()
            for (i in ids.indices) for (j in i + 1 until ids.size) {
                val d = dists.getValue(key(ids[i], ids[j]))
                if (d < best) {
                    best = d
                    bestA = ids[i]
                    bestB = ids[j]
                }
            }
            if (bestA < 0) break
            // TASK-1060.8 anti-collapse guard: a merge that would leave ONE
            // speaker for the whole recording faces the tighter gate (the
            // device evidence: the cross-voice 0.242 was exactly the 2->1
            // step that fused the interview).
            val effective = if (talk.size == 2) minOf(maxDistance, antiCollapseMaxDistance) else maxDistance
            if (best > effective) break
            val (keep, gone) =
                if (talk.getValue(bestA) > talk.getValue(bestB) ||
                    (talk.getValue(bestA) == talk.getValue(bestB) && bestA < bestB)
                ) bestA to bestB else bestB to bestA
            val sumKeep = sums.getValue(keep)
            val sumGone = sums.getValue(gone)
            for (k in sumKeep.indices) sumKeep[k] += sumGone[k]
            talk[keep] = talk.getValue(keep) + talk.getValue(gone)
            talk.remove(gone)
            sums.remove(gone)
            cents[keep] = normalized(sums.getValue(keep))
            cents.remove(gone)
            dists.entries.removeAll { entry ->
                val lo = entry.key.toInt()
                val hi = (entry.key shr 32).toInt()
                lo == gone || hi == gone
            }
            refresh(keep)
            for (i in out.indices) if (out[i] == gone) out[i] = keep
            detail.add("$gone->$keep d=${(best * 1000).toInt() / 1000.0} talk=${talk.getValue(keep).toInt()}s")
        }
        return Stage2Merge(out, detail)
    }

    /**
     * TASK-1085: re-assign absorb-dropped pieces (original cluster label
     * non-null in [original], label null in [labels] after absorption and
     * the stage-two merge) to the nearest merged-cluster centroid with NO
     * distance cap: the measured variant (eval/stage2_full_coverage.py,
     * cap 0.3/0.4/none within noise). The desktop gate drops little, the
     * app's stricter gate drops more: this restores that labeled time.
     * Subsample-fallback nulls ([original] entry null) are NEVER touched:
     * the TASK-1060.9 gate protects a voice the subsample missed, and
     * overriding it could put a whole missed voice on a wrong speaker.
     * These pieces are the hardest audio (crosstalk), accepted knowingly:
     * agreement moved 0.770 -> 0.767 within noise while coverage rose.
     */
    fun reassignDropped(labels: List<Int?>, pieces: List<Piece>, original: List<Int?>): Reassignment {
        val sums = sumByLabel(labels, pieces)
        if (sums.isEmpty()) return Reassignment(labels, 0, 0.0)
        val cents = sums.mapValues { (_, sum) -> normalized(sum) }
        val out = labels.toMutableList()
        var count = 0
        var sec = 0.0
        labels.forEachIndexed { i, label ->
            if (label != null || original[i] == null) return@forEachIndexed
            val e = pieces[i].embedding
            var best: Int? = null
            var bd = -2.0
            for ((k, c) in cents) {
                val d = dot(e, c)
                if (d > bd) {
                    bd = d
                    best = k
                }
            }
            out[i] = best
            count++
            sec += pieces[i].span.durationSec
        }
        return Reassignment(out, count, sec)
    }

    /**
     * Pieces plus their cluster labels as [DiarizedSegment]s in time order:
     * consecutive same-speaker pieces that touch merge back into one span,
     * ids are dense in first-appearance order, confidence is unavailable.
     */
    fun assemble(pieces: List<Piece>, labels: IntArray): List<DiarizedSegment> =
        SpeakerLabeler.denseSegments(assembleRaw(pieces, labels))

    /** [assemble] before the dense renumbering: speakers keep their cluster labels. */
    private fun assembleRaw(pieces: List<Piece>, labels: IntArray): List<DiarizedSegment> {
        // Spans stay Double until emitted: a Float-rounded end compared with
        // the next piece's exact start would split touching pieces of one turn.
        class Open(val speaker: Int, val startSec: Double, var endSec: Double)
        val segments = ArrayList<Open>()
        // Per speaker, so an overlapping piece of another speaker (overlapped
        // speech) does not break the first speaker's contiguous turn.
        val openBySpeaker = HashMap<Int, Open>()
        for (i in pieces.indices.sortedBy { pieces[it].span.startSec }) {
            val span = pieces[i].span
            val open = openBySpeaker[labels[i]]
            if (open != null && span.startSec <= open.endSec) {
                open.endSec = maxOf(open.endSec, span.endSec)
            } else {
                Open(labels[i], span.startSec, span.endSec).also {
                    segments += it
                    openBySpeaker[labels[i]] = it
                }
            }
        }
        return segments.map { DiarizedSegment(it.startSec.toFloat(), it.endSec.toFloat(), it.speaker, null) }
    }

    /**
     * Halves the piece count until it fits [maxPieces] by merging each
     * piece with the next when both are touching cuts of the same segment
     * (the embedding becomes the normalized sum). Touching spans alone are
     * not enough: sherpa's frame-quantized segments abut exactly at a speaker
     * change, and overlapped speech can leave one segment's cut touching
     * another's, so merging on the span would average two voices. A turn that
     * crosses a window's core boundary is two segments (one per window) and
     * stays two pieces there: at most one extra piece per window boundary, a
     * few dozen on a multi-hour file against a cap in the thousands. Returns
     * the input when it already fits or when no mergeable pair is left.
     */
    fun coarsen(pieces: List<Piece>, maxPieces: Int): List<Piece> {
        var current = pieces
        while (current.size > maxPieces) {
            val next = ArrayList<Piece>(current.size / 2 + 1)
            var i = 0
            while (i < current.size) {
                val a = current[i]
                val b = current.getOrNull(i + 1)
                if (b != null && b.segment == a.segment && b.span.startSec == a.span.endSec) {
                    val sum = FloatArray(a.embedding.size) { a.embedding[it] + b.embedding[it] }
                    next += Piece(TimeSpan(a.span.startSec, b.span.endSec), normalized(sum), a.segment)
                    i += 2
                } else {
                    next += a
                    i += 1
                }
            }
            if (next.size == current.size) break
            current = next
        }
        return current
    }

    /**
     * [completeLinkage] over at most [maxPieces] rows. Past the cap, which
     * only happens when [coarsen] cannot reach it (clipped segments
     * outnumber [maxPieces]: at the 5000 cap, a speaker change about every
     * 2.9 s for 4 h), a seeded random subsample of exactly [maxPieces] rows
     * is clustered (an evenly spaced one phase-locks to alternating turns
     * and can miss a voice entirely). Every unsampled row takes the sampled
     * cluster whose normalized centroid is nearest by cosine, but only
     * within [maxDistance] (the absorption gate, the one measured bound);
     * otherwise it stays unlabeled, like a dropped piece in [absorbSmall]:
     * a voice the subsample missed gets no speaker rather than a wrong one.
     *
     * Past twice [maxPieces] nothing is clustered and every row is
     * unlabeled. eval/diarization_windowed.py score-subsample (TASK-1060.9;
     * VoxPopuli composites, 5 seeds, threshold 0.8, gate 0.45, 30 s floor,
     * 10-min windows) measured a half subsample at agreement 0.992 to 0.997
     * against 0.995 to 0.997 for full linkage with 0 merges on every seed and
     * file, and a quarter subsample merging 1 to 2 speakers per file on some
     * seeds (agreement down to 0.85 to 0.89). That measurement is the
     * fallback's only validation.
     *
     * Reachability: [WindowedDiarizationParams.forRetentionBudget] gives
     * sqrt(budget / 4) clamped to 500..5000, so 5000 on a 256 MB heap, 4096
     * on 128 MB and 3135 on the fail-open budget (600 s x 64 KiB); the 500
     * floor needs a budget near 1 MB. [link] is the clustering, a seam so a
     * test can observe the rows it receives. It is AUTO-MODE-ONLY: a set
     * [speakerCountHint] bypasses the seam and cuts the dendrogram at k
     * directly (see the parameter doc), so an injected [link] observes
     * nothing on the hint path. TASK-1072: [checkCancelled] reaches the
     * linkage loops and the subsample fallback's per-row gate.
     */
    internal fun clusterBounded(
        embeddings: List<FloatArray>,
        threshold: Float,
        maxPieces: Int,
        maxDistance: Double,
        /** TASK-1084: > 0 replaces the threshold cut with the dendrogram
         *  cut at exactly this many clusters (the sample's cut, on the
         *  subsample path). Before [link] so trailing-lambda call sites
         *  keep binding to the seam. */
        speakerCountHint: Int = 0,
        /** TASK-1072: bounds a cancel to inside the clustering, not the whole pass. */
        checkCancelled: (() -> Unit)? = null,
        link: (List<FloatArray>, Float, () -> Unit) -> IntArray =
            { rows, t, check -> completeLinkage(rows, t, check) },
    ): BoundedClusters {
        val n = embeddings.size
        val check: () -> Unit = checkCancelled ?: {}
        // TASK-1084: the hint replaces the stopping rule, not the linkage.
        fun cut(rows: List<FloatArray>): IntArray =
            if (speakerCountHint > 0) completeLinkageK(rows, speakerCountHint, check) else link(rows, threshold, check)
        if (n <= maxPieces) return cut(embeddings).let { BoundedClusters(it.toList(), distinctCount(it)) }
        if (n > 2L * maxPieces) return BoundedClusters(List(n) { null }, 0, refused = true)
        val random = java.util.Random(SUBSAMPLE_SEED)
        val order = IntArray(n) { it }
        for (i in 0 until maxPieces) {
            val j = i + random.nextInt(n - i)
            order[i] = order[j].also { order[j] = order[i] }
        }
        val sampled = order.copyOf(maxPieces).apply { sort() }
        val sampleLabels = cut(sampled.map { embeddings[it] })
        val sums = LinkedHashMap<Int, FloatArray>()
        sampled.forEachIndexed { j, row ->
            val sum = sums.getOrPut(sampleLabels[j]) { FloatArray(embeddings[row].size) }
            for (k in sum.indices) sum[k] += embeddings[row][k]
        }
        val clusterIds = sums.keys.toIntArray()
        val centroids = sums.values.map(::normalized)
        val labels = arrayOfNulls<Int>(n)
        sampled.forEachIndexed { j, row -> labels[row] = sampleLabels[j] }
        val row = FloatArray(embeddings[0].size)
        for (i in 0 until n) {
            check()
            if (labels[i] != null) continue
            normalizeInto(embeddings[i], row)
            nearestWithinGate(centroids, row, maxDistance)?.let { labels[i] = clusterIds[it] }
        }
        return BoundedClusters(labels.asList(), sums.size)
    }

    /**
     * The index of the [centroids] entry most cosine-similar to [row] (both
     * normalized), or null when it lies farther than [maxDistance]: the one
     * gate [absorbSmall] and the subsample fallback share.
     */
    private fun nearestWithinGate(centroids: List<FloatArray>, row: FloatArray, maxDistance: Double): Int? {
        var best = -1
        var bestSimilarity = Double.NEGATIVE_INFINITY
        for (i in centroids.indices) {
            val similarity = dot(centroids[i], row)
            if (similarity > bestSimilarity) {
                best = i
                bestSimilarity = similarity
            }
        }
        // Non-finite embeddings are filtered where they are produced
        // (WindowedDiarizer.isUsable), so a NaN here is a broken invariant.
        check(bestSimilarity.isFinite()) { "no finite similarity among ${centroids.size} centroids" }
        return best.takeIf { 1.0 - bestSimilarity <= maxDistance }
    }

    /**
     * Global clustering, absorption and assembly over every piece of the
     * file, plus each final speaker's centroid keyed by its dense id. A
     * dropped piece (see [absorbSmall]) reassigns to the nearest merged
     * centroid from [reassignDropped] and carries that speaker; only
     * subsample-fallback pieces stay unlabeled and join
     * [WindowedDiarization.unlabeledSpans].
     *
     * The absorption floor is derived from ALL coarsened talk, while
     * [absorbSmall] measures each cluster's LABELED talk only: when the
     * subsample fallback leaves rows unlabeled, the floor still scales with
     * the file. That mirrors eval/diarization_windowed.py score-subsample,
     * the measurement behind the fallback, so the shipped floor is the one
     * that was scored.
     *
     * TASK-1072: [checkCancelled] runs between the stages and inside the
     * clustering loops, so a cancel stops the global pass instead of
     * waiting out the linkage over every piece.
     */
    fun diarize(
        pieces: List<Piece>,
        params: WindowedDiarizationParams,
        checkCancelled: (() -> Unit)? = null,
    ): WindowedDiarization {
        val check: () -> Unit = checkCancelled ?: {}
        check()
        val bounded = coarsen(pieces, params.maxPieces)
        check()
        val hint = params.speakerCountHint
        val clusters = clusterBounded(
            bounded.map { it.embedding }, params.threshold, params.maxPieces, params.absorbMaxDistance,
            speakerCountHint = hint, checkCancelled = check)
        check()
        // TASK-1084: with a declared count the DENDROGRAM CUT is the
        // labeling (exactly k clusters, height-ordered merges), then
        // absorption runs WITH the floor as the orphan mitigation (a 1 s
        // noise branch that stole a cut gets absorbed; the measured declared
        // voices at 111 s and 68 s survive the 30 s floor). Stage-2 and
        // reassignment are SKIPPED under the hint (the anti-collapse guard
        // protects only the automatic mode; the cut is explicit user will).
        // The centroid-based count merge this replaces fused every voice
        // into one blob on the real files (TASK-1084 #7).
        val absorption = absorbSmall(
            clusters.labels, bounded,
            floorSec = params.absorbFloorFor(bounded.sumOf { it.span.durationSec }),
            maxDistance = params.absorbMaxDistance)
        // TASK-1060.8 stage two + TASK-1085 reassignment, in the measured
        // order (absorb, then merge, then reassign): the bench numbers stand
        // only for this sequence. Same-voice fragment clusters merge by
        // centroid distance; absorb-dropped pieces then rejoin the nearest
        // merged centroid, while subsample-fallback nulls stay unlabeled.
        val stage2 = if (hint > 0) {
            Stage2Merge(absorption.labels, emptyList())
        } else {
            mergeStageTwo(
                absorption.labels, bounded,
                maxDistance = params.stage2MaxDistance,
                antiCollapseMaxDistance = params.antiCollapseMaxDistance)
        }
        val reassigned = if (hint > 0) {
            Reassignment(stage2.labels, 0, 0.0)
        } else {
            reassignDropped(stage2.labels, bounded, clusters.labels)
        }
        check()
        val kept = ArrayList<Piece>(bounded.size)
        val keptLabels = ArrayList<Int>(bounded.size)
        val unlabeled = ArrayList<TimeSpan>()
        var unlabeledUnsampled = 0
        var unlabeledUnsampledSec = 0.0
        bounded.forEachIndexed { i, piece ->
            val label = reassigned.labels[i]
            if (label != null) {
                kept += piece
                keptLabels += label
            } else {
                unlabeled += piece.span
            }
            if (clusters.labels[i] == null) {
                unlabeledUnsampled++
                unlabeledUnsampledSec += piece.span.durationSec
            }
        }
        val labels = keptLabels.toIntArray()
        val raw = assembleRaw(kept, labels)
        // denseSegments owns the numbering; the centroid keys read its
        // raw->dense map instead of re-deriving it inline.
        val dense = SpeakerLabeler.denseSegments(raw)
        val denseIdByRaw = raw.map { it.speaker }.zip(dense.map { it.speaker }).toMap()
        val sums = HashMap<Int, FloatArray>()
        kept.forEachIndexed { i, piece ->
            val sum = sums.getOrPut(denseIdByRaw.getValue(labels[i])) { FloatArray(piece.embedding.size) }
            for (k in sum.indices) sum[k] += piece.embedding[k]
        }
        return WindowedDiarization(
            dense,
            sums.mapValues { (_, sum) -> normalized(sum) },
            WindowedDiarizationStats(
                piecesIn = pieces.size,
                piecesAfterCoarsen = bounded.size,
                rawClusters = clusters.linkageClusters,
                absorbedClusters = absorption.absorbedClusters,
                absorbedSec = absorption.absorbedSec,
                droppedClusters = absorption.droppedClusters,
                droppedSec = absorption.droppedSec,
                unlabeledUnsampled = unlabeledUnsampled,
                unlabeledUnsampledSec = unlabeledUnsampledSec,
                subsampleRefused = clusters.refused,
                maxPieces = params.maxPieces,
                stage2Merges = stage2.merges,
                stage2Detail = stage2.detail,
                reassignedPieces = reassigned.pieces,
                reassignedSec = reassigned.sec,
            ),
            mergedSpans(unlabeled),
        )
    }

    /** [spans] in time order with touching or overlapping ones merged. */
    internal fun mergedSpans(spans: List<TimeSpan>): List<TimeSpan> {
        val merged = ArrayList<TimeSpan>()
        for (span in spans.sortedBy { it.startSec }) {
            val last = merged.lastOrNull()
            if (last != null && span.startSec <= last.endSec) {
                merged[merged.size - 1] = TimeSpan(last.startSec, maxOf(last.endSec, span.endSec))
            } else {
                merged += span
            }
        }
        return merged
    }

    private fun distinctCount(labels: IntArray): Int {
        val sorted = labels.sortedArray()
        return sorted.indices.count { it == 0 || sorted[it] != sorted[it - 1] }
    }

    fun normalized(vector: FloatArray): FloatArray = FloatArray(vector.size).also { normalizeInto(vector, it) }

    private fun normalizeInto(vector: FloatArray, out: FloatArray) {
        val norm = sqrt(dot(vector, vector)).toFloat() + 1e-9f
        for (i in vector.indices) out[i] = vector[i] / norm
    }

    private fun dot(a: FloatArray, b: FloatArray): Double {
        var sum = 0f
        for (i in a.indices) sum += a[i] * b[i]
        return sum.toDouble()
    }
}
