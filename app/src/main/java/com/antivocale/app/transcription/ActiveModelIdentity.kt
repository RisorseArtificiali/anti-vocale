package com.antivocale.app.transcription

import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.data.catalog.CatalogEntry

/**
 * TASK-1179 trial round: the DISPLAY identity of the active model for the
 * Models tab. The load lane is untouched: activating a Cohere variant rides
 * the llm lane (ModelActivator.activateLlm writes the generic model path +
 * the "llm" backend id, the TASK-1161 interim design the orchestrator's
 * laneEquivalent seam already vouches for). But the tab keys card state on
 * the RAW persisted backend id, so "llm" never equals "cohere-transcribe":
 * the Cohere Use button cannot flip and the Gemma card claims the
 * selection. This mapper re-derives the tab-facing identity from
 * (backendId, modelPath) using the same path-identity idea as the
 * laneEquivalent seam: a model path inside the cohere-transcribe storage
 * tree resolves back to the cohere entry and the variant whose dirName (or
 * unique single-file name, the flat legacy layout) the path carries.
 *
 * Display layer ONLY: Settings pickers and registry descriptors keep the
 * raw persisted state; the real consolidation is TASK-1164.
 *
 * Pure Kotlin, no Android imports (AudioDurationPolicy pattern).
 */
object ActiveModelIdentity {

    /**
     * The Models-tab-facing backend id. [cohere] is non-null exactly when
     * [backendId] is the cohere entry id, and carries the ENTRY reference so
     * consumers resolve titles without re-looking-up by id.
     */
    data class Display(
        val backendId: String,
        val cohere: CohereVariant? = null,
    ) {
        /** The cohere variant identity, entry included (the mapper already held it). */
        data class CohereVariant(val entry: CatalogEntry, val variantName: String)
    }

    fun forModelsTab(backendId: String, modelPath: String?): Display {
        if (backendId != LlmTranscriptionBackend.BACKEND_ID || modelPath.isNullOrBlank()) {
            return Display(backendId)
        }
        val entry = BundledCatalog.byId(BuiltInBackendIds.COHERE_TRANSCRIBE) ?: return Display(backendId)
        val storageDir = entry.storageDir ?: return Display(backendId)
        // Containment on the storage segment, not a startsWith on some
        // filesDir prefix (the emulator/real-device roots differ).
        val segments = modelPath.split('/').filter { it.isNotEmpty() }
        val storageIndex = segments.indexOfLast { it == storageDir }
        if (storageIndex < 0) return Display(backendId)
        val below = segments.drop(storageIndex + 1)
        if (below.isEmpty()) return Display(backendId)
        // Nested layout: <storageDir>/<variant.dirName>/<file>.
        val byDir = entry.variants.firstOrNull { it.dirName == below.first() }
        if (byDir != null) {
            return Display(entry.id, Display.CohereVariant(entry, byDir.name))
        }
        // Flat legacy layout: <storageDir>/<unique single-file name>. The
        // cohere bundle file names are language-suffixed and unique per
        // variant, so the file name alone resolves it.
        val byFile = entry.variants.firstOrNull { variant ->
            variant.files.singleOrNull()?.name == below.first()
        }
        if (byFile != null) {
            return Display(entry.id, Display.CohereVariant(entry, byFile.name))
        }
        // A path inside the tree that matches no declared variant (a
        // hand-copied bundle): defensive passthrough, never a guess.
        return Display(backendId)
    }
}
