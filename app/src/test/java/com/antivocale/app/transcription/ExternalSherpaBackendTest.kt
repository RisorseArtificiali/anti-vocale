package com.antivocale.app.transcription

import com.antivocale.app.data.ExternalModelRecord
import com.antivocale.app.data.ExternalModelSource
import com.antivocale.app.data.ModelFamily
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Family-dispatch tests for the external-models engine (TASK-331): initialize
 * routes through [ModelFamilySupport], so missing-file and metadata failures
 * name the roles of the record's OWN family, not the hardcoded transducer set.
 * A real OfflineRecognizer cannot be constructed on the JVM, so these tests assert
 * the pre-native failure-mode ordering only.
 */
class ExternalSherpaBackendTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val backend = ExternalSherpaBackend(mockk(relaxed = true))

    /** TASK-1119: the streaming arm's FeatureConfig reads the family table,
     *  not a hardcoded 80. CANARY (128) is the only non-80 family, so it is
     *  the observable pivot that the streaming dim is table-derived. */
    @Test
    fun `streaming featureDim derives from the family table not the hardcoded 80`() {
        assertEquals(80, ExternalSherpaBackend.streamingFeatureDim(ModelFamily.TRANSDUCER))
        assertEquals(128, ExternalSherpaBackend.streamingFeatureDim(ModelFamily.CANARY))
    }

    /** TASK-1118: pin the streaming routing. initialize builds the
     *  OnlineRecognizer exactly when [ExternalSherpaBackend.routesStreamingArm]
     *  answers true, and transcribeAudio dispatches on the recognizer field,
     *  so a streaming-flagged TRANSDUCER record takes the streaming arm (fed
     *  the orchestrator's chunks, one fresh OnlineStream per chunk) while a
     *  streaming-flagged non-transducer record is rejected before the native
     *  load. The cap mirror pins too: the streaming arm is uncapped like the
     *  built-in online entry (models_catalog.json "nemotron-streaming" carries
     *  no chunkDurationSeconds). */
    @Test
    fun `streaming-flagged record routes through the streaming arm and mirrors the uncapped built-in shape`() {
        assertTrue(ExternalSherpaBackend.routesStreamingArm(ModelFamily.TRANSDUCER, streaming = true))
        assertFalse(ExternalSherpaBackend.routesStreamingArm(ModelFamily.WHISPER, streaming = true))
        assertFalse(ExternalSherpaBackend.routesStreamingArm(ModelFamily.TRANSDUCER, streaming = false))
        assertEquals(30, ExternalSherpaBackend.familyChunkCapSeconds(ModelFamily.TRANSDUCER, streaming = true))
        assertEquals(60, ExternalSherpaBackend.familyChunkCapSeconds(ModelFamily.TRANSDUCER, streaming = false))
        // The guard site calls this same predicate before the native load
        // (its rejection cannot be driven on the JVM: the ONNX metadata
        // pre-flight fires first and needs real artifacts; see the sibling
        // pre-flight tests).
        assertFalse(ExternalSherpaBackend.routesStreamingArm(ModelFamily.CANARY, streaming = true))
    }

    @Test
    fun `transducer dir missing decoder names the decoder role`() = runTest {
        val dir = tmp.newFolder("transducer")
        dir.resolve(SherpaBackend.CANONICAL_ENCODER).writeText("x")
        dir.resolve(SherpaBackend.CANONICAL_JOINER).writeText("x")
        dir.resolve(SherpaBackend.CANONICAL_TOKENS).writeText("x")

        val result = backend.initialize(mockk(), config(record(dir, ModelFamily.TRANSDUCER, "nemo_transducer")))

        assertTrue(result.exceptionOrNull() is TranscriptionException.ModelLoadError)
        val message = result.exceptionOrNull()!!.message!!
        assertTrue("expected decoder role in: $message", message.contains(SherpaBackend.CANONICAL_DECODER))
        assertFalse("must not blame sense-voice roles: $message", message.contains("model.int8.onnx"))
    }

    @Test
    fun `sense voice dir missing model file names the model role not encoder`() = runTest {
        val dir = tmp.newFolder("sensevoice")
        dir.resolve(SherpaBackend.CANONICAL_TOKENS).writeText("x")

        val result = backend.initialize(mockk(), config(record(dir, ModelFamily.SENSE_VOICE, "sense_voice")))

        assertTrue(result.exceptionOrNull() is TranscriptionException.ModelLoadError)
        val message = result.exceptionOrNull()!!.message!!
        assertTrue("expected model role in: $message", message.contains("model.int8.onnx"))
        assertFalse("must not blame transducer roles: $message", message.contains("encoder"))
    }

    @Test
    fun `sense voice record with model file absent fails before any config construction`() = runTest {
        val dir = tmp.newFolder("sensevoice-empty")
        dir.resolve(SherpaBackend.CANONICAL_TOKENS).writeText("x")

        val result = backend.initialize(mockk(), config(record(dir, ModelFamily.SENSE_VOICE, "sense_voice")))

        // The pre-flight missing-files check must fire before the metadata check or
        // the OfflineRecognizer constructor, so the failure is a ModelLoadError
        // naming the model role (not a native/linkage error from config construction).
        assertTrue(result.exceptionOrNull() is TranscriptionException.ModelLoadError)
        assertFalse(result.exceptionOrNull() is TranscriptionException.NativeError)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("model.int8.onnx"))
    }

    @Test
    fun `sense voice dir with model file present passes the missing-files pre-flight`() = runTest {
        val dir = tmp.newFolder("sensevoice-full")
        dir.resolve("model.int8.onnx").writeText("x")
        dir.resolve(SherpaBackend.CANONICAL_TOKENS).writeText("x")

        val result = backend.initialize(mockk(), config(record(dir, ModelFamily.SENSE_VOICE, "sense_voice")))

        // Past pre-flight the engine proceeds to native construction, which cannot
        // succeed on the JVM; assert only that the failure is no longer the
        // missing-files ModelLoadError (ordering guard, no native mocking).
        val message = result.exceptionOrNull()?.message ?: ""
        assertFalse("must be past the missing-files check: $message", message.contains("missing files"))
    }

    @Test
    fun `transducer encoder without metadata fails the pre-native metadata check`() = runTest {
        val dir = tmp.newFolder("transducer-meta")
        dir.resolve(SherpaBackend.CANONICAL_ENCODER).writeText("")
        dir.resolve(SherpaBackend.CANONICAL_DECODER).writeText("x")
        dir.resolve(SherpaBackend.CANONICAL_JOINER).writeText("x")
        dir.resolve(SherpaBackend.CANONICAL_TOKENS).writeText("x")

        val result = backend.initialize(mockk(), config(record(dir, ModelFamily.TRANSDUCER, "nemo_transducer")))

        assertTrue(result.exceptionOrNull() is TranscriptionException.ModelLoadError)
        val message = result.exceptionOrNull()!!.message!!
        assertTrue("expected metadata failure in: $message", message.contains("metadata"))
    }

    private fun config(record: ExternalModelRecord) =
        BackendConfig.ExternalConfig(record, numThreads = 4, provider = "cpu")

    /** The shared fixture convention: the .onnx carries the protobuf first
     *  byte and the size floor, the tokens their own floor, so the load
     *  passes the structural integrity gate and reaches the config
     *  construction where the residency claim is assigned. */
    private fun stageSenseVoiceDir(folder: String): java.io.File {
        val dir = tmp.newFolder(folder)
        dir.resolve("model.int8.onnx").writeBytes(ByteArray(2048).also { it[0] = 0x08 })
        dir.resolve(SherpaBackend.CANONICAL_TOKENS).writeBytes(ByteArray(128))
        return dir
    }

    /**
     * TASK-1409 B1-fix3 (review rule 2): the residency claim is the value
     * finalConfigLanguage PRODUCED, saved directly. The AAR's
     * OfflineModelConfig.getWhisper() is non-null and its language defaults
     * to "en" (javap on the pinned AAR), so re-reading the built config
     * answered "en" for EVERY non-whisper family (the chain never reached
     * the sense-voice or canary arms). Asserted on the REAL backend: the
     * JVM load fails after the assignment (the biasing reads hit the
     * unstubbed preference mock), and the field keeps the fold's answer.
     */
    @Test
    fun `configured language is the fold finalConfigLanguage produced never the config whisper default`() = runTest {
        val dir = stageSenseVoiceDir("sv-residency")
        val result = backend.initialize(mockk(), config(
            record(dir, ModelFamily.SENSE_VOICE, "sense_voice")
                .copy(languages = listOf("zh"),
                    options = mapOf("sensevoice.language" to "zh"))))
        // The JVM load cannot finish; the claim was assigned before it.
        assertTrue(result.isFailure)
        assertEquals("zh", backend.getConfiguredLanguage())
    }

    @Test
    fun `configured language of an empty record is auto never the config whisper default`() = runTest {
        val dir = stageSenseVoiceDir("sv-residency-auto")
        backend.initialize(mockk(), config(record(dir, ModelFamily.SENSE_VOICE, "sense_voice")))
        // No pin, no default: the blank fold normalizes to "auto" (the
        // residency convention), while the old whisper-arm read said "en".
        assertEquals("auto", backend.getConfiguredLanguage())
    }


    @Test
    fun `whisper family reports 29s chunking others report single-pass (TASK-402, TASK-718)`() {
        // sherpa's whisper DecodeStream caps a single decode at 30s; the backend
        // must chunk external whisper imports exactly like the built-in one. The
        // getter derives from the family stored at initialize time; this test
        // pins the family matrix through the seam, the initialize wiring is
        // device-verified (both arms write the one Configured snapshot).
        val dir = tmp.newFolder("fam")
        dir.resolve(SherpaBackend.CANONICAL_ENCODER).writeText("x")
        dir.resolve(SherpaBackend.CANONICAL_TOKENS).writeText("x")
        dir.resolve(SherpaBackend.CANONICAL_DECODER).writeText("x")

        // pre-configure state: single-pass (no family yet)
        assertNull(backend.maxChunkDurationSeconds)

        // whisper record configures the family -> 29
        backend.configureForTest(record(dir, ModelFamily.WHISPER, ""))
        assertEquals(29, backend.maxChunkDurationSeconds) // TASK-718: under the 29.5s decode cap

        // TASK-1118: transducer -> 60 (built-in Parakeet mirror); a STREAMING
        // transducer stays uncapped (built-in online entry mirror), and the
        // test seam's record carries the flag through.
        backend.configureForTest(record(dir, ModelFamily.TRANSDUCER, "nemo_transducer"))
        assertEquals(60, backend.maxChunkDurationSeconds)
        backend.configureForTest(record(dir, ModelFamily.TRANSDUCER, "nemo_transducer").copy(streaming = true))
        assertEquals(30, backend.maxChunkDurationSeconds) // TASK-1118 fix: the streaming pipeline IS chunked

        // ctc, sensevoice and dolphin -> 30 (TASK-1118 catalog mirror)
        backend.configureForTest(record(dir, ModelFamily.CTC, "nemo_ctc"))
        assertEquals(30, backend.maxChunkDurationSeconds)
        backend.configureForTest(record(dir, ModelFamily.SENSE_VOICE, ""))
        assertEquals(30, backend.maxChunkDurationSeconds)
        backend.configureForTest(record(dir, ModelFamily.DOLPHIN, ""))
        assertEquals(30, backend.maxChunkDurationSeconds)

        // canary (TASK-408) -> 10: past ~10s the decode is superlinear and
        // degenerate, and it alone also demands VAD-aligned cuts.
        backend.configureForTest(record(dir, ModelFamily.CANARY, ""))
        assertEquals(10, backend.maxChunkDurationSeconds)
        assertTrue(backend.requiresVadAlignedChunking)
        // every other family keeps the plain-chunking contract
        backend.configureForTest(record(dir, ModelFamily.WHISPER, ""))
        assertFalse(backend.requiresVadAlignedChunking)
    }


    /** TASK-1143: unload resets the whole config snapshot, so every
     *  pre-init getter answers exactly like a never-configured engine (no
     *  half-unloaded pairing survives the reset). */
    @Test
    fun `unload resets the configured snapshot to the pre-init answers`() {
        val dir = tmp.newFolder("reset")
        backend.configureForTest(record(dir, ModelFamily.WHISPER, ""))
        assertEquals(29, backend.maxChunkDurationSeconds)
        assertTrue(backend.trimsDegenerateRepetition)

        backend.unload()

        assertNull(backend.maxChunkDurationSeconds)
        assertFalse(backend.requiresVadAlignedChunking)
        assertFalse(backend.trimsDegenerateRepetition)
        assertEquals("external", backend.id)
    }


    @Test
    fun `text lowercase option transforms the result boundary only when enabled (TASK-719)`() {
        val base = record(java.io.File("/models/external/test-abc123"), ModelFamily.TRANSDUCER, "")
        // absent option: text untouched (the default every existing record hits)
        assertFalse(ExternalSherpaBackend.isLowercaseOutput(base))
        assertEquals("Roi Cung Ho Tro", ExternalSherpaBackend.applyTextCase("Roi Cung Ho Tro", false))
        // enabled: lowered with Locale.ROOT (Turkish-locale safe)
        val lowering = base.copy(options = mapOf(ModelFamilySupport.OPTION_LOWERCASE_OUTPUT to "true"))
        assertTrue(ExternalSherpaBackend.isLowercaseOutput(lowering))
        assertEquals("roi cung ho tro", ExternalSherpaBackend.applyTextCase("Roi Cung Ho Tro", true))
        // "1" also enables (the sensevoice.itn boolean convention)
        assertTrue(ExternalSherpaBackend.isLowercaseOutput(
            base.copy(options = mapOf(ModelFamilySupport.OPTION_LOWERCASE_OUTPUT to "1"))))
        // any other value: inert
        assertFalse(ExternalSherpaBackend.isLowercaseOutput(
            base.copy(options = mapOf(ModelFamilySupport.OPTION_LOWERCASE_OUTPUT to "yes"))))
    }

    @Test
    fun `token channel shares the text case so cue alignment survives (TASK-719 review)`() {
        // SentenceCueBuilder.alignToText demands exact char equality between
        // the chunk text and the token join; a case split between the two
        // channels silently degrades every cue and re-injects the original
        // case through the recovery ladder. The transform must hit both.
        val raw = arrayOf("ROI", "CUNG", "HO", "TRO")
        val lowered = ExternalSherpaBackend.casedTokens(raw, true)
        assertEquals("roi cung ho tro", lowered.joinToString(" "))
        // text and token join share one case: the alignment precondition
        assertEquals(
            ExternalSherpaBackend.applyTextCase(raw.joinToString(" "), true),
            lowered.joinToString(" "))
        // flag off: the RAW array passes through untouched
        assertSame(raw, ExternalSherpaBackend.casedTokens(raw, false))
    }

    /** TASK-1082 note iii: the entry tightener only lowers the family cap. */
    @Test
    fun `chunk seconds option tightens the family cap without ever raising it`() {
        fun cap(options: Map<String, String>) =
            record(java.io.File("/x"), ModelFamily.TRANSDUCER, "nemo_transducer")
                .copy(options = options)
                .let { ExternalSherpaBackend.familyChunkCapSeconds(it) }
        // The GigaAM Multilingual e2e case: 30 under the family's 60.
        assertEquals(30, cap(mapOf(ModelFamilySupport.OPTION_CHUNK_SECONDS to "30")))
        // A raise beyond the family value is ignored: the family stays the ceiling.
        assertEquals(60, cap(mapOf(ModelFamilySupport.OPTION_CHUNK_SECONDS to "120")))
        // Garbage and non-positive values are ignored.
        assertEquals(60, cap(mapOf(ModelFamilySupport.OPTION_CHUNK_SECONDS to "thirty")))
        assertEquals(60, cap(mapOf(ModelFamilySupport.OPTION_CHUNK_SECONDS to "0")))
        assertEquals(60, cap(emptyMap()))
    }

    private fun record(dir: java.io.File, family: ModelFamily, modelType: String) = ExternalModelRecord(
        id = "abc123def456",
        displayName = "Test model",
        dir = dir.absolutePath,
        family = family,
        modelType = modelType,
        languages = emptyList(),
        source = ExternalModelSource.LOCAL,
        sourceUrl = null,
        files = emptyMap(),
        sizeBytes = 1L,
        importedAt = 0L,
    )
}
