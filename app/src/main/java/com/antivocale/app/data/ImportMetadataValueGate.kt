package com.antivocale.app.data

import com.antivocale.app.transcription.ModelFamilySupport
import com.antivocale.app.transcription.SherpaBackend

/**
 * The VALUE-level import probes, pure over the encoder's metadata so the
 * community-catalog contract test can replay every published entry through
 * the exact decisions the importer runs (TASK-1082, the 1146 lesson: a later
 * probe change rejected an entry we had already published, and nothing on CI
 * could see that class). [ExternalModelImporter] reads the values from the
 * encoder file (bounded window scans) and delegates every DECISION here;
 * the fixture test feeds the same decisions a map recorded from the pinned
 * artifact. The streaming-flag-vs-graph probe stays file-side by nature
 * (it reads the zipformer graph, not metadata_props).
 *
 * The failure messages are the importer's contract: the importer suites pin
 * them verbatim. Change them only together with those pins.
 */
internal object ImportMetadataValueGate {

    /**
     * @param missingKeys required metadata keys absent from the encoder.
     * @param valueMetadata the family's value-discriminating key's value
     *   (model_type for most families), null when the key is absent.
     * @param featDimRaw the raw feat_dim value, null when the key is absent.
     * @param isGigaAmRaw the raw is_giga_am value, null when absent
     *   (ignored off the nemo subtype; callers may pass it unconditionally).
     * @param streaming the import's effective streaming flag.
     * @param modelTypeMetadata the raw model_type metadata VALUE (the export
     *   author shape, [SherpaBackend.MODEL_TYPE_METADATA_KEY]; "EncDec*"
     *   marks a NeMo-authored export), null when absent. Distinct from
     *   [valueMetadata]: the transducer family's value key is vocab_size.
     * @param metadataRoleFile the checked file's display name for messages.
     * @throws IllegalArgumentException on any rejection, import-time, never
     *   at transcription.
     */
    fun check(
        family: ModelFamily,
        modelType: String,
        missingKeys: Set<String>,
        valueMetadata: String?,
        featDimRaw: String?,
        isGigaAmRaw: String?,
        streaming: Boolean,
        modelTypeMetadata: String?,
        metadataRoleFile: String,
    ) {
        val support = ModelFamilySupport.forFamily(family)
        if (missingKeys.isNotEmpty()) {
            // TASK-481: the family's cure (for transducer: which exports are
            // known good and why k2/streaming ones fail) rides the EARLIEST
            // failure, import time, not only the load-time echo.
            val guidance = support.metadataFailureGuidance()?.let { " $it." } ?: ""
            throw IllegalArgumentException(
                "the $metadataRoleFile is missing required ONNX metadata ($missingKeys): " +
                    "the files may be corrupt, an incompatible export, or the wrong family.$guidance")
        }
        // The value-aware validation is mandatory alongside the key-presence
        // check: a generic-name transducer set imported as WHISPER passes the
        // keys but only the VALUE discriminates (NeMo transducer encoders
        // also carry a model_type key).
        support.validateImportedModel(valueMetadata)

        // TASK-1119: the family table decides the FeatureConfig's mel bands at
        // engine time, so an export whose feat_dim disagrees would only surface
        // later as a native load failure or a garbage decode (GH #68 class).
        // Reject it named, here. Exports without the key fail open: not every
        // writer declares feat_dim, and the key-presence gate above already
        // covers the metadata the family actually requires.
        // TASK-1146 (review round, verified against the sherpa v2.0.2 source
        // at the pinned srclib): the nemo_transducer subtype is exempt from
        // the family comparison because sherpa's nemo PostInit honors any
        // declared feat_dim > 0 and then, for the is_giga_am class, FORCES
        // the 64-bin GigaAM front-end (the full mechanism lives on
        // com.antivocale.app.transcription.SherpaBackend.IS_GIGA_AM_METADATA_KEY's
        // KDoc; the catalog's gigaam-v4 entry, feat_dim=64, was a regression
        // casualty of this probe). Non-nemo subtypes keep the full
        // comparison: their loaders read neither is_giga_am nor the
        // encoder's feat_dim, so the family bands we pass are what actually
        // runs there. A PRESENT but unparseable feat_dim is a corrupt export
        // and dies HERE (the missing-key fail-open does not extend to
        // garbage values); a non-positive declared feat_dim is the same
        // corruption on the nemo path where sherpa would ignore it and run
        // our (mismatched) config.
        featDimRaw?.let { raw ->
            val declaredDim = raw.trim().toIntOrNull()
            if (declaredDim == null) {
                throw IllegalArgumentException(
                    "the $metadataRoleFile declares an unparseable feat_dim (${raw.trim()}): " +
                        "the export is corrupt or hand-edited; re-export it or fix the metadata.")
            }
            val nemoOffline = modelType == "nemo_transducer"
            // TASK-1149 (the 1146 twin, online arm), source-verified at the
            // pinned srclib 5d2bd37: with model_type "" the ONLINE
            // recognizer routes NeMo-vs-k2 by the DECODER's output count
            // (node_count == 1 -> icefall impl, else the NeMo impl), and
            // the online NeMo model derives feat_dim from the ENCODER'S
            // INPUT TENSOR SHAPE (online-transducer-nemo-model.cc: the
            // config value is inert for that class). A streaming export
            // authored by NeMo (metadata model_type starting with "EncDec",
            // e.g. EncDecRNNTBPEModelWithPrompt) therefore runs the
            // graph's own dimension; the family comparison would reject a
            // working import (the published farsi entry, feat_dim=128,
            // was exactly that since TASK-1119).
            val nemoAuthoredStreaming =
                streaming && family == ModelFamily.TRANSDUCER &&
                    modelTypeMetadata?.startsWith("EncDec") == true
            if (declaredDim > 0 && (nemoOffline || nemoAuthoredStreaming)) return@let
            if (declaredDim != support.featureDim) {
                throw IllegalArgumentException(
                    "the $metadataRoleFile declares feat_dim=$declaredDim, but the $family family expects " +
                        "${support.featureDim}-band features: decoding would fail to load or produce garbage. " +
                        "Re-export the model with the family's feature dimension, or import it under the matching family.")
            }
        }
        // TASK-1146 (review finding 1): is_giga_am is ONLY meaningful on the
        // nemo subtype, and sherpa's metadata macro EXITS the process on a
        // negative or (strictly) non-integer value, so a present-but-bad
        // value must die at import, never at the first transcription.
        if (modelType == "nemo_transducer") {
            isGigaAmRaw?.let { raw ->
                val v = raw.trim().toIntOrNull()
                if (v == null || v < 0) {
                    throw IllegalArgumentException(
                        "the $metadataRoleFile declares is_giga_am='${raw.trim()}' " +
                            "(unparseable or negative): sherpa aborts the process at load for that value; " +
                            "re-export the model or fix the metadata.")
                }
            }
        }
    }
}
