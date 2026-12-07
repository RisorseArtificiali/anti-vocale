package com.antivocale.app.data

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Local-entry importer tests (plan v2a, Task 7): role-based copy plan, id-fragment
 * directory uniqueness, streaming pins, metadata validation before persisting,
 * missing-role failure, same-hash dedupe. The SAF entry (importFromTreeUri) is a
 * thin DocumentFile port of the same core and is device-verified (Task 12).
 */
class ExternalModelImporterTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var fake: FakePreferencesManager
    private lateinit var store: ExternalModelStore
    private lateinit var filesRoot: File
    private lateinit var importer: ExternalModelImporter

    @Before
    fun setUp() {
        fake = FakePreferencesManager()
        store = ExternalModelStore(fake)
        filesRoot = tmp.newFolder("external-root")
        importer = ExternalModelImporter(
            store = store,
            filesRoot = { filesRoot },
            uuid = { "fedcba9876543210" },
        )
    }

    /** Protobuf-framed metadata prop (key + 0x12 tag + varint length + value), as onnxMetadataValue expects. */
    private fun metadataProp(key: String, value: String): ByteArray =
        key.toByteArray() + byteArrayOf(0x12, value.length.toByte()) + value.toByteArray()

    /** Source dir with the four role files; the encoder carries the metadata keys in its tail. */
    private fun sourceDir(
        name: String = "gigaam-v3",
        featDim: String? = null,
        isGigaAm: String? = null,
        modelType: String = "nemo_transducer",
    ): File {
        val dir = tmp.newFolder(name)
        File(dir, "some_encoder_int8.onnx").writeBytes(
            ByteArray(2048) { if (it == 0) 8 else 1 } + "vocab_size=1024 subsampling_factor=8 ".toByteArray() +
                metadataProp("model_type", modelType) +
                (featDim?.let { metadataProp("feat_dim", it) } ?: ByteArray(0)) +
                (isGigaAm?.let { metadataProp("is_giga_am", it) } ?: ByteArray(0)))
        File(dir, "some_decoder.onnx").writeBytes(ByteArray(maxOf(16, 2048)) { if (it == 0) 8 else 2 })
        File(dir, "some_joiner.onnx").writeBytes(ByteArray(maxOf(16, 2048)) { if (it == 0) 8 else 3 })
        File(dir, "tokens.txt").writeText((0..99).joinToString("\n") { "tok$it $it" })
        return dir
    }

    /** Canary-shaped source: encoder/decoder/tokens with the EncDecMultiTaskModel discriminator. */
    private fun canarySourceDir(name: String = "canary", featDim: String? = null): File {
        val dir = tmp.newFolder(name)
        File(dir, "canary_encoder.onnx").writeBytes(
            ByteArray(2048) { if (it == 0) 8 else 1 } + metadataProp("model_type", "EncDecMultiTaskModel") +
                (featDim?.let { metadataProp("feat_dim", it) } ?: ByteArray(0)))
        File(dir, "canary_decoder.onnx").writeBytes(ByteArray(maxOf(16, 2048)) { if (it == 0) 8 else 2 })
        File(dir, "tokens.txt").writeText((0..99).joinToString("\n") { "tok$it $it" })
        return dir
    }

    @Test
    fun `streaming graph under a non-streaming import is rejected at import time (TASK-720)`() = runTest {
        // Plain zipformer shape (enc/dec/joiner + tokens, modelType "") with
        // a STREAMING encoder graph (decode_chunk_len in the metadata tail):
        // the flag/graph mismatch must die HERE, not as the native abort at
        // first transcription.
        val src = tmp.newFolder("zip-streaming-graph")
        File(src, "some_encoder_int8.onnx").writeBytes(
            ByteArray(2048) { if (it == 0) 8 else 1 } + metadataProp("decode_chunk_len", "32"))
        File(src, "some_decoder.onnx").writeBytes(ByteArray(2048) { if (it == 0) 8 else 2 })
        File(src, "some_joiner.onnx").writeBytes(ByteArray(2048) { if (it == 0) 8 else 3 })
        File(src, "tokens.txt").writeText((0..99).joinToString("\n") { "tok$it $it" })
        try {
            importer.importFromDirectory(src, modelType = "")
            fail("expected the streaming mismatch rejection")
        } catch (e: IllegalArgumentException) {
            assertTrue("guidance names the crash, got: ${e.message}",
                e.message!!.contains("contradicts the encoder graph"))
        }
    }

    @Test
    fun `streaming zipformer folder import without a streaming declaration imports as streaming`() = runTest {
        // The ivrit Zipformer2 streaming class: a folder import cannot declare
        // streaming, and the encoder carries the k2 streaming markers but none
        // of the NeMo keys (vocab_size/subsampling_factor). The encoder probe
        // must classify it streaming, giving the exact record a declared
        // streaming import gets (streaming=true, modelType "").
        val src = tmp.newFolder("zipformer2-streaming-66m")
        File(src, "encoder-epoch-99-avg-1.int8.onnx").writeBytes(
            ByteArray(2048) { if (it == 0) 8 else 1 } +
                metadataProp("comment", "streaming zipformer2") +
                metadataProp("decode_chunk_len", "32"))
        File(src, "decoder-epoch-99-avg-1.onnx").writeBytes(ByteArray(2048) { if (it == 0) 8 else 2 })
        File(src, "joiner-epoch-99-avg-1.int8.onnx").writeBytes(ByteArray(2048) { if (it == 0) 8 else 3 })
        File(src, "tokens.txt").writeText((0..99).joinToString("\n") { "tok$it $it" })

        val result = runCatching { importer.importFromDirectory(src) }

        assertTrue("streaming zipformer folder import must succeed, got: ${result.exceptionOrNull()?.message}",
            result.isSuccess)
        val record = result.getOrThrow()
        assertTrue(record.streaming)
        assertEquals("", record.modelType)
        assertEquals(listOf(record), store.records())
    }

    @Test
    fun `offline graph imports clean under the non-streaming default (TASK-720)`() = runTest {
        // The same shape with the OFFLINE comment: passes the discriminator
        // (the staged ru/vi/ko class).
        val src = tmp.newFolder("zip-offline-graph")
        File(src, "some_encoder_int8.onnx").writeBytes(
            ByteArray(2048) { if (it == 0) 8 else 1 } + metadataProp("comment", "non-streaming zipformer2"))
        File(src, "some_decoder.onnx").writeBytes(ByteArray(2048) { if (it == 0) 8 else 2 })
        File(src, "some_joiner.onnx").writeBytes(ByteArray(2048) { if (it == 0) 8 else 3 })
        File(src, "tokens.txt").writeText((0..99).joinToString("\n") { "tok$it $it" })
        val record = importer.importFromDirectory(src, modelType = "")
        assertEquals(ModelFamily.TRANSDUCER, record.family)
        assertFalse(record.streaming)
    }

    /** TASK-1119: an export whose feat_dim disagrees with the family table is
     *  rejected named at import, not surfaced later as a native load failure
     *  or a garbage decode (GH #68 class). */
    @Test
    fun `feat_dim mismatching the family table is rejected at import`() = runTest {
        val src = sourceDir(featDim = "128", modelType = "")

        val result = runCatching { importer.importFromDirectory(src, modelType = "") }

        assertTrue(result.isFailure)
        assertTrue(
            "error must name feat_dim and the family expectation: ${result.exceptionOrNull()?.message}",
            result.exceptionOrNull()?.message?.contains("feat_dim=128") == true &&
                result.exceptionOrNull()?.message?.contains("TRANSDUCER") == true)
        assertEquals(0, store.records().size)
    }

    @Test
    fun `canary export declaring 80 bands is rejected at import`() = runTest {
        val src = canarySourceDir(featDim = "80")

        val result = runCatching { importer.importFromDirectory(src, family = ModelFamily.CANARY) }

        assertTrue(result.isFailure)
        assertTrue(
            "error must name feat_dim and the canary expectation: ${result.exceptionOrNull()?.message}",
            result.exceptionOrNull()?.message?.contains("feat_dim=80") == true)
        assertEquals(0, store.records().size)
    }

    @Test
    fun `feat_dim matching the family table imports clean`() = runTest {
        val src = sourceDir(featDim = "80")

        val record = importer.importFromDirectory(src)

        assertEquals(ModelFamily.TRANSDUCER, record.family)
        assertEquals(1, store.records().size)
    }

    /** TASK-1146: the is_giga_am class passes with its own feat_dim (the
     *  mechanism lives on SherpaBackend.IS_GIGA_AM_METADATA_KEY's KDoc). */
    @Test
    fun `gigaam export declaring 64 bands imports clean under is_giga_am (TASK-1146)`() = runTest {
        val record = importer.importFromDirectory(sourceDir(featDim = "64", isGigaAm = "1"))

        assertEquals(ModelFamily.TRANSDUCER, record.family)
        assertEquals(1, store.records().size)
    }

    @Test
    fun `plain transducer with a foreign feat_dim still rejects without is_giga_am`() = runTest {
        val result = runCatching { importer.importFromDirectory(sourceDir(featDim = "96", modelType = ""), modelType = "") }

        assertTrue(result.isFailure)
        assertTrue(
            "error must name feat_dim and the family expectation: ${result.exceptionOrNull()?.message}",
            result.exceptionOrNull()?.message?.contains("feat_dim=96") == true &&
                result.exceptionOrNull()?.message?.contains("TRANSDUCER") == true)
        assertEquals(0, store.records().size)
    }

    @Test
    fun `an explicit is_giga_am zero is not the exempt class`() = runTest {
        // Review round: for the nemo subtype a POSITIVE declared feat_dim is
        // authoritative; 0 is not positive, so the family comparison applies.
        val result = runCatching { importer.importFromDirectory(sourceDir(featDim = "96", isGigaAm = "0", modelType = ""), modelType = "") }

        assertTrue(result.isFailure)
        assertTrue(
            "the zero value must not bless the class: ${result.exceptionOrNull()?.message}",
            result.exceptionOrNull()?.message?.contains("feat_dim=96") == true)
        assertEquals(0, store.records().size)
    }

    @Test
    fun `an unparseable is_giga_am is not the exempt class`() = runTest {
        // Sherpa's metadata macro exits on a non-integer is_giga_am at load;
        // the review-round probe rejects the bad value at import, named.
        val result = runCatching { importer.importFromDirectory(sourceDir(featDim = "64", isGigaAm = "junk")) }

        assertTrue(result.isFailure)
        assertTrue(
            "the bad value must die named: ${result.exceptionOrNull()?.message}",
            result.exceptionOrNull()?.message?.contains("is_giga_am") == true)
        assertEquals(0, store.records().size)
    }

    @Test
    fun `a negative is_giga_am is rejected at import, not at first decode`() = runTest {
        // Review finding 1: sherpa's macro EXITS the process for a negative
        // value; -1 must never pass the gate.
        val result = runCatching { importer.importFromDirectory(sourceDir(featDim = "64", isGigaAm = "-1")) }

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("is_giga_am") == true)
        assertEquals(0, store.records().size)
    }

    @Test
    fun `a nemo export with its own positive feat_dim imports (sherpa honors it)`() = runTest {
        // Review finding 3: the nemo PostInit honors any declared feat_dim>0
        // (the parakeet-tdt-0.6b-v2 shape, 128 bands); the family table's 80
        // is inert for the subtype.
        val record = importer.importFromDirectory(sourceDir(featDim = "128"))

        assertEquals(ModelFamily.TRANSDUCER, record.family)
        assertEquals(1, store.records().size)
    }

    @Test
    fun `a non-nemo transducer with is_giga_am keeps the family comparison`() = runTest {
        // Review finding 2: only the nemo loader reads is_giga_am; the plain
        // transducer path would run our 80-band config into the foreign
        // front-end, so the gate must still reject.
        val result = runCatching {
            importer.importFromDirectory(sourceDir(featDim = "96", isGigaAm = "1", modelType = ""), modelType = "")
        }

        assertTrue(result.isFailure)
        assertTrue(
            "error must name feat_dim and the family expectation: ${result.exceptionOrNull()?.message}",
            result.exceptionOrNull()?.message?.contains("feat_dim=96") == true)
        assertEquals(0, store.records().size)
    }

    @Test
    fun `a present but unparseable feat_dim is rejected named`() = runTest {
        // Review finding 4: the missing-key fail-open does not extend to a
        // garbage value; corrupt exports die at import.
        val result = runCatching { importer.importFromDirectory(sourceDir(featDim = "8O")) }

        assertTrue(result.isFailure)
        assertTrue(
            "error must name the unparseable value: ${result.exceptionOrNull()?.message}",
            result.exceptionOrNull()?.message?.contains("unparseable feat_dim") == true)
        assertEquals(0, store.records().size)
    }

    @Test
    fun `local import copies to id-fragment dir, records pins, registers the record`() = runTest {
        val src = sourceDir()
        val record = importer.importFromDirectory(src)

        assertEquals(4, record.files.size)
        assertTrue(record.files.values.all { it.verified })
        assertTrue(File(record.dir).isDirectory)
        assertEquals(4, File(record.dir).listFiles()!!.size)
        assertTrue("dir must embed the id fragment", record.dir.endsWith(record.id.take(6)))
        assertEquals(listOf(record), store.records())
    }

    @Test
    fun `buildCopyPlan maps roles by keyword and rejects missing roles`() {
        val plan = importer.buildCopyPlan(listOf("gigaam_encoder_int8.onnx", "decoder.onnx", "joiner.onnx", "tokens.txt"))
        assertNotNull(plan)
        assertEquals(4, plan!!.size)
        assertEquals("gigaam_encoder_int8.onnx", plan["encoder.int8.onnx"])
        assertEquals("decoder.onnx", plan["decoder.int8.onnx"])
        assertEquals("joiner.onnx", plan["joiner.int8.onnx"])
        assertEquals("tokens.txt", plan["tokens.txt"])

        assertEquals(null, importer.buildCopyPlan(listOf("tokens.txt")))
        assertEquals(null, importer.buildCopyPlan(emptyList()))
    }

    @Test
    fun `buildCopyPlan accepts gigaam joint naming and vocab tokens`() {
        // The real GigaAM v3 mirror: joint.onnx (not joiner) and tokens.txt.
        val gigaam = importer.buildCopyPlan(listOf(
            "gigaam_v3_e2e_rnnt_encoder_int8.onnx",
            "gigaam_v3_e2e_rnnt_decoder.onnx",
            "gigaam_v3_e2e_rnnt_joint.onnx",
            "gigaam_v3_e2e_rnnt_tokens.txt",
        ))
        assertEquals("gigaam_v3_e2e_rnnt_joint.onnx", gigaam!!["joiner.int8.onnx"])

        // istupakov's export naming: vocab.txt as the tokens file.
        val istupakov = importer.buildCopyPlan(listOf(
            "v3_e2e_rnnt_encoder.int8.onnx",
            "v3_e2e_rnnt_decoder.int8.onnx",
            "v3_e2e_rnnt_joint.int8.onnx",
            "v3_e2e_rnnt_vocab.txt",
        ))
        assertEquals("v3_e2e_rnnt_vocab.txt", istupakov!!["tokens.txt"])
    }

    @Test
    fun `corrupt onnx magic is rejected at import time with the integrity finding`() = runTest {
        // TASK-304: a file past the size floor but without the ONNX leading
        // byte (a zip, a renamed blob) fails in milliseconds at registration,
        // never reaching the native load.
        val src = tmp.newFolder("corrupt")
        File(src, "encoder.onnx").writeBytes(
            ByteArray(2048) { 0x7f } + "vocab_size=1024 subsampling_factor=8 ".toByteArray() +
                metadataProp("model_type", "nemo_transducer"))
        File(src, "decoder.onnx").writeBytes(ByteArray(2048) { 2 })
        File(src, "joiner.onnx").writeBytes(ByteArray(2048) { 3 })
        File(src, "tokens.txt").writeText((0..99).joinToString("\n") { "tok$it $it" })

        val result = runCatching { importer.importFromDirectory(src) }

        assertTrue(result.isFailure)
        assertTrue(
            "expected the integrity finding, got: ${result.exceptionOrNull()?.message}",
            result.exceptionOrNull()?.message!!.contains("integrity check failed"))
        assertEquals(0, store.records().size)
    }

    @Test
    fun `missing role fails with a clean error and registers nothing`() = runTest {
        val src = tmp.newFolder("incomplete")
        File(src, "tokens.txt").writeText((0..99).joinToString(" ") { "tok$it $it" })

        val result = runCatching { importer.importFromDirectory(src) }

        assertTrue(result.isFailure)
        assertEquals(0, store.records().size)
        assertEquals(0, filesRoot.listFiles()!!.size)
    }

    @Test
    fun `missing transducer metadata error carries the export guidance`() = runTest {
        val src = tmp.newFolder("nometa")
        File(src, "encoder.onnx").writeBytes(ByteArray(maxOf(32, 2048)) { if (it == 0) 8 else 7 })
        File(src, "decoder.onnx").writeBytes(ByteArray(maxOf(8, 2048)) { if (it == 0) 8 else 2 })
        File(src, "joiner.onnx").writeBytes(ByteArray(maxOf(8, 2048)) { if (it == 0) 8 else 3 })
        File(src, "tokens.txt").writeText((0..99).joinToString(" ") { "tok$it $it" })

        val result = runCatching { importer.importFromDirectory(src) }

        assertTrue(result.isFailure)
        assertTrue(
            "import-time error names the known-good sources (TASK-481): ${result.exceptionOrNull()?.message}",
            result.exceptionOrNull()?.message!!.contains("Parakeet"))
    }

    @Test
    fun `implausible vocab_size fails import with the guidance`() = runTest {
        // TASK-481: the hand-patched-encoder class. Key present, value junk.
        val dir = tmp.newFolder("fakevocab")
        File(dir, "encoder_a.onnx").writeBytes(
            ByteArray(2048) { if (it == 0) 8 else 1 } +
                metadataProp("vocab_size", "0") +
                metadataProp("subsampling_factor", "8") +
                metadataProp("model_type", "nemo_transducer"))
        File(dir, "decoder_b.onnx").writeBytes(ByteArray(maxOf(16, 2048)) { if (it == 0) 8 else 2 })
        File(dir, "joiner_c.onnx").writeBytes(ByteArray(maxOf(16, 2048)) { if (it == 0) 8 else 3 })
        File(dir, "tokens.txt").writeText((0..99).joinToString("\n") { "tok$it $it" })

        val result = runCatching { importer.importFromDirectory(dir) }

        assertTrue(result.isFailure)
        val msg = result.exceptionOrNull()?.message ?: ""
        assertTrue("names the fake value: $msg", msg.contains("vocab_size"))
        assertTrue("carries the cure: $msg", msg.contains("Parakeet"))
        assertEquals(0, store.records().size)
    }

    @Test
    fun `encoder without metadata fails import cleanly`() = runTest {
        val src = tmp.newFolder("badmeta")
        File(src, "encoder.onnx").writeBytes(ByteArray(maxOf(32, 2048)) { if (it == 0) 8 else 7 })
        File(src, "decoder.onnx").writeBytes(ByteArray(maxOf(8, 2048)) { if (it == 0) 8 else 2 })
        File(src, "joiner.onnx").writeBytes(ByteArray(maxOf(8, 2048)) { if (it == 0) 8 else 3 })
        File(src, "tokens.txt").writeText((0..99).joinToString(" ") { "tok$it $it" })

        val result = runCatching { importer.importFromDirectory(src) }

        assertTrue(result.isFailure)
        assertEquals(0, store.records().size)
    }

    @Test
    fun `same-hash reimport offers no second directory`() = runTest {
        val src = sourceDir()
        val first = importer.importFromDirectory(src)
        val second = importer.importFromDirectory(src)
        assertEquals(first.id, second.id)
        assertEquals(1, store.records().size)
        assertEquals(1, filesRoot.listFiles()!!.size)
    }

    // ---- catalog entity link (TASK-801) ----

    @Test
    fun `bundle import stamps the linked catalog ref on the record`() = runTest {
        val record = importer.importFromDirectory(
            sourceDir(), linkedCatalog = LinkedCatalogRef("gigaam", "gigaam-v3"))
        assertEquals(LinkedCatalogRef("gigaam", "gigaam-v3"), record.linkedCatalog)
        assertEquals(LinkedCatalogRef("gigaam", "gigaam-v3"), store.records().single().linkedCatalog)
    }

    @Test
    fun `dedupe backfills the link onto the existing record only when absent`() = runTest {
        // The first import is plain (a folder import or a pre-801 bundle); a
        // same-pins re-import that CARRIES the link must backfill it...
        val src = sourceDir()
        val first = importer.importFromDirectory(src)
        assertEquals(null, first.linkedCatalog)
        val second = importer.importFromDirectory(
            src, linkedCatalog = LinkedCatalogRef("gigaam", "gigaam-v3"))
        assertEquals(first.id, second.id)
        assertEquals(LinkedCatalogRef("gigaam", "gigaam-v3"), store.records().single().linkedCatalog)

        // ...while a later plain re-import must not erase it.
        val third = importer.importFromDirectory(src)
        assertEquals(LinkedCatalogRef("gigaam", "gigaam-v3"), third.linkedCatalog)
    }

    // ---- family-aware imports (TASK-331) ----

    /** Whisper source dir: encoder + decoder + tokens; the encoder tail names its model_type. */
    private fun whisperSourceDir(name: String = "whisper-tiny"): File {
        val dir = tmp.newFolder(name)
        File(dir, "whisper_encoder.onnx").writeBytes(
            ByteArray(2048) { if (it == 0) 8 else 1 } + metadataProp("model_type", "whisper-tiny"))
        File(dir, "whisper_decoder.onnx").writeBytes(ByteArray(maxOf(16, 2048)) { if (it == 0) 8 else 2 })
        File(dir, "tokens.txt").writeText((0..99).joinToString("\n") { "tok$it $it" })
        return dir
    }

    /** SenseVoice source dir: the single acoustic model plus tokens. */
    private fun senseVoiceSourceDir(name: String = "sense-voice"): File {
        val dir = tmp.newFolder(name)
        File(dir, "model.int8.onnx").writeBytes(ByteArray(maxOf(32, 2048)) { if (it == 0) 8 else 5 })
        File(dir, "tokens.txt").writeText((0..99).joinToString("\n") { "tok$it $it" })
        return dir
    }

    @Test
    fun `whisper family import records family, canonical pins, and empty modelType`() = runTest {
        val record = importer.importFromDirectory(whisperSourceDir(), modelType = "", family = ModelFamily.WHISPER)

        assertEquals(ModelFamily.WHISPER, record.family)
        assertEquals("", record.modelType)
        assertEquals(setOf("encoder.int8.onnx", "decoder.int8.onnx", "tokens.txt"), record.files.keys)
        assertTrue(File(record.dir, "encoder.int8.onnx").exists())
        assertEquals(3, File(record.dir).listFiles()!!.size)
    }

    @Test
    fun `whisper file set imported as TRANSDUCER fails naming transducer expectations`() = runTest {
        val result = runCatching { importer.importFromDirectory(whisperSourceDir()) }

        assertTrue(result.isFailure)
        val message = result.exceptionOrNull()!!.message ?: ""
        assertTrue("error must name the family: $message", message.contains("Transducer"))
        assertEquals(0, store.records().size)
        assertEquals(0, filesRoot.listFiles()!!.size)
    }

    @Test
    fun `transducer set imported as WHISPER is rejected by the metadata value check`() = runTest {
        // The generic-name hole: the encoder carries a model_type KEY (key-presence
        // passes) but its VALUE is nemo_transducer, so only the value-aware
        // validateImportedModel call catches it.
        val result = runCatching { importer.importFromDirectory(sourceDir(), modelType = "", family = ModelFamily.WHISPER) }

        assertTrue(result.isFailure)
        assertTrue(
            "error must point at the transducer family: ${result.exceptionOrNull()?.message}",
            result.exceptionOrNull()?.message?.contains("TRANSDUCER") == true)
        assertEquals(0, store.records().size)
    }

    @Test
    fun `sense voice family import records the single-model role set`() = runTest {
        val record = importer.importFromDirectory(senseVoiceSourceDir(), modelType = "", family = ModelFamily.SENSE_VOICE)

        assertEquals(ModelFamily.SENSE_VOICE, record.family)
        assertEquals(setOf("model.int8.onnx", "tokens.txt"), record.files.keys)
        assertTrue(File(record.dir, "model.int8.onnx").exists())
    }

    @Test
    fun `sense voice import of a split model set fails naming sense voice expectations`() = runTest {
        // An encoder/decoder set has no model-role candidate: the error must name
        // SENSE_VOICE (metadataFileRole dispatch means validation happens on the
        // model file, which no plan can produce here).
        val result = runCatching {
            importer.importFromDirectory(sourceDir(), modelType = "", family = ModelFamily.SENSE_VOICE)
        }

        assertTrue(result.isFailure)
        assertTrue(
            "error must name the family: ${result.exceptionOrNull()?.message}",
            result.exceptionOrNull()?.message?.contains("SenseVoice") == true)
        assertEquals(0, store.records().size)
    }

    // ---- ONNX split-file sidecars (TASK-331) ----

    @Test
    fun `onnx sidecar is planned as an extra entry under its source base name`() = runTest {
        val dir = tmp.newFolder("whisper-split")
        File(dir, "whisper_encoder.int8.onnx").writeBytes(ByteArray(2048) { if (it == 0) 8 else 1 } + metadataProp("model_type", "whisper-tiny"))
        File(dir, "whisper_encoder.int8.onnx.data").writeBytes(ByteArray(maxOf(24, 2048)) { if (it == 0) 8 else 9 })
        File(dir, "whisper_decoder.onnx").writeBytes(ByteArray(maxOf(16, 2048)) { if (it == 0) 8 else 2 })
        File(dir, "tokens.txt").writeText((0..99).joinToString("\n") { "tok$it $it" })

        val record = importer.importFromDirectory(dir, modelType = "", family = ModelFamily.WHISPER)

        // Copied and pinned, keeping its SOURCE base name (sherpa resolves external
        // data by co-location with the referenced file name), never renamed to a role.
        assertTrue(File(record.dir, "whisper_encoder.int8.onnx.data").exists())
        assertTrue(record.files.containsKey("whisper_encoder.int8.onnx.data"))
        assertEquals(4, File(record.dir).listFiles()!!.size)
        // The sidecar is NOT a role: the required role set is unchanged.
        assertEquals(setOf("encoder.int8.onnx", "decoder.int8.onnx", "tokens.txt"),
            record.files.keys - "whisper_encoder.int8.onnx.data")
    }

    /**
     * A sparse length that exceeds the volume's usable space (so the disk pre-flight
     * must trip) while staying under any filesystem's max file size: CI runners
     * rejected setLength(Long.MAX_VALUE / 2) with IOException (beyond s_maxbytes),
     * which broke the unit-test job and, downstream, the release signing chain.
     */
    private fun sparseLengthBiggerThanFreeSpace(anchor: File): Long =
        anchor.usableSpace + (1L shl 30)

    /**
     * Creates a sparse file of [length] bytes. Java's RandomAccessFile.setLength does
     * not create sparse files on Windows (it zero-fills, so a length beyond the free
     * space throws IOException); there the pre-flight tests are skipped.
     */
    private fun createSparse(file: File, length: Long) {
        try {
            java.io.RandomAccessFile(file, "rw").use { it.setLength(length) }
        } catch (e: java.io.IOException) {
            org.junit.Assume.assumeTrue("sparse files unsupported on this platform", false)
        }
    }

    @Test
    fun `disk pre-flight totals include the sidecar size`() = runTest {
        val smallRoot = tmp.newFolder("tiny-root-sidecar")
        val tightImporter = ExternalModelImporter(store, filesRoot = { smallRoot }, uuid = { "0123456789abcdef" })
        val src = sourceDir("huge-sidecar")
        // A sparse sidecar whose length alone exceeds the free space: the
        // pre-flight must count it, otherwise the import would proceed and then
        // explode while copying gigabytes that were never accounted for.
        createSparse(File(src, "some_encoder_int8.onnx.data"), sparseLengthBiggerThanFreeSpace(src))

        val result = runCatching { tightImporter.importFromDirectory(src) }

        assertTrue(result.isFailure)
        assertTrue(
            "error must be the disk pre-flight: ${result.exceptionOrNull()?.message}",
            result.exceptionOrNull()?.message?.contains("disk space") == true)
        assertEquals(0, store.records().size)
    }

    @Test
    fun `same-hash reimport refreshes family, options and languages`() = runTest {
        val src = whisperSourceDir()
        val first = importer.importFromDirectory(
            src, modelType = "", family = ModelFamily.WHISPER,
            options = mapOf("whisper.language" to "en"), languages = listOf("en"))

        val second = importer.importFromDirectory(
            src, modelType = "", family = ModelFamily.WHISPER,
            options = mapOf("whisper.language" to "ar", "whisper.task" to "translate"),
            languages = listOf("ar"))

        assertEquals(first.id, second.id)
        assertEquals(first.dir, second.dir)
        assertEquals(1, store.records().size)
        assertEquals(ModelFamily.WHISPER, second.family)
        assertEquals(mapOf("whisper.language" to "ar", "whisper.task" to "translate"), second.options)
        assertEquals(listOf("ar"), second.languages)
    }

    @Test
    fun `modelType default is family-aware`() = runTest {
        // No explicit modelType: WHISPER/SENSE_VOICE persist "" (never a transducer
        // modelType on a non-transducer record), TRANSDUCER keeps "nemo_transducer".
        val whisper = importer.importFromDirectory(whisperSourceDir(), family = ModelFamily.WHISPER)
        assertEquals("", whisper.modelType)
        assertEquals(ModelFamily.WHISPER, whisper.family)

        val senseVoice = importer.importFromDirectory(senseVoiceSourceDir(), family = ModelFamily.SENSE_VOICE)
        assertEquals("", senseVoice.modelType)

        val transducer = importer.importFromDirectory(sourceDir())
        assertEquals("nemo_transducer", transducer.modelType)
    }

    @Test
    fun `family CTC without an explicit modelType is rejected`() = runTest {
        val dir = tmp.newFolder("ctc")
        File(dir, "v3_ctc.int8.onnx").writeBytes(ByteArray(maxOf(16, 2048)) { if (it == 0) 8 else 4 })
        File(dir, "tokens.txt").writeText((0..99).joinToString("\n") { "tok$it $it" })

        val result = runCatching {
            importer.importFromDirectory(dir, family = ModelFamily.CTC)
        }

        assertTrue(result.isFailure)
        assertTrue(
            "error must mirror the entry-JSON rule: ${result.exceptionOrNull()?.message}",
            result.exceptionOrNull()?.message?.contains("CTC family requires an explicit modelType") == true)
        assertEquals(0, store.records().size)
    }

    @Test
    fun `an explicit modelType incoherent with the family is rejected at import time`() = runTest {
        // Seventh review round: without this guard the pair persists and the
        // app native-exits exit(255) at first load; resolveModelType is the
        // one path every funnel converges on.
        val dir = tmp.newFolder("badpair")
        File(dir, "v3_ctc.int8.onnx").writeBytes(ByteArray(maxOf(16, 2048)) { if (it == 0) 8 else 4 })
        File(dir, "tokens.txt").writeText((0..99).joinToString("\n") { "tok$it $it" })

        val result = runCatching {
            importer.importFromDirectory(dir, family = ModelFamily.TRANSDUCER, modelType = "nemo_ctc")
        }

        assertTrue(result.isFailure)
        assertTrue(
            "error must name the pair and the accepted values: ${result.exceptionOrNull()?.message}",
            result.exceptionOrNull()?.message?.contains("not valid for TRANSDUCER") == true)
        assertEquals(0, store.records().size)
    }

    @Test
    fun `disk pre-flight blocks imports larger than available space`() = runTest {
        val smallRoot = tmp.newFolder("tiny-root")
        val tightImporter = ExternalModelImporter(store, filesRoot = { smallRoot }, uuid = { "0123456789abcdef" })
        // TemporaryFolder cannot shrink usableSpace; instead verify the guard fires by
        // faking a huge source: a sparse file whose length exceeds the free space heuristic.
        val src = tmp.newFolder("huge")
        val huge = File(src, "encoder.onnx")
        // Length only, no allocation: the pre-flight reads lengths, RandomAccessFile sets them sparsely.
        createSparse(huge, sparseLengthBiggerThanFreeSpace(src))
        File(src, "decoder.onnx").writeBytes(ByteArray(2048) { if (it == 0) 8 else 4 })
        File(src, "joiner.onnx").writeBytes(ByteArray(2048) { if (it == 0) 8 else 4 })
        File(src, "tokens.txt").writeText((0..99).joinToString(" ") { "tok$it $it" })

        val result = runCatching { tightImporter.importFromDirectory(src) }
        assertTrue(result.isFailure)
    }

    @Test
    fun `local import missing the onnx sidecar its encoder references fails loudly`() = runTest {
        // Split encoder whose protobuf references an external-data sidecar that is
        // NOT in the folder: the import must fail here naming the sidecar, not at
        // engine load time.
        val dir = tmp.newFolder("split-missing-sidecar")
        File(dir, "some_encoder_int8.onnx").writeBytes(
            ByteArray(2048) { if (it == 0) 8 else 1 } + "vocab_size=1024 subsampling_factor=8 ".toByteArray() +
                metadataProp("model_type", "nemo_transducer") +
                "some_encoder_int8.onnx.data".toByteArray())
        File(dir, "some_decoder.onnx").writeBytes(ByteArray(maxOf(16, 2048)) { if (it == 0) 8 else 2 })
        File(dir, "some_joiner.onnx").writeBytes(ByteArray(maxOf(16, 2048)) { if (it == 0) 8 else 3 })
        File(dir, "tokens.txt").writeText((0..99).joinToString("\n") { "tok$it $it" })

        val result = runCatching { importer.importFromDirectory(dir) }

        assertTrue(result.isFailure)
        assertTrue(
            "error must name the missing sidecar: ${result.exceptionOrNull()?.message}",
            result.exceptionOrNull()?.message?.contains("some_encoder_int8.onnx.data") == true)
        assertEquals(0, store.records().size)
    }

    @Test
    fun `url import of a stray non-HF non-json url fails naming the accepted forms`() = runTest {
        val result = runCatching {
            importer.importFromUrl("https://example.com/downloads/model.zip")
        }

        assertTrue(result.isFailure)
        val message = result.exceptionOrNull()?.message
        assertTrue("error must name the url: $message", message?.contains("https://example.com/downloads/model.zip") == true)
        assertTrue("error must name the HF repo form: $message", message?.contains("HuggingFace repository") == true)
        assertTrue("error must name the entry JSON form: $message", message?.contains(".json") == true)
        assertEquals(0, store.records().size)
    }

    @org.junit.Test
    fun `blob entry urls are rewritten to resolve and other urls pass through`() {
        // TASK-900 (GH #160): the HF web /blob/ link serves HTML, not the
        // file; the import must fetch the canonical /resolve/ form.
        assertEquals(
            "https://huggingface.co/pantinor/transcribepsy-250m-eu-sherpa/resolve/main/entry.json",
            ExternalModelImporter.canonicalizeEntryUrl(
                "https://huggingface.co/pantinor/transcribepsy-250m-eu-sherpa/blob/main/entry.json"))
        assertEquals(
            "https://huggingface.co/pantinor/transcribepsy-250m-eu-sherpa/resolve/main/entry.json",
            ExternalModelImporter.canonicalizeEntryUrl(
                "https://huggingface.co/pantinor/transcribepsy-250m-eu-sherpa/resolve/main/entry.json"))
        assertEquals(
            "https://raw.githubusercontent.com/RisorseArtificiali/anti-vocale/main/app/src/main/assets/external-catalog/turkish.json",
            ExternalModelImporter.canonicalizeEntryUrl(
                "https://raw.githubusercontent.com/RisorseArtificiali/anti-vocale/main/app/src/main/assets/external-catalog/turkish.json"))
    }

    // ==================== schema-1 CDN-manifest imports (2026-11-07) ====================
    // Real-path pins through [importFromEntryJson] against a localhost server
    // ([LocalModelServer]): fetch, sniff, synthesize, download, verify, and
    // register, with zero production seams faked.

    @Test
    fun `schema-1 manifest import registers the record with the index metadata`() = runTest {
        LocalModelServer().use { server ->
            val manifestUrl = server.serveSchema1Manifest(model = "fritter-streaming")
            val record = importer.importFromEntryJson(
                manifestUrl,
                displayName = "Fritter Streaming English int8 (Nemotron 0.6B, CC-BY-NC)",
                licence = "CC-BY-NC-4.0",
                languages = listOf("en"),
                streaming = true)
            assertEquals("Fritter Streaming English int8 (Nemotron 0.6B, CC-BY-NC)", record.displayName)
            assertEquals(listOf("en"), record.languages)
            assertTrue(record.streaming)
            // The bundled-Nemotron pattern: the streaming synthesis clears the
            // modelType so the nemo_transducer metadata trio is not demanded.
            assertEquals("", record.modelType)
            assertEquals("CC-BY-NC-4.0", record.licence)
            assertEquals(ExternalModelSource.URL, record.source)
            assertEquals(manifestUrl, record.sourceUrl)
            assertEquals(LocalModelServer.CANONICAL_FILES.toSet(), record.files.keys)
            assertTrue(record.files.values.all { it.verified })
        }
    }

    @Test
    fun `schema-1 manifest bare import of a streaming model is rejected naming the catalog entry`() = runTest {
        LocalModelServer().use { server ->
            val manifestUrl = server.serveSchema1Manifest(model = "fritter-streaming")
            try {
                importer.importFromEntryJson(manifestUrl)
                fail("a bare import of a streaming-named manifest must reject")
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message!!.contains("catalog entry"))
            }
            assertEquals(0, store.records().size)
        }
    }

    @Test
    fun `legacy entry json with an index streaming flag records streaming with the cleared model type`() = runTest {
        // R1: the entry claims an OFFLINE NeMo export (modelType
        // nemo_transducer); the index-picked streaming flag flips it, and the
        // merge must ALSO clear the modelType or the record dies at first
        // decode (the TASK-720 process-abort class).
        LocalModelServer().use { server ->
            server.serveSchema1Manifest(model = "fritter")  // serves the four files
            fun pin(name: String) = pinOf(server, name)
            val entryJson = """
                {"name":"Fritter English int8","languages":["en"],"family":"TRANSDUCER",
                 "modelType":"nemo_transducer",
                 "files":[
                   {"name":"encoder.int8.onnx","url":"${server.baseUrl}encoder.int8.onnx",
                    "sha256":"${pin("encoder.int8.onnx").first}","size":${pin("encoder.int8.onnx").second}},
                   {"name":"decoder.int8.onnx","url":"${server.baseUrl}decoder.int8.onnx",
                    "sha256":"${pin("decoder.int8.onnx").first}","size":${pin("decoder.int8.onnx").second}},
                   {"name":"joiner.int8.onnx","url":"${server.baseUrl}joiner.int8.onnx",
                    "sha256":"${pin("joiner.int8.onnx").first}","size":${pin("joiner.int8.onnx").second}},
                   {"name":"tokens.txt","url":"${server.baseUrl}tokens.txt",
                    "sha256":"${pin("tokens.txt").first}","size":${pin("tokens.txt").second}}
                 ]}
            """.trimIndent()
            val entryUrl = server.serve("entry.json", entryJson)
            val record = importer.importFromEntryJson(entryUrl, streaming = true)
            assertTrue(record.streaming)
            assertEquals("", record.modelType)
            assertEquals("Fritter English int8", record.displayName)
        }
    }

    @Test
    fun `a licence-less re-import preserves the recorded licence`() = runTest {
        // R3a: the sourceUrl/linkedCatalog carry-preservation rule, applied to
        // licence: a plain re-import must not erase what the original import
        // recorded.
        val src = sourceDir()
        val first = importer.importFromDirectory(src, licence = "CC-BY-NC-4.0")
        assertEquals("CC-BY-NC-4.0", first.licence)
        val second = importer.importFromDirectory(src)
        assertEquals(first.id, second.id)
        assertEquals("CC-BY-NC-4.0", second.licence)
        // A fresh declaration still refreshes.
        val third = importer.importFromDirectory(src, licence = "Apache-2.0")
        assertEquals("Apache-2.0", third.licence)
    }

    /** sha256+size of a document already registered on [server] (test-side mirror of the manifest pins). */
    private fun pinOf(server: LocalModelServer, path: String): Pair<String, Long> {
        val bytes = java.net.URL(server.baseUrl + path).openStream().use { it.readBytes() }
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        return sha to bytes.size.toLong()
    }

    // ==================== TASK-969: transient-download retry ====================

    @Test
    fun `a transient 503 on one file rides the retry ladder and the import completes`() = runTest {
        LocalModelServer().use { server ->
            val manifestUrl = server.serveSchema1Manifest(model = "fritter-streaming")
            // Two CDN hiccups on the big file, then the pinned bytes: without
            // the ladder the first 503 fails the import outright, so the
            // completed record IS the proof the retries ran.
            server.failNext("encoder.int8.onnx", failures = 2)
            importer.transientDownloadRetryMs = longArrayOf(0, 0, 0)

            val record = importer.importFromEntryJson(
                manifestUrl,
                displayName = "Fritter Streaming English int8 (Nemotron 0.6B, CC-BY-NC)",
                licence = "CC-BY-NC-4.0",
                languages = listOf("en"),
                streaming = true)
            assertEquals(LocalModelServer.CANONICAL_FILES.toSet(), record.files.keys)
            assertTrue("the flaky file verified against its pin after the retries",
                record.files.values.all { it.verified })
            assertEquals("two failed attempts plus the successful one", 3,
                server.requestsServed("encoder.int8.onnx"))
        }
    }

    @Test
    fun `an exhausted retry ladder fails the import and cleans the partial dir`() = runTest {
        LocalModelServer().use { server ->
            val manifestUrl = server.serveSchema1Manifest(model = "fritter-streaming")
            server.failNext("encoder.int8.onnx", failures = 99)
            importer.transientDownloadRetryMs = longArrayOf(0, 0, 0)

            val outcome = kotlin.runCatching {
                importer.importFromEntryJson(
                    manifestUrl,
                    displayName = "Fritter Streaming English int8",
                    licence = "CC-BY-NC-4.0",
                    languages = listOf("en"),
                    streaming = true)
            }
            assertTrue(outcome.isFailure)
            assertEquals("no record persisted", 0, store.records().size)
            assertEquals("the cleanup removed the partial target dir", 0, filesRoot.listFiles()?.size)
            assertEquals("initial attempt plus the whole ladder", 4,
                server.requestsServed("encoder.int8.onnx"))
        }
    }

    @Test
    fun `a hard 404 fails after exactly one attempt`() = runTest {
        LocalModelServer().use { server ->
            val manifestUrl = server.serveSchema1Manifest(model = "fritter-streaming")
            // One 404, then the good bytes WOULD be served: a policy that
            // wrongly retried hard 4xx would ride the ladder and succeed;
            // the strict taxonomy must fail fast on attempt one.
            server.failNext("encoder.int8.onnx", failures = 1, status = 404)
            importer.transientDownloadRetryMs = longArrayOf(0, 0, 0)

            val outcome = kotlin.runCatching {
                importer.importFromEntryJson(
                    manifestUrl,
                    displayName = "Fritter Streaming English int8",
                    licence = "CC-BY-NC-4.0",
                    languages = listOf("en"),
                    streaming = true)
            }
            assertTrue(outcome.isFailure)
            assertEquals("a gone file is honest failure, not a ladder delay", 1,
                server.requestsServed("encoder.int8.onnx"))
            assertEquals(0, store.records().size)
        }
    }

    @Test
    fun `the transient taxonomy admits network errors and server-side codes only`() {
        // The filter handed to the shared ladder (isRetryable): the DNS
        // churn, timeout, and reset shapes arrive as NetworkError since the
        // connect/read boxing; 429 and 5xx clear with time; every other
        // 4xx, auth, and the stale-temp signal are not this ladder's to
        // retry (416 keeps its own unconditional recovery in the shared
        // loop).
        fun http(code: Int) = com.antivocale.app.data.download.DownloadException.HttpError(
            code, "Download failed: HTTP $code")
        assertTrue(importer.isTransientDownloadFailure(
            com.antivocale.app.data.download.DownloadException.NetworkError("reset")))
        assertTrue(importer.isTransientDownloadFailure(http(429)))
        assertTrue(importer.isTransientDownloadFailure(http(503)))
        assertFalse(importer.isTransientDownloadFailure(http(404)))
        assertFalse(importer.isTransientDownloadFailure(
            com.antivocale.app.data.download.DownloadException.Unauthorized("401")))
        assertFalse(importer.isTransientDownloadFailure(
            com.antivocale.app.data.download.DownloadException.RangeNotSatisfiable("416")))
    }
}
