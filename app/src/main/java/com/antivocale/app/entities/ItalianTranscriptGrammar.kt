package com.antivocale.app.entities

/**
 * TASK-1125 slice 1: the Italian grammar, the one [TranscriptGrammar]
 * implementation shipped in this slice (the maintainer decision of
 * 2026-12-30). It owns everything extractable from an Italian transcript:
 * the temporal grammar and the contact forms, spoken shapes included. Later
 * languages register their own grammar at the extractor and change nothing
 * here.
 */
object ItalianTranscriptGrammar : TranscriptGrammar {
    override fun extractEntities(transcript: String, context: ExtractionContext): List<ExtractedEntity> =
        ItalianDateTimeGrammar.extractEntities(transcript, context) + ItalianContactGrammar.extract(transcript)
}
