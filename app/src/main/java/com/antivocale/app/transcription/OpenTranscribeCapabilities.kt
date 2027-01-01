package com.antivocale.app.transcription

import com.antivocale.app.data.ExternalModelRecord
import com.antivocale.app.data.catalog.CatalogEntry
import org.opentranscribe.api.TranscriberCapabilities
import java.io.File

/**
 * TASK-785: derives the Open Transcribe [TranscriberCapabilities] from the
 * active-model state. Pure Kotlin over resolved inputs (the
 * AudioDurationPolicy pattern): the service resolves the catalog entry and
 * the external record, so this derivation is JVM-testable with no catalog
 * assets in sight.
 *
 * supportedLanguages is the model's DECLARED language list (entry-level,
 * variant-overridden; the external record's own list), null when nothing
 * is declared. It deliberately differs from
 * [TranscriptionLanguagePolicy.offeredLanguages], which gates on the
 * catalog flags because THAT derivation answers "what can the user pin";
 * a client asks "what can this transcriber handle", and Parakeet handles
 * twelve languages it never conditions on. modelReady follows the
 * loadability the pickers use: a loadable external record, or a saved
 * built-in path that still exists on disk.
 */
object OpenTranscribeCapabilities {

    /**
     * The CONTRACT.md version this provider fully implements. v2 shipped
     * openStream and v3 the segment callback; v4's StreamRequest
     * maxSegmentDurationMs is present but ignored (a v4 client checks
     * contractVersion before relying on it, and its default semantics are
     * what the buffered arm does), and v5's TranscriptionRequest range
     * fields are not implemented, so reporting 5 would lie to range
     * clients. The structured-parcelable evolution rules make the
     * un-read trailing fields safe either way.
     */
    const val CONTRACT_VERSION = 3

    const val ENGINE_ID = "anti-vocale"

    fun derive(
        versionName: String,
        modelPath: String?,
        externalRecord: ExternalModelRecord?,
        catalogEntry: CatalogEntry?,
        /**
         * TASK-1409 B1-fix (review rule 7c): the union of the INSTALLED
         * packs' languages for a multi-pack entry (TinyASR): a request in
         * any of them is servable (the load resolves the covering pack),
         * and detection (tinylid) runs even when ONE one-language pack is
         * resident. Null for every single-variant entry, which keeps the
         * saved-variant derivation. Deliberately BEFORE [pathExists] so
         * the trailing-lambda call sites keep binding to pathExists.
         */
        installedLanguages: Set<String>? = null,
        pathExists: (String) -> Boolean = { File(it).exists() },
    ): TranscriberCapabilities {
        val ready = when {
            // The caller resolves external records through the store's
            // loadability predicate (dir present, not quarantined), so a
            // non-null record IS the ready state.
            externalRecord != null -> true
            else -> modelPath != null && pathExists(modelPath)
        }
        val union = installedLanguages?.takeIf { it.isNotEmpty() }
        val languages: Array<String>? = when {
            union != null -> union.toTypedArray()
            externalRecord != null -> externalRecord.languages.takeIf { it.isNotEmpty() }?.toTypedArray()
            catalogEntry != null -> {
                val variant = catalogEntry.variantForSavedPath(modelPath)
                catalogEntry.languagesFor(variant).takeIf { it.isNotEmpty() }?.toTypedArray()
            }
            else -> null
        }
        return TranscriberCapabilities().apply {
            contractVersion = CONTRACT_VERSION
            engineId = ENGINE_ID
            engineVersion = versionName
            supportedLanguages = languages
            // Honest like streaming: a single-language variant (Distil-IT)
            // never runs detection, so a client trusting the flag must not
            // send it hint-less foreign audio expecting a sane result. A
            // multi-pack union entry (TinyASR) detects regardless of how
            // many languages are resident (rule 7c).
            autoDetectLanguage = languages == null || languages.size > 1 || union != null
            cancellable = true
            modelReady = ready
            // TASK-930: openStream exists from this build on, and the
            // contract defines this flag as "whether openStream may be
            // called at all", not as a real-time-decoding promise: the
            // buffered arm is contract-complete (per-utterance progress,
            // one terminal, cancel), so the flag is unconditional.
            streaming = true
        }
    }
}
