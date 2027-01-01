package com.antivocale.app.transcription

import com.antivocale.app.data.ExternalModelRecord
import com.antivocale.app.data.ExternalModelSource
import com.antivocale.app.data.FilePin
import com.antivocale.app.data.ModelFamily
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotNull
import org.junit.Assert.fail
import org.junit.Test

/**
 * Family support table tests (plan v2b Tasks 4-7): one suite per support object,
 * covering role planning (including the real-world export namings), metadata
 * routing, and sherpa config construction.
 */
class ModelFamilySupportTest {

    private fun record(
        family: ModelFamily,
        modelType: String = "",
        languages: List<String> = emptyList(),
        options: Map<String, String> = emptyMap(),
    ) = ExternalModelRecord(
        id = "abc123", displayName = "test", dir = "/models/external/test-abc123",
        family = family, modelType = modelType, languages = languages,
        source = ExternalModelSource.LOCAL, sourceUrl = null,
        files = emptyMap(), sizeBytes = 0L, importedAt = 0L, options = options,
    )

    // ---- Shared family/modelType rules (single definition: defaultModelType/isValidModelType) ----

    @Test
    fun `featureDim is 128 for canary and 80 for every other family`() {
        // The recognizer's FeatureConfig derives from this: canary's encoder
        // expects 128 mel bands (feat_dim metadata); feeding the historical 80
        // fails the native load or decodes garbage (TASK-408 research pass).
        assertEquals(128, CanarySupport.featureDim)
        assertEquals(80, TransducerSupport.featureDim)
        assertEquals(80, WhisperSupport.featureDim)
        assertEquals(80, CtcSupport.featureDim)
        assertEquals(80, SenseVoiceSupport.featureDim)
        // GH #89 families: both ship 80 bands (dolphin's 80-dim override is native-side).
        assertEquals(80, MoonshineSupport.featureDim)
        assertEquals(80, DolphinSupport.featureDim)
    }

    @Test
    fun `defaultModelType maps every family, CTC to null`() {
        assertEquals("nemo_transducer", ModelFamilySupport.defaultModelType(ModelFamily.TRANSDUCER))
        assertEquals("", ModelFamilySupport.defaultModelType(ModelFamily.WHISPER))
        assertEquals("", ModelFamilySupport.defaultModelType(ModelFamily.SENSE_VOICE))
        assertEquals("", ModelFamilySupport.defaultModelType(ModelFamily.CANARY))
        assertNull(ModelFamilySupport.defaultModelType(ModelFamily.CTC))
        // GH #89 families take the blank-string default (whisper/sense_voice class).
        assertEquals("", ModelFamilySupport.defaultModelType(ModelFamily.MOONSHINE))
        assertEquals("", ModelFamilySupport.defaultModelType(ModelFamily.DOLPHIN))
    }

    @Test
    fun `isValidModelType accepts family-valid values and rejects the rest`() {
        assertTrue(ModelFamilySupport.isValidModelType(ModelFamily.TRANSDUCER, "nemo_transducer"))
        assertTrue(ModelFamilySupport.isValidModelType(ModelFamily.TRANSDUCER, "conformer_transducer"))
        assertTrue(ModelFamilySupport.isValidModelType(ModelFamily.TRANSDUCER, ""))
        assertFalse(ModelFamilySupport.isValidModelType(ModelFamily.TRANSDUCER, "nemo_ctc"))

        assertTrue(ModelFamilySupport.isValidModelType(ModelFamily.CTC, "nemo_ctc"))
        assertTrue(ModelFamilySupport.isValidModelType(ModelFamily.CTC, "zipformer_ctc"))
        // TASK-635: Meta omnilingual CTC (dedicated sherpa config field).
        assertTrue(ModelFamilySupport.isValidModelType(ModelFamily.CTC, "omnilingual_ctc"))
        // TASK-667: FunASR paraformer joins the CTC family's modelType set.
        assertTrue(ModelFamilySupport.isValidModelType(ModelFamily.CTC, "paraformer"))
        assertFalse(ModelFamilySupport.isValidModelType(ModelFamily.CTC, ""))
        assertFalse(ModelFamilySupport.isValidModelType(ModelFamily.CTC, "nemo_transducer"))

        assertTrue(ModelFamilySupport.isValidModelType(ModelFamily.WHISPER, ""))
        assertFalse(ModelFamilySupport.isValidModelType(ModelFamily.WHISPER, "whisper"))
        assertTrue(ModelFamilySupport.isValidModelType(ModelFamily.SENSE_VOICE, ""))
        assertFalse(ModelFamilySupport.isValidModelType(ModelFamily.SENSE_VOICE, "sense_voice"))
        assertTrue(ModelFamilySupport.isValidModelType(ModelFamily.CANARY, ""))
        assertFalse(ModelFamilySupport.isValidModelType(ModelFamily.CANARY, "nemo_transducer"))
        // GH #89 families: blank only, like whisper/sense_voice.
        assertTrue(ModelFamilySupport.isValidModelType(ModelFamily.MOONSHINE, ""))
        assertFalse(ModelFamilySupport.isValidModelType(ModelFamily.MOONSHINE, "nemo_transducer"))
        assertTrue(ModelFamilySupport.isValidModelType(ModelFamily.DOLPHIN, ""))
    }

    // ---- TASK-408: CanarySupport ----

    @Test
    fun `canary plan maps encoder decoder tokens and ignores a bystander joiner`() {
        val plan = CanarySupport.buildCopyPlan(
            listOf("encoder.int8.onnx", "decoder.int8.onnx", "tokens.txt"))
        assertEquals(
            mapOf(
                "encoder.int8.onnx" to "encoder.int8.onnx",
                "decoder.int8.onnx" to "decoder.int8.onnx",
                "tokens.txt" to "tokens.txt",
            ),
            plan,
        )
        // a joiner elsewhere in the folder never entered canary role matching (the
        // whisper semantics: a parent directory holding several models is legal);
        // family mismatches are caught by the model_type VALUE check instead.
        val multiModelFolder = CanarySupport.buildCopyPlan(
            listOf("encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt"))
        assertNotNull(multiModelFolder)
        assertEquals("tokens.txt", multiModelFolder!!["tokens.txt"])
    }

    @Test
    fun `canary metadata validation accepts only EncDecMultiTaskModel`() {
        // null (missing key) stays with the key-presence chain; the canary value passes
        CanarySupport.validateImportedModel("EncDecMultiTaskModel")
        CanarySupport.validateImportedModel(null)
        try {
            CanarySupport.validateImportedModel("whisper")
            fail("a whisper encoder must not pass canary validation")
        } catch (e: IllegalArgumentException) {
        }
    }

    @Test
    fun `canary model config conditions the recognizer on the chosen language`() {
        val record = this.record(ModelFamily.CANARY, languages = listOf("de"))
        val config = CanarySupport.buildModelConfig(record, numThreads = 4, provider = "cpu")
        assertEquals("de", config.canary.srcLang)
        assertEquals("de", config.canary.tgtLang)
        assertEquals("canary", config.modelType)
        // no languages, no option: the sherpa default en
        val bare = record.copy(languages = emptyList())
        assertEquals("en", CanarySupport.buildModelConfig(bare, 4, "cpu").canary.srcLang)
        // the import-time option wins over the record languages
        val opted = record.copy(options = mapOf(ModelFamilySupport.OPTION_CANARY_LANGUAGE to "fr"))
        assertEquals("fr", CanarySupport.buildModelConfig(opted, 4, "cpu").canary.srcLang)
    }

    /**
     * TASK-1409 B2 (review residual 4): a multi-language record with no
     * option must not fall past its own declared languages onto the en
     * floor, and a regional declaration reduces to the two-letter base the
     * recognizer's ParseCanaryLang reads.
     */
    @Test
    fun `canary default picks en when declared else the first declared, reduced to the base`() {
        // Multi-language without en: the FIRST declared language answers
        // (the singleOrNull ladder used to answer en here, a language this
        // record never declared).
        val multi = record(ModelFamily.CANARY, languages = listOf("pt-BR", "es"))
        assertEquals("pt", CanarySupport.buildModelConfig(multi, 4, "cpu").canary.srcLang)
        // Multi-language WITH en: en wins over declaration order.
        val withEn = record(ModelFamily.CANARY, languages = listOf("de", "en-US", "fr"))
        assertEquals("en", CanarySupport.buildModelConfig(withEn, 4, "cpu").canary.srcLang)
        // A single regional declaration reduces like a pin would (pt-BR -> pt;
        // the raw spelling degraded to en inside the engine).
        val single = record(ModelFamily.CANARY, languages = listOf("pt-BR"))
        assertEquals("pt", CanarySupport.buildModelConfig(single, 4, "cpu").canary.srcLang)
    }

    // ---- Moonshine / Dolphin (GH #89 light-models families) ----

    @Test
    fun `moonshine v2 plan maps the ort pair and tokens`() {
        val files = listOf("encoder_model.ort", "decoder_model_merged.ort", "tokens.txt", "README.md")
        val plan = MoonshineSupport.buildCopyPlan(files)!!
        assertEquals(
            listOf("encoder_model.ort", "decoder_model_merged.ort", "tokens.txt"),
            plan.keys.toList())
        // v2 presence narrows the load-time roles to exactly that generation
        assertEquals(
            listOf("encoder_model.ort", "decoder_model_merged.ort", "tokens.txt"),
            MoonshineSupport.requiredRolesFor(files))
    }

    @Test
    fun `moonshine v1 plan maps the four onnx roles and rejects a v2-only set`() {
        val files = listOf(
            "preprocess.onnx", "encode.int8.onnx",
            "uncached_decode.int8.onnx", "cached_decode.int8.onnx", "tokens.txt")
        val plan = MoonshineSupport.buildCopyPlan(files)!!
        assertEquals(5, plan.size)
        assertNull(MoonshineSupport.buildCopyPlan(listOf("encoder_model.ort", "tokens.txt")))
    }

    @Test
    fun `moonshine model config picks the generation by the files on disk`() {
        val v1 = record(ModelFamily.MOONSHINE).copy(
            files = mapOf(
                "preprocess.onnx" to FilePin("a", true),
                "encode.int8.onnx" to FilePin("b", true),
                "uncached_decode.int8.onnx" to FilePin("c", true),
                "cached_decode.int8.onnx" to FilePin("d", true),
                "tokens.txt" to FilePin("e", true),
            ))
        val configV1 = MoonshineSupport.buildModelConfig(v1, numThreads = 2, provider = "cpu")
        assertEquals("", configV1.moonshine.mergedDecoder)
        assertNotEquals("", configV1.moonshine.preprocessor)
        assertEquals("tokens.txt", configV1.tokens.substringAfterLast('/'))
        // v2 branch: the record dir really carries the .ort pair
        val dir = java.nio.file.Files.createTempDirectory("moonshine").toFile()
        try {
            java.io.File(dir, "encoder_model.ort").writeBytes(byteArrayOf(1))
            val configV2 = MoonshineSupport.buildModelConfig(
                v1.copy(
                    dir = dir.absolutePath,
                    files = mapOf(
                        "encoder_model.ort" to FilePin("a", true),
                        "decoder_model_merged.ort" to FilePin("b", true),
                        "tokens.txt" to FilePin("c", true),
                    )), numThreads = 2, provider = "cpu")
            assertNotEquals("", configV2.moonshine.mergedDecoder)
            assertEquals("", configV2.moonshine.preprocessor)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `dolphin plan maps model and tokens and shares the sense-voice shape`() {
        val files = listOf("model.int8.onnx", "tokens.txt")
        val plan = DolphinSupport.buildCopyPlan(files)!!
        assertEquals(listOf(DolphinSupport.CANONICAL_MODEL, "tokens.txt"), plan.keys.toList())
        val config = DolphinSupport.buildModelConfig(
            record(ModelFamily.DOLPHIN), numThreads = 2, provider = "cpu")
        assertEquals("model.int8.onnx", config.dolphin.model.substringAfterLast('/'))
        assertNull(DolphinSupport.valueMetadataKey())
    }

    // ---- Task 4: TransducerSupport (behavior moved verbatim from the importer) ----

    @Test
    fun `transducer plan maps roles by keyword and rejects missing roles`() {
        val support = ModelFamilySupport.forFamily(ModelFamily.TRANSDUCER)
        val plan = support.buildCopyPlan(listOf("gigaam_encoder_int8.onnx", "decoder.onnx", "joiner.onnx", "tokens.txt"))
        assertEquals("gigaam_encoder_int8.onnx", plan!!["encoder.int8.onnx"])
        assertEquals("decoder.onnx", plan["decoder.int8.onnx"])
        assertEquals("joiner.onnx", plan["joiner.int8.onnx"])
        assertEquals("tokens.txt", plan["tokens.txt"])

        assertNull(support.buildCopyPlan(listOf("tokens.txt")))
        assertNull(support.buildCopyPlan(emptyList()))
    }

    @Test
    fun `transducer plan accepts gigaam joint naming and rnnt-hinted vocab`() {
        val support = ModelFamilySupport.forFamily(ModelFamily.TRANSDUCER)
        val gigaam = support.buildCopyPlan(listOf(
            "gigaam_v3_e2e_rnnt_encoder_int8.onnx",
            "gigaam_v3_e2e_rnnt_decoder.onnx",
            "gigaam_v3_e2e_rnnt_joint.onnx",
            "gigaam_v3_e2e_rnnt_tokens.txt",
        ))
        assertEquals("gigaam_v3_e2e_rnnt_joint.onnx", gigaam!!["joiner.int8.onnx"])

        val istupakov = support.buildCopyPlan(listOf(
            "v3_e2e_rnnt_encoder.int8.onnx",
            "v3_e2e_rnnt_decoder.int8.onnx",
            "v3_e2e_rnnt_joint.int8.onnx",
            "v3_e2e_rnnt_vocab.txt",
        ))
        assertEquals("v3_e2e_rnnt_vocab.txt", istupakov!!["tokens.txt"])
    }

    @Test
    fun `transducer metadata routing delegates to the sherpa rule`() {
        val support = ModelFamilySupport.forFamily(ModelFamily.TRANSDUCER)
        assertEquals("encoder.int8.onnx", support.metadataFileRole())
        assertEquals(listOf("vocab_size", "subsampling_factor", "model_type"), support.metadataKeys("nemo_transducer"))
        // TASK-667 (device-found): plain zipformers carry no encoder metadata
        // and their loader reads none; "" demands nothing.
        assertEquals(emptyList<String>(), support.metadataKeys(""))
    }

    @Test
    fun `transducer metadata value gate rejects implausible vocab_size`() {
        // TASK-481: key presence was defeated by a hand-patched encoder; the
        // value must now be a plausible vocabulary size.
        TransducerSupport.validateImportedModel(null)   // absent key: presence chain handles it
        TransducerSupport.validateImportedModel("500")  // plausible: passes

        listOf("0", "1", "-3", "abc", "500.0").forEach { fake ->
            val e = assertThrows(IllegalArgumentException::class.java) {
                TransducerSupport.validateImportedModel(fake)
            }
            assertTrue("message names the value and the cure: ${e.message}",
                e.message!!.contains("vocab_size") && e.message!!.contains("offline"))
        }
    }

    @Test
    fun `transducer requiredRoles lists the four canonical files`() {
        assertEquals(
            listOf("encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt"),
            ModelFamilySupport.forFamily(ModelFamily.TRANSDUCER).requiredRoles(),
        )
    }

    @Test
    fun `transducer model config mirrors the external engine block`() {
        val config = ModelFamilySupport.forFamily(ModelFamily.TRANSDUCER)
            .buildModelConfig(record(ModelFamily.TRANSDUCER, modelType = "nemo_transducer"), numThreads = 4, provider = "cpu")
        assertEquals("/models/external/test-abc123/encoder.int8.onnx", config.transducer.encoder)
        assertEquals("/models/external/test-abc123/decoder.int8.onnx", config.transducer.decoder)
        assertEquals("/models/external/test-abc123/joiner.int8.onnx", config.transducer.joiner)
        assertEquals("/models/external/test-abc123/tokens.txt", config.tokens)
        assertEquals("nemo_transducer", config.modelType)
        assertEquals(4, config.numThreads)
        assertEquals("cpu", config.provider)
    }

    // ---- Task 5: WhisperSupport ----

    @Test
    fun `whisper plan maps encoder decoder tokens and rejects joiner files`() {
        val support = ModelFamilySupport.forFamily(ModelFamily.WHISPER)
        val plan = support.buildCopyPlan(listOf("base-encoder.int8.onnx", "base-decoder.int8.onnx", "base-tokens.txt"))
        assertEquals("base-encoder.int8.onnx", plan!!["encoder.int8.onnx"])
        assertEquals("base-decoder.int8.onnx", plan["decoder.int8.onnx"])
        assertEquals("base-tokens.txt", plan["tokens.txt"])
        assertNull(support.buildCopyPlan(listOf("encoder.onnx", "decoder.onnx")))
    }

    @Test
    fun `whisper plan ignores a transducer joiner from a multi-model folder`() {
        // A parent SAF folder legitimately holding several models (here a whisper
        // pair plus a full transducer set) must still import as Whisper: the joiner
        // never entered whisper role matching, so the discriminator must not fire.
        val support = ModelFamilySupport.forFamily(ModelFamily.WHISPER)
        val plan = support.buildCopyPlan(listOf(
            "whisper-encoder.onnx",
            "whisper-decoder.onnx",
            "whisper-tokens.txt",
            "rnnt_encoder.int8.onnx",
            "rnnt_decoder.int8.onnx",
            "rnnt_joint.int8.onnx",
            "rnnt_tokens.txt",
        ))
        assertEquals("whisper-encoder.onnx", plan!!["encoder.int8.onnx"])
        assertEquals("whisper-decoder.onnx", plan["decoder.int8.onnx"])
        assertEquals("whisper-tokens.txt", plan["tokens.txt"])
    }

    @Test
    fun `whisper import config leaves sherpa token timestamps off`() {
        // The built-in engine enables them (SherpaBackend); arbitrary imports
        // stay on the untimed path: a mismatched-attention export would pad
        // trailing tokens with the last timestamp and persist wrong timing.
        val config = WhisperSupport.buildModelConfig(
            record(ModelFamily.WHISPER, languages = listOf("it")),
            numThreads = 4, provider = "cpu", languageOverride = "")
        assertTrue(config.whisper?.enableTokenTimestamps != true)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `whisper plan rejects a joiner-like file that entered role matching`() {
        val support = ModelFamilySupport.forFamily(ModelFamily.WHISPER)
        // The encoder candidate itself is joint-named: it entered encoder role
        // matching, so the discriminator fires.
        support.buildCopyPlan(listOf("encoder_joint.onnx", "decoder.onnx", "tokens.txt"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `whisper plan rejects a pure transducer set`() {
        // The model_type metadata check cannot catch this (NeMo transducer
        // encoders also carry model_type; the check is key-presence, not value),
        // so the copy plan itself must reject the mismatch.
        ModelFamilySupport.forFamily(ModelFamily.WHISPER).buildCopyPlan(listOf(
            "rnnt_encoder.onnx", "rnnt_decoder.onnx", "rnnt_joint.onnx", "rnnt_tokens.txt"))
    }

    @Test
    fun `whisper validation rejects a generic-named transducer encoder by model_type value`() {
        val support = ModelFamilySupport.forFamily(ModelFamily.WHISPER)
        // Generic names defeat the plan discriminators, so the copy plan itself
        // succeeds and the metadata VALUE check must catch the mismatch: whisper
        // encoders carry model_type "whisper-*"; NeMo transducer encoders carry a
        // model_type KEY with a non-whisper value (key-presence cannot tell them apart).
        val plan = support.buildCopyPlan(listOf("encoder.onnx", "decoder.onnx", "tokens.txt"))
        assertEquals("encoder.onnx", plan!!["encoder.int8.onnx"])

        val nemoEncoder = java.io.File.createTempFile("nemo-encoder", ".onnx")
        nemoEncoder.deleteOnExit()
        nemoEncoder.writeBytes("model_type".toByteArray() +
            byteArrayOf(0x12, 0x12) + "EncDecRNNTBPEModel".toByteArray())
        try {
            support.validateImportedModel(SherpaBackend.onnxMetadataValue(nemoEncoder, "model_type"))
            throw AssertionError("expected IllegalArgumentException for a non-whisper model_type value")
        } catch (e: IllegalArgumentException) {
            // expected
        }

        val whisperEncoder = java.io.File.createTempFile("whisper-encoder", ".onnx")
        whisperEncoder.deleteOnExit()
        whisperEncoder.writeBytes("model_type".toByteArray() +
            byteArrayOf(0x12, 0x0c) + "whisper-base".toByteArray())
        support.validateImportedModel(SherpaBackend.onnxMetadataValue(whisperEncoder, "model_type"))

        // Missing key stays with the key-presence chain: no value, no verdict.
        val bare = java.io.File.createTempFile("bare", ".onnx")
        bare.deleteOnExit()
        bare.writeBytes("vocab_size".toByteArray() + byteArrayOf(0x12, 0x02) + "42".toByteArray())
        support.validateImportedModel(SherpaBackend.onnxMetadataValue(bare, "model_type"))
    }

    @Test
    fun `whisper plan prefers non-rnnt candidates regardless of listing order`() {
        val support = ModelFamilySupport.forFamily(ModelFamily.WHISPER)
        val whisperFirst = listOf(
            "whisper-encoder.onnx", "whisper-decoder.onnx", "whisper-tokens.txt",
            "rnnt_encoder.int8.onnx", "rnnt_decoder.int8.onnx", "rnnt_joint.int8.onnx", "rnnt_tokens.txt")
        val rnntFirst = whisperFirst.reversed()
        for (listing in listOf(whisperFirst, rnntFirst)) {
            val plan = support.buildCopyPlan(listing)!!
            assertEquals("whisper-encoder.onnx", plan["encoder.int8.onnx"])
            assertEquals("whisper-decoder.onnx", plan["decoder.int8.onnx"])
            assertEquals("whisper-tokens.txt", plan["tokens.txt"])
        }
    }

    @Test
    fun `whisper requiredRoles lists encoder decoder and tokens`() {
        assertEquals(
            listOf("encoder.int8.onnx", "decoder.int8.onnx", "tokens.txt"),
            ModelFamilySupport.forFamily(ModelFamily.WHISPER).requiredRoles(),
        )
    }

    @Test
    fun `whisper metadata routing points at encoder and checks model_type`() {
        val support = ModelFamilySupport.forFamily(ModelFamily.WHISPER)
        assertEquals("encoder.int8.onnx", support.metadataFileRole())
        assertEquals(listOf("model_type"), support.metadataKeys(""))
    }

    @Test
    fun `whisper model config builds OfflineWhisperModelConfig with language and task`() {
        val config = ModelFamilySupport.forFamily(ModelFamily.WHISPER)
            .buildModelConfig(
                record(ModelFamily.WHISPER, options = mapOf("whisper.language" to "it")),
                numThreads = 4, provider = "cpu",
            )
        assertEquals("/models/external/test-abc123/encoder.int8.onnx", config.whisper.encoder)
        assertEquals("/models/external/test-abc123/decoder.int8.onnx", config.whisper.decoder)
        // tokens must be set even though the whisper sub-config takes no tokens
        // path: without it native validation rejects the config on device (TASK-332)
        assertEquals("/models/external/test-abc123/tokens.txt", config.tokens)
        assertEquals("it", config.whisper.language)
        assertEquals("transcribe", config.whisper.task)
        assertEquals("whisper", config.modelType)
        assertEquals(4, config.numThreads)
        assertEquals("cpu", config.provider)
    }

    @Test
    fun `whisper language defaults to the option, else the single declared language, else detection`() {
        val support = ModelFamilySupport.forFamily(ModelFamily.WHISPER)
        // No option, no record language -> empty (auto)
        val autoConfig = support.buildModelConfig(record(ModelFamily.WHISPER), numThreads = 1, provider = "cpu")
        assertEquals("", autoConfig.whisper.language)

        // B1-fix4 (review rule 1): no option and MANY declared languages
        // (whisper-tiny ships 94 in alphabetical order) -> detection, never
        // "the first of many" (the old default forced the tiny export to
        // Afrikaans in auto).
        val manyConfig = support.buildModelConfig(
            record(ModelFamily.WHISPER, languages = listOf("af", "am", "ar")), numThreads = 1, provider = "cpu")
        assertEquals("", manyConfig.whisper.language)

        // No option, EXACTLY ONE declared language -> that language (a
        // single-language record blocks pins like the forced variants).
        val langConfig = support.buildModelConfig(
            record(ModelFamily.WHISPER, languages = listOf("ar")), numThreads = 1, provider = "cpu")
        assertEquals("ar", langConfig.whisper.language)

        // Option overrides record language
        val optConfig = support.buildModelConfig(
            record(ModelFamily.WHISPER, languages = listOf("ar"), options = mapOf("whisper.language" to "en")),
            numThreads = 1, provider = "cpu")
        assertEquals("en", optConfig.whisper.language)
    }

    // ---- Task 6: CtcSupport ----

    @Test
    fun `ctc plan maps encoder and tokens`() {
        val support = ModelFamilySupport.forFamily(ModelFamily.CTC)
        val plan = support.buildCopyPlan(listOf("v3_ctc.int8.onnx", "v3_e2e_ctc_vocab.txt"))
        assertEquals("v3_ctc.int8.onnx", plan!!["encoder.int8.onnx"])
        assertEquals("v3_e2e_ctc_vocab.txt", plan["tokens.txt"])
        assertNull(support.buildCopyPlan(listOf("encoder.onnx")))
    }

    @Test
    fun `ctc plan picks ctc-hinted vocab over rnnt-hinted in mixed pool`() {
        val support = ModelFamilySupport.forFamily(ModelFamily.CTC)
        // istupakov repo ships both v3_e2e_rnnt_vocab.txt and v3_e2e_ctc_vocab.txt
        val plan = support.buildCopyPlan(listOf(
            "v3_ctc.int8.onnx",
            "v3_e2e_ctc_vocab.txt",
            "v3_e2e_rnnt_vocab.txt",
        ))
        assertEquals("v3_e2e_ctc_vocab.txt", plan!!["tokens.txt"])
    }

    @Test
    fun `ctc plan ignores a transducer set from a multi-model folder`() {
        // The istupakov-style parent folder ships CTC and RNNT variants together:
        // the joiner never entered CTC role matching (the rnnt encoder is only
        // deprioritized, never selected here), so the import must succeed.
        val support = ModelFamilySupport.forFamily(ModelFamily.CTC)
        val plan = support.buildCopyPlan(listOf(
            "v3_e2e_ctc_vocab.txt",
            "v3_e2e_rnnt_encoder.int8.onnx",
            "v3_e2e_rnnt_decoder.int8.onnx",
            "v3_e2e_rnnt_joint.int8.onnx",
            "v3_e2e_rnnt_vocab.txt",
            "v3_ctc.int8.onnx",
        ))
        assertEquals("v3_ctc.int8.onnx", plan!!["encoder.int8.onnx"])
        assertEquals("v3_e2e_ctc_vocab.txt", plan["tokens.txt"])
    }

    @Test(expected = IllegalArgumentException::class)
    fun `ctc plan rejects a joiner-like file that entered role matching`() {
        val support = ModelFamilySupport.forFamily(ModelFamily.CTC)
        // No encoder-keyword file exists, so the fallback tier considers every
        // .onnx: the joiner entered encoder role matching and must be rejected.
        support.buildCopyPlan(listOf("joiner.onnx", "tokens.txt"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `ctc plan rejects a pure transducer set`() {
        // Only rnnt-hinted candidates exist: the rnnt encoder would win the
        // keyword fallback and the import-time metadata check is a no-op for CTC
        // (metadataKeys is empty), so the copy plan itself must reject it.
        ModelFamilySupport.forFamily(ModelFamily.CTC).buildCopyPlan(listOf(
            "rnnt_encoder.onnx", "rnnt_decoder.onnx", "rnnt_joint.onnx", "rnnt_tokens.txt"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `ctc plan rejects a generic-named pure transducer set`() {
        // sherpa-canonical generic names carry no rnnt hint; the joiner in the
        // pool plus a non-ctc-hinted selected encoder is the tell.
        ModelFamilySupport.forFamily(ModelFamily.CTC).buildCopyPlan(listOf(
            "encoder.onnx", "decoder.onnx", "joiner.onnx", "tokens.txt"))
    }

    @Test
    fun `ctc requiredRoles lists encoder and tokens`() {
        assertEquals(
            listOf("encoder.int8.onnx", "tokens.txt"),
            ModelFamilySupport.forFamily(ModelFamily.CTC).requiredRoles(),
        )
    }

    @Test
    fun `ctc metadata routing returns empty keys`() {
        val support = ModelFamilySupport.forFamily(ModelFamily.CTC)
        assertEquals("encoder.int8.onnx", support.metadataFileRole())
        assertEquals(emptyList<String>(), support.metadataKeys(""))
    }

    @Test
    fun `ctc nemo model config builds OfflineNemoEncDecCtcModelConfig`() {
        val config = ModelFamilySupport.forFamily(ModelFamily.CTC)
            .buildModelConfig(record(ModelFamily.CTC, modelType = "nemo_ctc"), numThreads = 4, provider = "cpu")
        assertEquals("/models/external/test-abc123/encoder.int8.onnx", config.nemo.model)
        assertEquals("nemo_ctc", config.modelType)
        assertEquals(4, config.numThreads)
        assertEquals("cpu", config.provider)
    }

    @Test
    fun `ctc zipformer model config builds OfflineZipformerCtcModelConfig`() {
        val config = ModelFamilySupport.forFamily(ModelFamily.CTC)
            .buildModelConfig(record(ModelFamily.CTC, modelType = "zipformer_ctc"), numThreads = 2, provider = "nnpapi")
        assertEquals("/models/external/test-abc123/encoder.int8.onnx", config.zipformerCtc.model)
        assertEquals("zipformer_ctc", config.modelType)
    }

    @Test
    fun `ctc omnilingual model config builds OfflineOmnilingualAsrCtcModelConfig`() {
        // Mirrors sherpa's from_omnilingual_asr_ctc: dedicated config field,
        // empty model_type (TASK-635: the device pass proved the generic
        // nemo_ctc path crashes the process on this model class).
        val config = ModelFamilySupport.forFamily(ModelFamily.CTC)
            .buildModelConfig(record(ModelFamily.CTC, modelType = "omnilingual_ctc"), numThreads = 2, provider = "cpu")
        assertEquals("/models/external/test-abc123/encoder.int8.onnx", config.omnilingual.model)
        assertEquals("", config.modelType)
    }

    @Test
    fun `ctc paraformer model config builds OfflineParaformerModelConfig`() {
        // TASK-667: the vocaphone paraformer-zh-small export (model+tokens,
        // CTC file shape) routes through the dedicated sherpa config field;
        // desktop-decoded clean zh through the identical from_paraformer
        // config shape on the pinned 1.13.8.
        val config = ModelFamilySupport.forFamily(ModelFamily.CTC)
            .buildModelConfig(record(ModelFamily.CTC, modelType = "paraformer"), numThreads = 2, provider = "cpu")
        assertEquals("/models/external/test-abc123/encoder.int8.onnx", config.paraformer.model)
        assertEquals("paraformer", config.modelType)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `ctc buildModelConfig rejects unknown modelType`() {
        ModelFamilySupport.forFamily(ModelFamily.CTC)
            .buildModelConfig(record(ModelFamily.CTC, modelType = "bad_type"), numThreads = 1, provider = "cpu")
    }

    // ---- Task 7: SenseVoiceSupport ----

    @Test
    fun `sensevoice plan maps model and tokens`() {
        val support = ModelFamilySupport.forFamily(ModelFamily.SENSE_VOICE)
        val plan = support.buildCopyPlan(listOf("sense_voice.onnx", "tokens.txt"))
        assertEquals("sense_voice.onnx", plan!!["model.int8.onnx"])
        assertEquals("tokens.txt", plan["tokens.txt"])
        assertNull(support.buildCopyPlan(listOf("tokens.txt")))
    }

    @Test
    fun `sensevoice plan accepts sherpa canonical model source names`() {
        val support = ModelFamilySupport.forFamily(ModelFamily.SENSE_VOICE)
        // sherpa SenseVoice repos ship the acoustic model as model.onnx or
        // model.int8.onnx: both must match the model role.
        val quantized = support.buildCopyPlan(listOf("model.int8.onnx", "tokens.txt"))
        assertEquals("model.int8.onnx", quantized!!["model.int8.onnx"])
        val plain = support.buildCopyPlan(listOf("model.onnx", "tokens.txt"))
        assertEquals("model.onnx", plain!!["model.int8.onnx"])
    }

    @Test
    fun `sensevoice model keyword does not match encoder files`() {
        val support = ModelFamilySupport.forFamily(ModelFamily.SENSE_VOICE)
        // If only an encoder .onnx is present (no sense_voice/model keyword), plan is null.
        assertNull(support.buildCopyPlan(listOf("encoder.int8.onnx", "tokens.txt")))
    }

    @Test
    fun `sensevoice requiredRoles lists model and tokens`() {
        assertEquals(
            listOf("model.int8.onnx", "tokens.txt"),
            ModelFamilySupport.forFamily(ModelFamily.SENSE_VOICE).requiredRoles(),
        )
    }

    @Test
    fun `sensevoice metadata routing points at model file`() {
        val support = ModelFamilySupport.forFamily(ModelFamily.SENSE_VOICE)
        assertEquals("model.int8.onnx", support.metadataFileRole())
        assertEquals(emptyList<String>(), support.metadataKeys(""))
    }

    @Test
    fun `sensevoice model config builds OfflineSenseVoiceModelConfig`() {
        val config = ModelFamilySupport.forFamily(ModelFamily.SENSE_VOICE)
            .buildModelConfig(
                record(ModelFamily.SENSE_VOICE, options = mapOf("sensevoice.language" to "zh", "sensevoice.itn" to "true")),
                numThreads = 4, provider = "cpu",
            )
        assertEquals("/models/external/test-abc123/model.int8.onnx", config.senseVoice.model)
        assertEquals("zh", config.senseVoice.language)
        assertEquals(true, config.senseVoice.useInverseTextNormalization)
        assertEquals("sense_voice", config.modelType)
        assertEquals(4, config.numThreads)
        assertEquals("cpu", config.provider)
    }

    @Test
    fun `sensevoice language defaults to empty and itn defaults to false`() {
        val support = ModelFamilySupport.forFamily(ModelFamily.SENSE_VOICE)
        val config = support.buildModelConfig(record(ModelFamily.SENSE_VOICE), numThreads = 1, provider = "cpu")
        assertEquals("", config.senseVoice.language)
        assertEquals(false, config.senseVoice.useInverseTextNormalization)
    }

    @Test
    fun `sensevoice itn parses true and 1 as enabled`() {
        val support = ModelFamilySupport.forFamily(ModelFamily.SENSE_VOICE)
        val trueConfig = support.buildModelConfig(
            record(ModelFamily.SENSE_VOICE, options = mapOf("sensevoice.itn" to "true")), numThreads = 1, provider = "cpu")
        assertEquals(true, trueConfig.senseVoice.useInverseTextNormalization)

        val oneConfig = support.buildModelConfig(
            record(ModelFamily.SENSE_VOICE, options = mapOf("sensevoice.itn" to "1")), numThreads = 1, provider = "cpu")
        assertEquals(true, oneConfig.senseVoice.useInverseTextNormalization)

        val falseConfig = support.buildModelConfig(
            record(ModelFamily.SENSE_VOICE, options = mapOf("sensevoice.itn" to "0")), numThreads = 1, provider = "cpu")
        assertEquals(false, falseConfig.senseVoice.useInverseTextNormalization)
    }

    @Test
    fun `family chunk caps`() {
        // MOONSHINE's 30 (TASK-621, closed as moot): the old 8 guarded
        // against sherpa's mask-length bug (k2-fsa#3975, PR #3976), fixed in
        // the v2.0.0 pin and verified uncapped on the harness (uk_008 20.4s
        // + tiled 21s/30s probes, all full text; RESULTS.md 2026-10-24).
        assertEquals(30, ExternalSherpaBackend.familyChunkCapSeconds(ModelFamily.MOONSHINE, streaming = false))
        // TASK-718: 29, under sherpa's 29.5s whisper decode cap (30 dropped ~0.48s/window).
        assertEquals(29, ExternalSherpaBackend.familyChunkCapSeconds(ModelFamily.WHISPER, streaming = false))
        assertEquals(10, ExternalSherpaBackend.familyChunkCapSeconds(ModelFamily.CANARY, streaming = false))
        // TASK-1118: the old null else-branch is gone. Offline transducer
        // mirrors the built-in Parakeet entry (models_catalog.json id
        // "sherpa-onnx", chunkDurationSeconds 60); CTC mirrors built-in
        // GigaAM v3 (id "gigaam", 30); SenseVoice and Dolphin take the same
        // 30s single-pass default.
        assertEquals(60, ExternalSherpaBackend.familyChunkCapSeconds(ModelFamily.TRANSDUCER, streaming = false))
        assertEquals(30, ExternalSherpaBackend.familyChunkCapSeconds(ModelFamily.CTC, streaming = false))
        assertEquals(30, ExternalSherpaBackend.familyChunkCapSeconds(ModelFamily.SENSE_VOICE, streaming = false))
        assertEquals(30, ExternalSherpaBackend.familyChunkCapSeconds(ModelFamily.DOLPHIN, streaming = false))
        // TASK-1118: a streaming transducer batches at the 30s granularity
        // (null once fell back to the whole-file path, whose heap ceiling
        // refused long audio).
        assertEquals(30, ExternalSherpaBackend.familyChunkCapSeconds(ModelFamily.TRANSDUCER, streaming = true))
    }
}
