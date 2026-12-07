package com.antivocale.app.transcription

/**
 * TASK-873: the seam-fusion pass over a native-label producer's chunk texts.
 *
 * The orchestrator caps every [TranscriptionBackend.transcribeAudio] call at
 * `AUDIO_CHUNK_SECONDS` (30s) and each call creates its own Conversation, so a
 * VibeVoice clip longer than the cap restarts the model's literal "Speaker N:"
 * numbering at every chunk seam (TASK-872's emitsNativeSpeakerLabels producer
 * class). This pass renumbers the labels across those seams so the delivered
 * transcript reads one coherent speaker stream instead of N restarted ones.
 * Pure Kotlin, no Android imports, JVM-testable.
 *
 * The rule, walked over the chunks in stream order:
 * - Within a chunk, every occurrence of the same local number maps to one
 *   global slot (consecutive same-number labels merge, and so do repeats).
 * - At a seam, the next chunk whose first label CONTINUES the previous chunk's
 *   numbering (first local >= the previous chunk's last local; the real shape
 *   is both chunks starting and ending on "Speaker 1") keeps the established
 *   mapping: its labels stay who they were.
 * - A RESTART (the number drops back; the canonical shape is a fresh
 *   "Speaker 1" right after a chunk that ended on a higher speaker) discards
 *   the mapping and allocates fresh global slots in first-appearance order.
 *
 * HONEST COST (stated, not hidden): the rule yields READING-ORDER identity,
 * not physical-speaker identity. The same person speaking on both sides of a
 * restart seam gets two global numbers; the pass cannot know they are the same
 * voice and never guesses. That is still strictly better than the per-chunk
 * restarts it replaces, and it cannot mislabel anything INSIDE a chunk (the
 * producer's own numbering is authoritative there).
 *
 * Placement: the orchestrator runs this per chunk at the join seam, BEFORE the
 * text lands anywhere (accumulator, cue, checkpoint row, interim surfaces), so
 * numbers already shown mid-run never flip later. The stored chunk rows are
 * checkpointed in the fused form; a resumed stint rebuilds the MAPPING state
 * from them through [advanceFromFused], and banked tail rows advance it the
 * same way. RESUME DIVERGENCE (simplify round 2026-12-07, stated not fixed):
 * [advanceFromFused] cannot rebuild the uniform-restart guard's state (a
 * first-labeled row and a guard-locked restart row are byte-identical in
 * fused form), so a stint resumed mid-conversation re-locks the cast only
 * after one repeated restart: exactly one doubling seam more than the
 * uninterrupted run. The escape, if that seam ever matters on device, is
 * persisting the guard state with the checkpoint row (the same escape the
 * grammar requirement below names for skipped locals).
 * [advanceFromFused] reconstructs the previous chunk's local numbering from its
 * fused text by rank (the mapping is injective and allocation follows first
 * appearance, so the reconstruction is exact for the model's actual output
 * grammar: locals always first-appear in ascending order).
 *
 * The orchestrator gates construction on the RUN backend's
 * emitsNativeSpeakerLabels (the producer, not the ambient active one): a
 * non-emitting backend's text never passes through, even when it happens to
 * contain speaker-like words.
 *
 * PRODUCER CONTRACT (code review 2026-12-07): the pass assumes a
 * token-less producer. A native-label backend that also supplies
 * TimedToken timing would have its tokens aligned against the FUSED text
 * and fall back to the raw per-chunk numbers on mismatch, so cues and the
 * delivered row would disagree. Today's only emitting backend
 * (LlmTranscriptionBackend on a VibeVoice model) returns no tokens; a
 * future emitting backend WITH tokens must either fuse its own labels or
 * extend this pass before shipping.
 *
 * GRAMMAR REQUIREMENT (stronger than it first reads, code review
 * 2026-12-07): advanceFromFused's rank reconstruction is exact only while
 * the producer numbers each chunk's speakers with CONTIGUOUS locals
 * starting at 1 (1..k in first-appearance order). A chunk whose locals
 * skip (1,3) diverges between an uninterrupted run and a resumed one
 * after that row. The shipped producer follows the grammar; a producer
 * that ever skips must switch to persisting the fuser state with the
 * checkpoint row instead of reconstructing it.
 */
internal class NativeSpeakerLabelSeamFuser {

    /** VibeVoice's literal label: "Speaker 1: text" (TASK-872), LINE-INITIAL
     *  (the producer's emission shape; code review 2026-12-07: an unanchored
     *  pattern would also rewrite transcript CONTENT that merely quotes a
     *  label mid-sentence). The rewrite touches only the captured number;
     *  every other byte of the match and of the surrounding text survives
     *  untouched. */
    private val label = Regex("(?m)^Speaker[ \\t]+(\\d+)[ \\t]*:")

    /** The current chunk's local-to-global mapping; inherited across a
     *  continuation seam, discarded at a restart. */
    private var localToGlobal: Map<Int, Int> = emptyMap()

    /** The previous chunk's last label in ITS OWN local numbering; the seam
     *  decision compares the next chunk's first label against it. */
    private var lastLocal: Int? = null

    /** The next global slot to allocate. */
    private var nextGlobal: Int = 1

    /**
     * The UNIFORM-RESTART guard (code review 2026-12-07): a restart seam
     * whose local sequence REPEATS the previous restart's (the steady
     * two-or-more-speaker conversation shape: every 30s chunk numbers its
     * speakers 1..k afresh) KEEPS the established mapping instead of
     * allocating fresh globals. Without the guard, allocating per seam
     * compounds without bound (a two-person 30-minute note would present
     * about 120 "speakers", worse than the restarts this pass exists to
     * fix); with it, the file settles on ONE stable cast after at most
     * one doubling seam (the first repeat cannot be seen before it lands:
     * streaming forbids flipping numbers already shown). The guard is a
     * HEURISTIC named as one: a true multi-voice file whose every seam
     * restarts with an identical local set is indistinguishable from the
     * steady conversation at text granularity, and the pass picks the
     * reading that cannot explode the cast.
     */
    private var lastRestartLocals: List<Int>? = null

    /**
     * Fuses one raw decoded chunk against the running state and lands the
     * state for the next seam. A chunk with no labels passes through and
     * leaves the state untouched (the next labeled chunk's seam decision
     * compares against the last LABELED chunk, the natural walk semantics).
     */
    fun fuseChunk(rawChunkText: String): String {
        val locals = localNumbers(rawChunkText)
        if (locals.isEmpty()) return rawChunkText
        val continuation = lastLocal != null && locals.first() >= lastLocal!!
        val isRestart = !continuation && lastLocal != null
        // A restart (not the first ever) whose CAST (the distinct local set)
        // repeats the previous restart's: keep the mapping (the guard's
        // KDoc; the CAST, not the sequence, because a steady conversation
        // reorders within a chunk).
        val cast = locals.distinct().sorted()
        val uniformRestart = isRestart && lastRestartLocals == cast
        if (isRestart && lastRestartLocals != cast) {
            lastRestartLocals = cast
        }
        val mapping = if (continuation || uniformRestart) localToGlobal.toMutableMap()
        else mutableMapOf()
        locals.forEach { n -> mapping.getOrPut(n) { nextGlobal++ } }
        val fused = rewrite(rawChunkText, mapping)
        localToGlobal = mapping
        lastLocal = locals.last()
        return fused
    }

    /**
     * Advances the state past a chunk text that is ALREADY in global form
     * (a checkpointed prefix row or a banked tail row on a resumed stint).
     * Rebuilds the mapping by rank: the chunk's distinct numbers in
     * first-appearance order were locals 1..n, and the last label's rank is
     * the local number the next seam decision compares against. Rows written
     * before this pass shipped carry the producer's raw per-chunk numbering;
     * the reconstruction treats them as their own context, so a resumed
     * legacy stint continues from the raw maximum without corrupting it.
     */
    fun advanceFromFused(fusedChunkText: String) {
        val globals = localNumbers(fusedChunkText)
        if (globals.isEmpty()) return
        val distinct = globals.distinct()
        localToGlobal = distinct.withIndex().associate { (i, v) -> (i + 1) to v }
        lastLocal = distinct.indexOf(globals.last()) + 1
        nextGlobal = maxOf(nextGlobal, globals.max() + 1)
    }

    private fun localNumbers(text: String): List<Int> =
        label.findAll(text).mapNotNull { it.groupValues[1].toIntOrNull() }.toList()

    private fun rewrite(text: String, mapping: Map<Int, Int>): String =
        label.replace(text) { m ->
            val local = m.groupValues[1]
            // The digits appear exactly once inside the matched label (the
            // leading word and the colon delimit them), so a first-occurrence
            // replace touches only the number. An unparseable number skips
            // the rewrite, the same tolerance localNumbers applies.
            val global = local.toIntOrNull()?.let(mapping::get)?.toString() ?: local
            m.value.replace(local, global)
        }
}
