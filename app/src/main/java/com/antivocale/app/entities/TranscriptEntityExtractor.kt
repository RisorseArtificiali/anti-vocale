package com.antivocale.app.entities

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
 * gain. Blank or unknown tags answer empty.
 */
class TranscriptEntityExtractor private constructor(
    private val grammars: Map<String, TranscriptGrammar>,
) {
    fun extract(transcript: String, context: ExtractionContext, languageTag: String): List<ExtractedEntity> {
        val grammar = grammars[primarySubtag(languageTag)] ?: return emptyList()
        if (transcript.isBlank()) return emptyList()
        val sorted = grammar.extractEntities(transcript, context)
            .sortedWith(compareBy({ it.start }, { -(it.end - it.start) }))
        val kept = ArrayList<ExtractedEntity>(sorted.size)
        for (candidate in sorted) {
            // kept spans are disjoint with strictly increasing ends (same
            // sort as the grammar's arbiter), so only the last kept one can
            // overlap the candidate; one compare, no rescan
            val overlaps = kept.isNotEmpty() && candidate.start < kept.last().end
            if (!overlaps) kept.add(candidate)
        }
        return kept
    }

    private fun primarySubtag(languageTag: String): String {
        val trimmed = languageTag.trim()
        if (trimmed.isEmpty()) return ""
        val first = trimmed.substringBefore('-').substringBefore('_')
        return first.lowercase()
    }

    companion object {
        /** The extractor with every shipped grammar. Today: Italian alone (the maintainer decision of 2026-12-30). */
        fun withShippedGrammars(): TranscriptEntityExtractor =
            TranscriptEntityExtractor(mapOf("it" to ItalianTranscriptGrammar))

        /** For tests and future wiring experiments: an extractor over an explicit grammar set. */
        fun withGrammars(vararg grammars: Pair<String, TranscriptGrammar>): TranscriptEntityExtractor =
            TranscriptEntityExtractor(grammars.toMap())
    }
}
