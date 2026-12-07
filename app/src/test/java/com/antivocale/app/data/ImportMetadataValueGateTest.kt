package com.antivocale.app.data

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins for the TASK-1149 exemption (the 1146 twin, online arm): a streaming
 * NeMo-authored export runs the graph's own feat_dim because sherpa's
 * online recognizer routes it to the NeMo impl (decoder output count > 1)
 * whose feat_dim comes from the encoder's input tensor shape, so the
 * family-band comparison must not reject it. The offline plain arm and the
 * streaming k2 arm keep the full comparison: their loaders consume the
 * config's feature dim. valueMetadata is the TRANSDUCER family's value key
 * (vocab_size); the export author shape rides modelTypeMetadata.
 */
class ImportMetadataValueGateTest {

    private val noMissing = emptySet<String>()
    private val vocab = "1024"

    @Test
    fun `a streaming EncDec export with its own positive feat_dim passes`() {
        // The published farsi entry's exact shape (TASK-1149's casualty).
        ImportMetadataValueGate.check(
            ModelFamily.TRANSDUCER, "", noMissing, vocab, "128", null,
            streaming = true, modelTypeMetadata = "EncDecRNNTBPEModelWithPrompt",
            metadataRoleFile = "encoder.int8.onnx")
    }

    @Test
    fun `the same export offline keeps the family comparison`() {
        val e = runCatching {
            ImportMetadataValueGate.check(
                ModelFamily.TRANSDUCER, "", noMissing, vocab, "128", null,
                streaming = false, modelTypeMetadata = "EncDecRNNTBPEModelWithPrompt",
                metadataRoleFile = "encoder.int8.onnx")
        }.exceptionOrNull()
        assertTrue(e is IllegalArgumentException)
        assertTrue(
            (e as IllegalArgumentException).message!!.contains("feat_dim=128"))
    }

    @Test
    fun `a streaming k2 export with a mismatched feat_dim is still rejected`() {
        // The streaming arm is not a blanket exemption: only NeMo-authored
        // graphs (metadata model_type starting with EncDec) derive their own
        // dimension; the icefall k2 loaders consume the config value.
        val e = runCatching {
            ImportMetadataValueGate.check(
                ModelFamily.TRANSDUCER, "", noMissing, vocab, "128", null,
                streaming = true, modelTypeMetadata = "zipformer2",
                metadataRoleFile = "encoder.int8.onnx")
        }.exceptionOrNull()
        assertTrue(e is IllegalArgumentException)
        assertTrue(
            (e as IllegalArgumentException).message!!.contains("feat_dim=128"))
    }

    @Test
    fun `a non-positive declared feat_dim is rejected on every exempt path`() {
        // Corrupt is corrupt: the exemptions only cover POSITIVE declared
        // dimensions the engine will actually honor.
        for (streaming in listOf(true, false)) {
            val e = runCatching {
                ImportMetadataValueGate.check(
                    ModelFamily.TRANSDUCER, "nemo_transducer", noMissing,
                    vocab, "0", null,
                    streaming = streaming, modelTypeMetadata = "EncDecRNNTBPEModel",
                    metadataRoleFile = "encoder.int8.onnx")
            }.exceptionOrNull()
            assertTrue(e is IllegalArgumentException)
            assertTrue(
                (e as IllegalArgumentException).message!!.contains("feat_dim=0"))
        }
    }

    @Test
    fun `a clean family-matching export is unaffected`() {
        ImportMetadataValueGate.check(
            ModelFamily.TRANSDUCER, "", noMissing, vocab, "80", null,
            streaming = true, modelTypeMetadata = "zipformer2",
            metadataRoleFile = "encoder.int8.onnx")
        // Absent feat_dim stays fail-open everywhere (the TASK-1119 rule).
        ImportMetadataValueGate.check(
            ModelFamily.TRANSDUCER, "", noMissing, vocab, null, null,
            streaming = false, modelTypeMetadata = null,
            metadataRoleFile = "encoder.int8.onnx")
    }
}
