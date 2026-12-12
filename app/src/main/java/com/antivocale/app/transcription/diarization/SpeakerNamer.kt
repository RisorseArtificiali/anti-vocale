package com.antivocale.app.transcription.diarization

/**
 * TASK-670 (GH #83): the identification layer above diarization. Each
 * diarized cluster's audio is embedded and compared against the enrolled
 * voiceprints by cosine similarity; only a similarity at or above
 * [MATCH_THRESHOLD] that ALSO beats the runner-up by [MATCH_MARGIN]
 * (when a runner-up exists) earns the person's name, everything else
 * keeps the generic SPEAKER N label. The feature never invents a name:
 * an unrecognized voice, a dimension mismatch, a failed extraction, or
 * an ambiguous near-tie all fall through to the generic label.
 */
object SpeakerNamer {

    /**
     * TASK-670/TASK-1070: the absolute gate a candidate must reach
     * (inclusive) before the margin rule applies. MEASURED for centroid
     * queries (TASK-1070, the windowed arm): unenrolled voices top out
     * at 0.38 while same-speaker centroid queries start at 0.52 (median
     * 0.75), so 0.60 rejects every stranger the probe measured with
     * headroom; the numbers live in eval/naming-threshold-probe-results.md
     * (tracked summary; the full per-pair JSON stays local under the
     * gitignored eval/diarization-spike/). For nameClusters' single
     * 30 s-embedding query the value remains the sherpa
     * speaker-verification mid default (that cell was not measured);
     * the gate only rejects, the close-voice decision between enrolled
     * people is [MATCH_MARGIN]'s.
     */
    const val MATCH_THRESHOLD = 0.60f

    /**
     * TASK-1070: the best candidate must lead the runner-up (the
     * second-best COMPARABLE identity, whether or not that one reaches
     * [MATCH_THRESHOLD]: an enrolled neighbor scoring just under the
     * gate is exactly the ambiguity this rule refuses) by at least this
     * much (inclusive) before a cluster earns a name. Measured on the
     * same probe: close same-recording voices overlap the absolute gate
     * entirely (other-speaker prints score up to 0.88 against a
     * centroid, and cross prints OUTSCORED the true print by up to
     * +0.086), so the accept/reject discrimination between enrolled
     * people rides this margin, not the threshold. 0.09 covers every
     * inversion the probe measured; a true pair whose prints sit closer
     * than that names nothing (the house rule: a wrong name is worse
     * than no name). One-recording calibration: recalibrate from a
     * second labeled recording before trusting the constant's edge.
     * As with [MATCH_THRESHOLD], the nameClusters query statistic (a
     * 30 s-concatenation embedding) was NOT measured: the probe's
     * nearest control (24 s enrollment) saw true margins down to
     * +0.058, below this gate, so the whole-file arm may name less
     * than it did before TASK-1070; the margin can only reject, never
     * rename, so that lost-naming cost is the house rule's accepted
     * trade until that cell is calibrated (the results doc's Limits
     * records it). No effect with a single enrolled identity (no
     * runner-up exists).
     */
    const val MATCH_MARGIN = 0.09f

    /** Review R1: the embedded-audio ceiling per cluster (the enrollment
     *  bound: more adds nothing and a dominant speaker would OOM the run). */
    const val MAX_EMBEDDED_CLUSTER_SECONDS = 30f

    /**
     * Minimum total speech a cluster must carry before it is worth
     * embedding: under this the voiceprint would be noise, so the cluster
     * keeps its generic label.
     */
    const val MIN_CLUSTER_SECONDS = 1f

    /**
     * Cosine similarity of two embeddings. Null (not a number to compare)
     * on a dimension mismatch or a zero-norm vector: both mean "no honest
     * comparison possible", which the callers treat as no match.
     */
    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float? {
        if (a.size != b.size) return null
        var dot = 0f
        var normA = 0f
        var normB = 0f
        for (i in a.indices) {
            dot += a[i] * b[i]
            normA += a[i] * a[i]
            normB += b[i] * b[i]
        }
        if (normA == 0f || normB == 0f) return null
        val similarity = dot / (kotlin.math.sqrt(normA) * kotlin.math.sqrt(normB))
        // A rounding overshoot past 1 or below -1 would rank impossibly.
        return similarity.coerceIn(-1f, 1f)
    }

    /**
     * The best enrolled identity at or above [threshold] (inclusive)
     * leading the runner-up by at least [margin] (inclusive), or null.
     * The runner-up is the second-best COMPARABLE identity even when it
     * scores below the gate: an enrolled neighbor that close is exactly
     * the ambiguity this rule refuses to guess on. An exact tie or a
     * near-tie within the margin names nothing: two prints the query
     * cannot tell apart are the wrong-name case the house rule forbids.
     * With a single comparable identity there is no runner-up and the
     * gate alone decides.
     */
    fun bestMatch(
        query: FloatArray,
        identities: List<SpeakerIdentity>,
        threshold: Float = MATCH_THRESHOLD,
        margin: Float = MATCH_MARGIN,
    ): SpeakerIdentity? {
        var best: SpeakerIdentity? = null
        var bestSimilarity = Float.NEGATIVE_INFINITY
        var secondSimilarity = Float.NEGATIVE_INFINITY
        for (identity in identities) {
            val similarity = cosineSimilarity(query, identity.embedding) ?: continue
            if (similarity > bestSimilarity) {
                secondSimilarity = bestSimilarity
                bestSimilarity = similarity
                best = identity
            } else if (similarity > secondSimilarity) {
                secondSimilarity = similarity
            }
        }
        // The boundary stays inclusive (a similarity exactly AT the
        // threshold still passes), matching the pre-margin semantics.
        if (best == null || bestSimilarity < threshold) return null
        if (secondSimilarity > Float.NEGATIVE_INFINITY &&
            bestSimilarity - secondSimilarity < margin
        ) return null
        return best
    }

    /**
     * Names each diarized cluster: the cluster's segments are sliced out of
     * the merged sample timeline, concatenated, embedded through [embed],
     * and matched. Pure aside from the [embed] call, so tests drive it with
     * a fake embedder.
     *
     * @param segments dense diarized segments (the SpeakerDiarizer output)
     * @param samples the same merged contiguous waveform the diarizer ran on
     * @param embed one buffer -> one embedding (the SpeakerEmbeddings session)
     * @return dense cluster id -> enrolled name, only the matched clusters
     */
    fun nameClusters(
        segments: List<DiarizedSegment>,
        samples: FloatArray,
        sampleRate: Int,
        identities: List<SpeakerIdentity>,
        embed: (FloatArray, Int) -> FloatArray,
        threshold: Float = MATCH_THRESHOLD,
    ): Map<Int, String> {
        if (identities.isEmpty() || segments.isEmpty() || samples.isEmpty()) return emptyMap()
        val names = HashMap<Int, String>()
        for ((cluster, clusterSegments) in nameableClusters(segments)) {
            // Review R1: a dominant speaker's whole-cluster concat would
            // allocate a third full-file-sized copy (a 2h single-speaker
            // file OOMs a run that completed with generic labels). The
            // enrollment bound is the evidence more than ~30s adds nothing:
            // cap the embedded audio at the same ceiling, taking the FIRST
            // capped seconds of the cluster's speech.
            val buffer = concatSlices(clusterSegments, samples, sampleRate,
                maxSeconds = MAX_EMBEDDED_CLUSTER_SECONDS)
            if (buffer.isEmpty()) continue
            // An extraction failure on ONE cluster must not name it nor
            // break the others: runCatching per cluster, generic fallback.
            val embedding = runCatching { embed(buffer, sampleRate) }.getOrNull() ?: continue
            val match = bestMatch(embedding, identities, threshold)
            if (match != null) names[cluster] = match.name
        }
        return names
    }

    /**
     * TASK-1060.4: [nameClusters] for the windowed pass, which holds no
     * whole-file samples to re-embed: each cluster carries its own
     * voiceprint (the normalized sum of its piece embeddings, over ALL of
     * its speech rather than the first [MAX_EMBEDDED_CLUSTER_SECONDS]).
     * The speech floor is the same; the match statistic differs (see
     * [MATCH_THRESHOLD] and [MATCH_MARGIN] for the calibration story and
     * what each constant was measured on). A cluster without a centroid
     * keeps its generic label.
     */
    fun nameCentroids(
        segments: List<DiarizedSegment>,
        centroids: Map<Int, FloatArray>,
        identities: List<SpeakerIdentity>,
        threshold: Float = MATCH_THRESHOLD,
    ): Map<Int, String> {
        if (identities.isEmpty()) return emptyMap()
        return nameableClusters(segments).keys.mapNotNull { cluster ->
            centroids[cluster]?.let { bestMatch(it, identities, threshold) }
                ?.let { cluster to it.name }
        }.toMap()
    }

    /** The clusters carrying at least [MIN_CLUSTER_SECONDS] of speech, with their segments. */
    private fun nameableClusters(segments: List<DiarizedSegment>): Map<Int, List<DiarizedSegment>> =
        segments.groupBy { it.speaker }.filterValues { clusterSegments ->
            clusterSegments.sumOf { (it.endSec - it.startSec).toDouble() } >= MIN_CLUSTER_SECONDS
        }

    /** Concatenates each segment's sample slice, clamped to the buffer's real extent. */
    private fun concatSlices(
        segments: List<DiarizedSegment>,
        samples: FloatArray,
        sampleRate: Int,
        maxSeconds: Float,
    ): FloatArray {
        val maxSamples = (maxSeconds * sampleRate).toInt()
        var total = 0
        val ranges = ArrayList<Pair<Int, Int>>(segments.size)
        for (segment in segments) {
            if (total >= maxSamples) break
            val from = (segment.startSec * sampleRate).toInt().coerceIn(0, samples.size)
            val to = (segment.endSec * sampleRate).toInt().coerceIn(from, samples.size)
            if (to > from) {
                ranges.add(from to to)
                total += to - from
            }
        }
        if (total == 0) return FloatArray(0)
        // Review R1: the merged buffer is capped at the embedded ceiling;
        // the tail of the last range over the cap is dropped.
        val cappedTotal = total.coerceAtMost(maxSamples)
        val merged = FloatArray(cappedTotal)
        var offset = 0
        for ((from, to) in ranges) {
            if (offset >= cappedTotal) break
            val length = (to - from).coerceAtMost(cappedTotal - offset)
            System.arraycopy(samples, from, merged, offset, length)
            offset += length
        }
        return merged
    }
}
