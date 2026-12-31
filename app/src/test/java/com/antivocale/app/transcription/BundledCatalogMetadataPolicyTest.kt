package com.antivocale.app.transcription

import com.antivocale.app.data.catalog.CatalogEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-413 / GH #68 defense 1: the explicit-policy invariant over the REAL
 * bundled catalog.
 *
 * [SherpaBackend.loadModel] scans every entry whose flags do NOT set
 * skipMetadataCheck, demanding [SherpaBackend.requiredMetadataKeys]. That
 * resolver prefers flags.metaKeys and otherwise dispatches on modelType,
 * where an unknown modelType silently inherits the else default. That
 * silent inheritance is how qwen3 shipped broken for five releases: the
 * same wrong belief (every encoder carries vocab_size) wrote both the
 * guard and its test. No bundled entry may rely on the inherited arm:
 * each entry must be covered by an EXPLICIT policy, either a non-empty
 * flags.metaKeys or a modelType named in the when arms of
 * [SherpaBackend.requiredTransducerMetadataKeys].
 *
 * The else arm exists for EXTERNAL transducer imports. Since TASK-667 it
 * demands NOTHING (device-found: plain zipformers carry no metadata their
 * loader reads, and the inherited vocab_size demand rejected the
 * catalog's own zipformer entries at import time); the wrong-family
 * guard for the empty modelType is the file-shape plan. This test scopes
 * the invariant to the bundled catalog, where every modelType is known
 * ahead of time and silence has no excuse.
 */
class BundledCatalogMetadataPolicyTest {

    /**
     * The modelTypes explicitly handled by the when arms of
     * requiredTransducerMetadataKeys. Extending the production when with a
     * new arm without adding it here leaves the new arm untested; extending
     * this set without a production arm fails the pinned-key-lists test
     * below. The two lists can only change together.
     */
    private val explicitModelTypes = setOf("nemo_transducer", "qwen3_asr")

    /**
     * Entries that skip the metadata scan entirely, with the recorded reason.
     * Adding a skip is a policy decision: name the entry here with why, or
     * the invariant test fails.
     */
    private val documentedSkips = mapOf(
        // Whisper exports carry n_mels/n_vocab style metadata, never
        // vocab_size: the scan would reject every loadable Whisper.
        "whisper" to "no vocab_size in Whisper exports (flags.skipMetadataCheck)",
        // TASK-853: whistle is not an ONNX model at all (the Cactus .cact
        // container, own engine): there is no encoder to scan.
        "whistle" to "not an ONNX model: the .cact container carries no encoder metadata",
        // TASK-365: the litertlm container is not ONNX either (the LiteRT-LM
        // lane owns the file; no sherpa encoder exists to scan).
        // TASK-1161: the Cohere speech2text lane is a litertlm container
        // executed via omni_runner; same non-ONNX reasoning as llm.
        "cohere-transcribe" to "litertlm speech2text container: not ONNX, no sherpa encoder (TASK-1161)",
        // TASK-1409: the TinyASR engine loads its own .tzf container; no
        // sherpa encoder exists to scan (the whistle reasoning).
        "tinyasr" to "not an ONNX model: the .tzf container loads through the engine's own JNI",
        "llm" to "not an ONNX model: the .litertlm container has no sherpa encoder",
    )

    /** Where an entry's metadata policy comes from. */
    private enum class Policy { EXPLICIT_META_KEYS, EXPLICIT_MODEL_TYPE, EXPLICIT_EMPTY, SKIPPED }

    @Test
    fun `every bundled entry the load path checks declares an explicit metadata policy`() {
        val problems = mutableListOf<String>()
        classifyCatalog().forEach { (entry, policy) ->
            if (policy == null && entry.flags.skipMetadataCheck) {
                problems.add(
                    "entry '${entry.id}' sets skipMetadataCheck without a documented reason: " +
                        "record it in documentedSkips or drop the flag (a scan skip is a policy " +
                        "decision, TASK-413/GH #68)."
                )
            } else if (policy == null) {
                problems.add(
                    "entry '${entry.id}' (modelType='${entry.modelType}') would SILENTLY inherit " +
                        "the else default ${SherpaBackend.requiredTransducerMetadataKeys(entry.modelType)} " +
                        "from requiredTransducerMetadataKeys. Declare flags.metaKeys for it in " +
                        "models_catalog.json, or add an explicit when arm for '${entry.modelType}' " +
                        "(and extend explicitModelTypes here with a pinned key-list test). " +
                        "TASK-413/GH #68: silent inheritance is how qwen3 shipped broken."
                )
            }
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun `bundled entries are pinned to their policy classification`() {
        // Documentation as much as pin: why each shipped entry falls where it
        // does. A catalog edit that changes any row's classification fails
        // here and forces a conscious decision instead of a silent drift.
        val expected = mapOf(
            // Parakeet and GigaAM declare the full NeMo triple explicitly; their
            // modelType would resolve the same list via the nemo arm, but the
            // flag is the catalog-driven policy and the belt-and-braces proof.
            "sherpa-onnx" to Policy.EXPLICIT_META_KEYS,
            "gigaam" to Policy.EXPLICIT_META_KEYS,
            // Online Nemotron uses modelType "" (the else arm's territory for
            // external imports); the flag declaring [vocab_size] is what keeps
            // it from inheriting that arm by accident.
            "nemotron-streaming" to Policy.EXPLICIT_META_KEYS,
            // GH #68: the qwen3 loader reads no encoder metadata and the export
            // carries none; the explicit empty arm is the decision.
            "qwen3-asr" to Policy.EXPLICIT_MODEL_TYPE,
            // The scan skips: Whisper exports never carry vocab_size;
            // whistle is a non-ONNX engine (.cact container), llm and the
            // Cohere speech2text lane are litertlm containers (TASK-1161).
            "whisper" to Policy.SKIPPED,
            "whistle" to Policy.SKIPPED,
            "tinyasr" to Policy.SKIPPED,
            "cohere-transcribe" to Policy.SKIPPED,
            "llm" to Policy.SKIPPED,
        )
        val classified = classifyCatalog().entries.associate { (entry, policy) -> entry.id to policy }
        assertEquals(
            "the classification must cover exactly the bundled catalog " +
                "(BundledModelCatalogTest pins the id set separately)",
            expected.keys,
            classified.keys,
        )
        expected.forEach { (id, policy) ->
            assertEquals("classification of '$id'", policy, classified.getValue(id))
        }
    }

    @Test
    fun `explicit modelType arms resolve the pinned key lists and else serves imports only`() {
        assertEquals(
            listOf("vocab_size", "subsampling_factor", "model_type"),
            SherpaBackend.requiredTransducerMetadataKeys("nemo_transducer"),
        )
        assertEquals(
            emptyList<String>(),
            SherpaBackend.requiredTransducerMetadataKeys("qwen3_asr"),
        )
        // The else arm exists for EXTERNAL transducer imports (zipformer with
        // modelType "", TASK-481) and must never be reached by a bundled
        // entry: the invariant test above enforces that on the real catalog.
        // TASK-667: it demands NOTHING; k2-fsa zipformer exports carry no
        // encoder metadata (device-found: the catalog's own russian entry
        // was rejected at import time by the vocab_size demand).
        assertEquals(
            emptyList<String>(),
            SherpaBackend.requiredTransducerMetadataKeys(""),
        )
    }

    /**
     * Classifies every real catalog entry against the production filter
     * (skipMetadataCheck entries are SKIPPED) and the explicit-policy rule.
     * Null policy = uncovered = the regression class this suite exists to
     * catch.
     */
    private fun classifyCatalog(): Map<CatalogEntry, Policy?> =
        bundledCatalogEntriesForTest().associateWith { entry ->
            when {
                entry.flags.skipMetadataCheck ->
                    if (entry.id in documentedSkips) Policy.SKIPPED else null
                // TASK-412: null = not declared (modelType default path);
                // an explicit empty list = require nothing (its own policy).
                entry.flags.metaKeys?.isNotEmpty() == true -> Policy.EXPLICIT_META_KEYS
                entry.flags.metaKeys != null -> Policy.EXPLICIT_EMPTY
                entry.modelType in explicitModelTypes -> Policy.EXPLICIT_MODEL_TYPE
                else -> null
            }
        }
}
