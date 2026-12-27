package com.antivocale.app.data

import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.transcription.BuiltInBackendIds
import com.antivocale.app.transcription.LlmTranscriptionBackend
import java.io.File
import kotlinx.coroutines.flow.first

/**
 * TASK-1164 slice 2, the startup leg of the maintainer-approved "one
 * identity, shared engine" design: retires the TASK-1161 interim's split
 * persistence for the Cohere entry. The interim kept two doors: the Models
 * tab and the download completion persisted backend id "llm" plus the
 * GENERIC model path (the .litertlm file), while the headless shortcut and
 * the debug SPI persisted "cohere-transcribe" plus the KEYED variant
 * directory. Slice 2 makes the keyed pair the only identity, and this pass
 * heals what older builds left behind, at EVERY start (two preference
 * reads plus, when an interim state is found, a keyed-lane read and the
 * writes; deliberately no one-shot marker, so importing an older settings
 * backup heals itself too).
 *
 * Arm 1 (the carry-over proper): backend "llm" plus a generic path that
 * resolves a Cohere variant under the entry's storage tree becomes the
 * keyed variant directory plus backend "cohere-transcribe", with the
 * generic slot cleared. The keyed directory is the generic value itself
 * when it is a directory (the 1.19.x TASK-1241 completion bug stored the
 * variant DIRECTORY in the generic slot; both its unhealed form and the
 * llm-lane heal's file form resolve to the same directory), else the
 * value's parent.
 *
 * Arm 2 (residue hygiene): backend already "cohere-transcribe" plus a
 * generic slot still naming a cohere-tree path clears ONLY the generic
 * slot. The interim shortcut door wrote the keyed pair without ever
 * clearing what an older build's completion had left in the generic slot,
 * and a process death between this pass's backend write and its generic
 * clear would re-create the same shape (arm 1 no longer fires once the id
 * is cohere).
 *
 * Arm 3 (the completion's cross-backend residue, the COMMON case): the
 * interim completion wrote the generic slot regardless of the ACTIVE
 * backend, so a user who downloaded Cohere while using, say, Parakeet
 * holds backend "sherpa-onnx", a generic slot naming a cohere bundle and
 * an empty keyed lane: the share alias never arms and the Gemma slot
 * carries a bundle only the exec lane can load. The keyed directory is
 * written ONLY when the keyed lane is empty (an existing pick, e.g. a
 * shortcut activation, wins), the generic slot is cleared, and the ACTIVE
 * backend id is untouched.
 *
 * The NESTED layout is the only one carried: no shipped writer ever
 * produced a flat cohere generic path (the interim completion resolved
 * the bundle inside the variant dir, the TASK-1241 bug stored that same
 * dir, and the downloader always downloads into it), and a flat hand
 * copy carried to the storage ROOT would make the load's recursive
 * [LlmTranscriptionBackend.litertlmBundleIn] walk resolve an arbitrary
 * bundle among several, silently (the pre-suite review F1). Such a state
 * maps nothing here and stays on the llm id, where the slice-1 header
 * probe keeps loading it (the accepted out-of-scope class recorded in the
 * task). A GEMMA path never resolves a cohere variant, so no arm can
 * touch one.
 *
 * The containment logic absorbs ActiveModelIdentity.forModelsTab (the
 * TASK-1179 display mapper this slice deletes): the same storage-segment
 * containment and variant resolution, now answering the DIRECTORY the
 * keyed lane wants instead of a display identity.
 *
 * Called from [com.antivocale.app.BridgeApplication.onCreate] inside the
 * same runBlocking window as [DanglingBackendCleaner], before the
 * share-target sync so the alias derives from the healed lane at THIS
 * start. A failure is contained (logged, retried next launch), never a
 * crash: the pre-heal state still loads through the slice-1 header-probe
 * lane.
 */
class CohereIdentityCarryOver(private val preferencesManager: PreferencesManager) {

    /**
     * The startup pass. Returns true when a write landed, for the caller's
     * log line (the only consumer; no caller branches on it).
     */
    suspend fun carryOverIfNeeded(): Boolean {
        val backend = preferencesManager.transcriptionBackend.first()
        val generic = preferencesManager.modelPath.first()
        val keyedDir = cohereKeyedDirFor(generic) ?: return false
        when (backend) {
            // Arm 1: the interim's llm-id state naming a cohere bundle.
            // Keyed first, then the id: a process death anywhere in the
            // sequence leaves a state this pass (or its arm 2) heals at
            // the next start, and no intermediate state points the cohere
            // lane at a missing model. Deliberately NOT ModelActivator's
            // activation pair: this heals an identity the user already
            // chose, so the demoter state (a silent-decode demotion keyed
            // on whichever id decoded) stays untouched; the next explicit
            // pick clears it, exactly as before the heal.
            LlmTranscriptionBackend.BACKEND_ID -> {
                preferencesManager.saveSherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE, keyedDir)
                preferencesManager.saveTranscriptionBackend(BuiltInBackendIds.COHERE_TRANSCRIBE)
            }
            // Arm 2: the id already carries cohere but the generic slot
            // still names a cohere-tree path (the shortcut door never
            // cleared it; a death inside arm 1 re-creates it). The keyed
            // lane is already correct; only the residue goes.
            BuiltInBackendIds.COHERE_TRANSCRIBE -> {
            }
            // Arm 3: the interim completion wrote the generic slot no
            // matter which backend was active, so the cohere bundle a
            // user downloaded while on another model sits in the GEMMA
            // lane with no keyed copy. Give the cohere entry its keyed
            // directory (only when the keyed lane is empty: an existing
            // pick wins), free the Gemma slot, and leave the user's
            // active backend exactly as it was.
            else -> {
                if (preferencesManager.sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE).first() == null) {
                    preferencesManager.saveSherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE, keyedDir)
                }
            }
        }
        // Every arm ends the same way (the simplify round collapsed the
        // three copies): the generic slot is never the cohere lane's
        // again, so a cohere-named value in it goes.
        preferencesManager.clearModelPath()
        return true
    }

    /**
     * The keyed variant directory a generic-path value names, or null when
     * the path resolves no cohere variant. Pure string and disk-shape
     * logic (one isDirectory stat): the same storage-segment containment
     * and variant resolution the deleted display mapper performed,
     * answering the directory instead of an identity. NESTED names only
     * (the storage segment followed by a variant dirName): a value that
     * names no variant dir maps nothing, the flat layout included (see
     * the class KDoc). Deliberately not
     * [com.antivocale.app.data.catalog.CatalogEntry.variantForDirName]:
     * it silently falls back to the DEFAULT variant on a miss, and a
     * guess is exactly what this predicate must never make.
     */
    private fun cohereKeyedDirFor(genericPath: String?): String? {
        if (genericPath.isNullOrBlank()) return null
        val entry = BundledCatalog.byId(BuiltInBackendIds.COHERE_TRANSCRIBE) ?: return null
        val storageDir = entry.storageDir ?: return null
        // Containment on the storage SEGMENT, not a startsWith on some
        // filesDir prefix (the emulator and real-device roots differ).
        val segments = genericPath.split('/').filter { it.isNotEmpty() }
        val storageIndex = segments.indexOfLast { it == storageDir }
        if (storageIndex < 0) return null
        val below = segments.drop(storageIndex + 1)
        if (below.isEmpty()) return null
        // Nested layout: <storageDir>/<variant.dirName>/<file>, and the
        // dir-shaped 1.19.x value <storageDir>/<variant.dirName> itself.
        val namesVariant = entry.variants.any { it.dirName == below.first() }
        if (!namesVariant) return null
        val asFile = File(genericPath)
        return if (asFile.isDirectory) genericPath else asFile.parentFile?.absolutePath
    }
}
