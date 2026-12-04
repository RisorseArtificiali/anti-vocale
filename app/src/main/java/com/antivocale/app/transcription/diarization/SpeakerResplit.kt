package com.antivocale.app.transcription.diarization

import com.antivocale.app.transcription.TimedSegment
import com.antivocale.app.transcription.TimedToken
import com.antivocale.app.transcription.TimedWord
import com.antivocale.app.transcription.TimedWords
import kotlin.math.abs

/**
 * TASK-678 (GH #83): a cue that straddles two speakers never ships as one
 * voice. This pass re-splits such cues with a tiered, honesty-first chain:
 *
 * 1. [Tier.WORD_BOUNDARY] the cue carries measured word boundaries: live
 *    token timestamps, or the persisted measured [TimedSegment.words] of a
 *    RESUMED cue (tokens are never serialized, TASK-1115); the split lands
 *    at the WORD nearest the speaker boundary (words are timed by
 *    [com.antivocale.app.transcription.TimedWords], the one token-to-word
 *    derivation the cues serializer's plain path shares);
 * 2. [Tier.SILENCE_GAP] no measured words (absent, estimated, or
 *    count-mismatched against the text): words are timed proportionally
 *    across the cue and the split lands at the word nearest the boundary;
 * 3. [Tier.MIXED_LABEL] no split is possible (a single word, a half too
 *    short, the token words and the cue text disagree, or both halves
 *    re-vote to one voice so the split would separate nothing): the cue
 *    stays whole and is marked [TimedSegment.mixedSpeakers] so no surface
 *    attributes it to one voice.
 *
 * Word conservation is BY CONSTRUCTION in tiers 1 and 2: both halves are cut
 * from the SAME whitespace word list as the original text, so a re-split can
 * never drop or duplicate a word (the TASK-598 per-cue lineage's invariant).
 * A wrong split is worse than an honest mixed cue: when the token grouping
 * and the cue text disagree, the chain degrades instead of splitting blind.
 */
object SpeakerResplit {

    /** Which tier produced a cue's outcome; null when no action was needed. */
    enum class Tier { WORD_BOUNDARY, SILENCE_GAP, MIXED_LABEL }

    data class Outcome(
        /** The cue(s) replacing the input cue, in time order. */
        val cues: List<TimedSegment>,
        /** The tier that acted, null when the cue was not straddling. */
        val tier: Tier?,
    )

    /**
     * A second voice must hold this much of the cue in ONE CONTIGUOUS
     * overlap before the cue counts as straddling (short overlaps are
     * diarization jitter, one speaker's cue). The gate measures the same
     * quantity the boundary is chosen from, the longest single overlap:
     * fragmented sub-floor blips never stack into a straddle (TASK-1117).
     */
    private const val MIN_SECOND_VOICE_MS = 300L

    /** Both halves of a split must keep at least this duration. */
    private const val MIN_HALF_MS = 400L

    fun resplit(
        cue: TimedSegment,
        cueTokens: List<TimedToken>,
        segments: List<DiarizedSegment>,
        /** TASK-678: the labeler's id for a cue this pass leaves unsplit. */
        fallbackSpeaker: Int? = null,
        /**
         * TASK-1060.9: the windowed pass's unlabeled speech. The straddle
         * test and the split point read speakers only; each split half's
         * re-vote counts this coverage against its winner (the labeler's
         * rule), so a half that is mostly unlabeled voice ships with no
         * speaker rather than the sliver's.
         */
        unknown: List<TimeSpan> = emptyList(),
    ): Outcome {
        val votes = SpeakerLabeler.overlapVotesMs(cue.startMs, cue.endMs, segments)
        // Review: the same tie-break winnerMs applies (lower speaker id on
        // equal overlap), so the "second voice" is deterministic.
        val ranked = votes.entries.sortedWith(
            compareByDescending<Map.Entry<Int, Long>> { it.value }.thenBy { it.key })
        // TASK-1117: the gate tests the longest single interior overlap, the
        // segment the boundary will be picked from, not the summed total:
        // two sub-floor blips sum past the floor while each is jitter, and
        // the split would chase one blip's edge.
        if (ranked.size < 2 ||
            longestInteriorOverlapMs(cue, segments, ranked[1].key) < MIN_SECOND_VOICE_MS
        ) {
            return Outcome(
                listOf(cue.untimedCopy(cueTokens, speaker = fallbackSpeaker)), null)
        }
        val boundaryMs = speakerBoundaryMs(cue, segments, ranked[1].key)
            ?: return mixed(cue, cueTokens)

        // Words come from the TEXT (conservation by construction); the token
        // groups only TIME them. A count disagreement degrades the tier.
        val words = cue.text.split(WHITESPACE).filter { it.isNotBlank() }
        if (words.size < 2) return mixed(cue, cueTokens)

        val tokenSpans = TimedWords.ofCue(cue.text, cueTokens)
        // TASK-1115: a RESUMED cue carries no tokens (never serialized) but
        // its persisted measured words are the same boundaries this tier
        // splits on, so they back the split decision instead of a
        // fabrication. An estimated prefill (interpolated interiors) never
        // qualifies, and the size gate keeps the words index-aligned with
        // THIS text, the same count check the token derivation enforces.
        val measuredSpans = tokenSpans
            ?: cue.words.takeIf { !cue.wordsEstimated && it.size == words.size }
        if (measuredSpans != null) {
            val index = nearestWordBoundary(measuredSpans, boundaryMs, cue)
                ?.takeIf { bothHalvesViable(measuredSpans, it) }
            return if (index != null) {
                splitAt(cue, words, measuredSpans, index, Tier.WORD_BOUNDARY, segments, unknown)
                    ?: mixed(cue, cueTokens)
            } else mixed(cue, cueTokens)
        }

        // No measured boundaries (no tokens, no usable persisted words):
        // proportional word timing, the word nearest the boundary (tier 2);
        // still not viable lands on the honest mix.
        val spans = proportionalSpans(cue, words.size)
        val index = nearestWordBoundary(spans, boundaryMs, cue)
            ?.takeIf { bothHalvesViable(spans, it) }
        return if (index != null) {
            splitAt(cue, words, spans, index, Tier.SILENCE_GAP, segments, unknown)
                ?: mixed(cue, cueTokens)
        } else mixed(cue, cueTokens)
    }

    /**
     * TASK-928: the cue leaves this pass as shipped (speaker id applied, the
     * transient tokens dropped), keeping its real word timing when the
     * tokens backed every word. When the tokens exist but cannot be grouped
     * (a marker-less subword stream, Parakeet's BPE), the cue-envelope
     * estimate rides under [TimedSegment.wordsEstimated]: the estimate is
     * TIMING only, never the split decision, and a positional cue (no
     * tokens) stays wordless; a RESUMED cue (no tokens because tokens are
     * never serialized, but persisted words present) keeps its words and
     * flag intact (TASK-1113: the prefill hands back exactly that shape).
     * The splitAt halves keep the stricter rule:
     * their SILENCE_GAP timing is double-estimated (proportional plus the
     * split point) and never persists.
     */
    private fun TimedSegment.untimedCopy(
        cueTokens: List<TimedToken>,
        speaker: Int?,
        mixed: Boolean = false,
    ): TimedSegment {
        val words = TimedWords.ofCue(text, cueTokens)
        val (finalWords, estimated) = when {
            words != null -> words to false
            cueTokens.isNotEmpty() ->
                (TimedWords.proportionalEstimate(text, startMs, endMs).orEmpty()) to true
            // Empty tokens on a words-carrying cue mean resumed, not untimed
            // (tokens are never serialized): keep the prefilled cue's words.
            else -> this.words to wordsEstimated
        }
        return copy(
            speaker = speaker,
            mixedSpeakers = mixed,
            speakerName = if (mixed) null else speakerName,
            tokens = emptyList(),
            words = finalWords,
            wordsEstimated = estimated,
        )
    }

    private fun mixed(cue: TimedSegment, cueTokens: List<TimedToken>) = Outcome(
        listOf(cue.untimedCopy(cueTokens, speaker = null, mixed = true)),
        Tier.MIXED_LABEL,
    )

    /**
     * Null when both halves re-vote to the SAME speaker (TASK-1117: a
     * strictly-interior minority interjection, or a minority opening and
     * closing the cue) or when BOTH halves re-vote null (speakerless
     * halves refuse the split): the split separates nothing either way,
     * it only fragments the cue (in the same-voice case, attributing the
     * minority's words to the majority twice), so the caller takes the
     * honest mix instead.
     */
    private fun splitAt(
        cue: TimedSegment,
        words: List<String>,
        spans: List<TimedWord>,
        splitIndex: Int,
        tier: Tier,
        segments: List<DiarizedSegment>,
        unknown: List<TimeSpan>,
    ): Outcome? {
        val boundary = ((spans[splitIndex - 1].endMs + spans[splitIndex].startMs) / 2)
            .coerceIn(cue.startMs + 1, cue.endMs - 1)
        // Each half is re-voted against the diarized segments for ITS OWN
        // span (the straddle means the halves belong to different voices);
        // naming rides the orchestrator's later id->name pass, so the
        // halves carry ids only. WORD_BOUNDARY halves slice the exact
        // measured spans, token-derived or persisted (TASK-1115): the
        // slices and the split point are both measured, so they persist.
        // SILENCE_GAP halves are proportional estimates, and a proportional
        // estimate never persists (TASK-928), so those halves carry no word
        // timing.
        fun half(startMs: Long, endMs: Long, text: String, words: List<TimedWord>) =
            TimedSegment(
                startMs = startMs, endMs = endMs, text = text,
                speaker = SpeakerLabeler.winnerMs(
                    SpeakerLabeler.overlapVotesMs(startMs, endMs, segments),
                    SpeakerLabeler.unknownOverlapMs(startMs, endMs, unknown)),
                words = words,
            )
        val halfWords = when (tier) {
            Tier.WORD_BOUNDARY -> spans.subList(0, splitIndex) to spans.subList(splitIndex, spans.size)
            else -> emptyList<TimedWord>() to emptyList()
        }
        val first = half(cue.startMs, boundary, words.subList(0, splitIndex).joinToString(" "), halfWords.first)
        val second = half(boundary, cue.endMs, words.subList(splitIndex, words.size).joinToString(" "), halfWords.second)
        if (first.speaker == second.speaker) return null
        return Outcome(listOf(first, second), tier)
    }

    private fun nearestWordBoundary(spans: List<TimedWord>, boundaryMs: Long, cue: TimedSegment): Int? {
        var best: Int? = null
        var bestDistance = Long.MAX_VALUE
        for (i in 1 until spans.size) {
            val gap = (spans[i - 1].endMs + spans[i].startMs) / 2
            if (gap <= cue.startMs || gap >= cue.endMs) continue
            val distance = abs(gap - boundaryMs)
            if (distance < bestDistance) {
                bestDistance = distance
                best = i
            }
        }
        return best
    }

    private fun bothHalvesViable(spans: List<TimedWord>, splitIndex: Int): Boolean {
        val firstDuration = spans[splitIndex - 1].endMs - spans[0].startMs
        val secondDuration = spans.last().endMs - spans[splitIndex].startMs
        return firstDuration >= MIN_HALF_MS && secondDuration >= MIN_HALF_MS
    }

    /** No tokens: words spread evenly across the cue (the honest estimate). */
    private fun proportionalSpans(cue: TimedSegment, wordCount: Int): List<TimedWord> {
        val duration = (cue.endMs - cue.startMs).coerceAtLeast(0)
        val step = if (wordCount > 0) duration / wordCount else duration
        return List(wordCount) { i -> TimedWord(cue.startMs + step * i, cue.startMs + step * (i + 1)) }
    }

    /**
     * The second voice's longest single overlap clipped to the cue, the
     * same quantity [speakerBoundaryMs] picks the turnover from, so the
     * straddle gate and the boundary measure one thing (TASK-1117).
     * Touching same-speaker pieces merge first: one interjection cut by
     * a diarizer window seam arrives as two sub-floor halves, and the
     * seam must not demote a real straddle to jitter. Overlaps that
     * surround the cue are skipped, the same exclusion the boundary
     * scan applies (a surround offers no turnover edge).
     */
    private fun longestInteriorOverlapMs(
        cue: TimedSegment,
        segments: List<DiarizedSegment>,
        speaker: Int,
    ): Long {
        val merged = mutableListOf<Pair<Long, Long>>()
        for ((startMs, endMs) in segments.asSequence()
            .filter { it.speaker == speaker }
            .map { (it.startSec * 1000).toLong() to (it.endSec * 1000).toLong() }
            .filter { (startMs, endMs) -> startMs > cue.startMs || endMs < cue.endMs }
            .sortedBy { it.first }) {
            val last = merged.lastOrNull()
            if (last != null && startMs <= last.second) {
                merged[merged.lastIndex] = last.first to maxOf(last.second, endMs)
            } else {
                merged.add(startMs to endMs)
            }
        }
        return merged.maxOfOrNull { (startMs, endMs) ->
            (minOf(endMs, cue.endMs) - maxOf(startMs, cue.startMs)).coerceAtLeast(0L)
        } ?: 0L
    }

    /**
     * The interior TURNOVER edge of the second voice: its segment's
     * clipped start when it begins inside the cue, its clipped end when it
     * ends inside (the end marks where the second voice STOPS and the
     * majority takes over again). Null when neither is interior (the
     * overlap surrounds the cue: no boundary to split at, the honest mix;
     * surrounds are excluded from the longest-overlap selection).
     */
    private fun speakerBoundaryMs(
        cue: TimedSegment,
        segments: List<DiarizedSegment>,
        secondVoice: Int,
    ): Long? {
        // Review: the boundary is the turnover edge of the second voice's
        // LONGEST interior overlap. Returning the first interior edge in
        // list order let a brief interjection beat the sustained run, and
        // returning the clipped START unconditionally handed back the cue's
        // own start edge when the second voice opens the cue (TASK-1116),
        // measuring every split from the cue start instead of the turnover.
        var best: Long? = null
        var bestDuration = 0L
        for (segment in segments.filter { it.speaker == secondVoice }) {
            val startMs = (segment.startSec * 1000).toLong()
            val endMs = (segment.endSec * 1000).toLong()
            val interiorStart = maxOf(startMs, cue.startMs)
            val interiorEnd = minOf(endMs, cue.endMs)
            if (interiorEnd <= interiorStart) continue
            val duration = interiorEnd - interiorStart
            val turnover = when {
                interiorStart > cue.startMs -> interiorStart
                interiorEnd < cue.endMs -> interiorEnd
                else -> null // surrounds the cue: no interior turnover
            }
            // Review: equal-duration ties break to the EARLIEST turnover
            // edge, never list order: the diarizer's segment order is not
            // a signal (bestDuration only ever grows past a set best, so
            // the null guard never fires on a real tie).
            if (turnover != null && (duration > bestDuration ||
                    (duration == bestDuration && turnover < (best ?: Long.MAX_VALUE)))) {
                bestDuration = duration
                best = turnover
            }
        }
        return best
    }

    private val WHITESPACE = Regex("\\s+")
}
