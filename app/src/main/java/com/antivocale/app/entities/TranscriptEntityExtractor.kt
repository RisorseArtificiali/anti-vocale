package com.antivocale.app.entities

import com.antivocale.app.util.LanguageTags
import java.time.ZoneId

/**
 * TASK-1125 slice 1: the per-language grammar seam. One [TranscriptGrammar]
 * per language owns EVERYTHING that language can extract from a transcript:
 * its temporal grammar, its spoken-form contact normalization, everything.
 * The registry picks the grammar from the transcript's language tag; a
 * language with no registered grammar is a NORMAL condition (the platform
 * spike's zero-links lesson) and answers an empty list, never an exception.
 *
 * AC3 lives here in shape: the reference time the grammar resolves against
 * travels in [ExtractionContext.referenceTimeMs] and is a PARAMETER. No code
 * in this package reads a system clock; a test pinning a resolution to a
 * fixed instant can never drift, and the wiring slice decides which History
 * row field supplies the moment (the task notes record the recommendation:
 * originTimestampMs, falling back to timestamp).
 */
data class ExtractionContext(
    val referenceTimeMs: Long,
    val zone: ZoneId,
)

/** The per-language extension point: Italian ships first, later languages add one implementation each. */
interface TranscriptGrammar {
    /** Extractions for [transcript] under [context]. Implementations return entities in any order; the extractor sorts. */
    fun extractEntities(transcript: String, context: ExtractionContext): List<ExtractedEntity>
}

/**
 * The engine-agnostic front door: picks the grammar for the transcript's
 * language and returns the grammar's entities, sorted by position, with
 * overlapping candidates resolved (longest leftmost wins) so no surface ever
 * renders two entities over the same span.
 *
 * Language matching is by PRIMARY subtag only ("it-IT", "it_IT" and "it" all
 * reach the Italian grammar): entity grammar is a per-language property, and
 * regional variants would multiply near-duplicate grammars for no extraction
 * gain. Blank or unknown tags answer empty. The shared LanguageTags helper
 * (TASK-1400) is the entities package's first dependency on another app
 * package: a declared exception, not a precedent.
 */
class TranscriptEntityExtractor private constructor(
    private val grammars: Map<String, TranscriptGrammar>,
) {
    fun extract(transcript: String, context: ExtractionContext, languageTag: String): List<ExtractedEntity> {
        val grammar = grammars[LanguageTags.primarySubtag(languageTag)] ?: return emptyList()
        if (transcript.isBlank()) return emptyList()
        return arbitrate(grammar.extractEntities(transcript, context))
    }

    companion object {
        /**
         * THE one overlap arbiter (slice 1's rule, TASK-1125 slice 4 exposed
         * it for the model-backed address engine): candidates sorted by
         * position, longest first at the same start; a candidate overlapping
         * the last kept span is dropped, so the result is disjoint and
         * position-sorted and no surface renders two entities over one span.
         * Grammar entities and model candidates compete with no source
         * preference; at an identical span the earlier entry of the input
         * list wins (stable sort), and the address engine feeds the grammar
         * entities first so a deterministic span is never displaced by a
         * model guess.
         */
        fun arbitrate(candidates: List<ExtractedEntity>): List<ExtractedEntity> {
            val sorted = candidates.sortedWith(compareBy({ it.start }, { -(it.end - it.start) }))
            val kept = ArrayList<ExtractedEntity>(sorted.size)
            for (candidate in sorted) {
                // kept spans are disjoint with strictly increasing ends, so
                // only the last kept one can overlap the candidate; one
                // compare, no rescan
                val overlaps = kept.isNotEmpty() && candidate.start < kept.last().end
                if (!overlaps) kept.add(candidate)
            }
            return kept
        }

        /** The extractor with every shipped grammar. Today: Italian alone (the maintainer decision of 2026-12-30). */
        fun withShippedGrammars(): TranscriptEntityExtractor =
            TranscriptEntityExtractor(mapOf("it" to ItalianTranscriptGrammar))

        /** For tests and future wiring experiments: an extractor over an explicit grammar set. */
        fun withGrammars(vararg grammars: Pair<String, TranscriptGrammar>): TranscriptEntityExtractor =
            TranscriptEntityExtractor(grammars.toMap())
    }
}
