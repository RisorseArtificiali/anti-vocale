package com.antivocale.app.testing

import com.antivocale.app.data.ExternalModelListJson
import com.antivocale.app.data.ExternalModelRecord
import com.antivocale.app.data.ExternalModelSource
import com.antivocale.app.data.ExternalModelImportOperations
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.data.FilePin
import com.antivocale.app.data.ModelFamily
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.optStringList
import com.antivocale.app.transcription.BuiltInBackendIds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * Tests the pure op handling of the debug SPI (TASK-409) against the shared
 * fakes; the thin Hilt receiver (debug source set) is not unit-testable
 * without the DI graph, which is why the ops live in [TestSpiOps].
 */
class TestSpiOpsTest {

    private lateinit var fake: FakePreferencesManager
    private lateinit var ops: TestSpiOps

    /** Captures the url and answers with a fixture record; no network in unit tests. */
    private class FakeImporter(
        var lastUrl: String? = null,
        /** TASK-984: when set, the URL import suspends on it first, so the
         *  async-dispatch tests can hold one import in flight. */
        var gate: CompletableDeferred<Unit>? = null,
        var lastFamily: ModelFamily? = null,
        var lastModelType: String? = null,
        var lastDisplayName: String? = null,
        var lastLicence: String? = null,
        var lastStreaming: Boolean? = null,
        val answer: (String) -> ExternalModelRecord,
    ) : ExternalModelImportOperations {
        override suspend fun importFromDirectory(
            src: java.io.File,
            modelType: String?,
            family: ModelFamily,
            options: Map<String, String>,
            languages: List<String>,
            streaming: Boolean,
            displayName: String?,
            linkedCatalog: com.antivocale.app.data.LinkedCatalogRef?,
            licence: String?,
        ): ExternalModelRecord = throw UnsupportedOperationException("not used in this test")

        override suspend fun importFromTreeUri(
            context: android.content.Context,
            treeUri: android.net.Uri,
            modelType: String?,
            family: ModelFamily,
            options: Map<String, String>,
            languages: List<String>,
            streaming: Boolean,
        ): ExternalModelRecord = answer("tree")

        override suspend fun importFromUrl(
            url: String,
            modelType: String?,
            family: ModelFamily,
            options: Map<String, String>,
            languages: List<String>,
            streaming: Boolean,
            onProgress: com.antivocale.app.data.ExternalImportProgress,
        ): ExternalModelRecord {
            lastUrl = url
            lastFamily = family
            lastModelType = modelType
            return answer("fromurl")
        }

        override suspend fun importFromUrlWithMetadata(
            url: String,
            displayName: String?,
            licence: String?,
            modelType: String?,
            options: Map<String, String>,
            family: ModelFamily,
            languages: List<String>,
            streaming: Boolean,
            onProgress: com.antivocale.app.data.ExternalImportProgress,
        ): ExternalModelRecord {
            gate?.await()
            lastUrl = url
            lastDisplayName = displayName
            lastLicence = licence
            lastStreaming = streaming
            lastFamily = family
            lastModelType = modelType
            return answer("fromurl")
        }
    }

    private lateinit var fakeImporter: FakeImporter

    @Before
    fun setUp() {
        fake = FakePreferencesManager()
        fakeImporter = FakeImporter(answer = { record(it) })
        ops = TestSpiOps(fake, ExternalModelStore(fake), fakeImporter)
    }

    @After
    fun tearDown() {
        // The deprecated-refusal test seeds a synthetic catalog into the
        // process-global BundledCatalog cache; leaving it would poison
        // classes that rely on the lazy real-asset parse (2026-12-24 suite:
        // the refinement-gate test failed purely on this execution order).
        com.antivocale.app.transcription.seedCatalogForTest()
    }

    private fun record(
        id: String = "a1b2c3d4e5f6",
        // The record_delete tests pass a temp dir: the deleter really calls
        // deleteRecursively() on it, and the default Android path must never
        // be touched on the host (the ModelViewModelExternalImportTest
        // delete-row precedent).
        dir: String = "/data/user/0/com.antivocale.app/files/models/external/gigaam-v3-$id",
    ) = ExternalModelRecord(
        id = id,
        displayName = "GigaAM v3",
        dir = dir,
        family = ModelFamily.TRANSDUCER,
        modelType = "nemo_transducer",
        languages = listOf("ru"),
        source = ExternalModelSource.LOCAL,
        sourceUrl = null,
        files = mapOf(
            "encoder.int8.onnx" to FilePin("aa", verified = true),
            "tokens.txt" to FilePin("bb", verified = false),
        ),
        sizeBytes = 326_322_304L,
        importedAt = 1_755_000_000_000L,
    )

    @Test
    fun `get returns the full state shape with per-backend saved paths`() = runTest {
        fake._vadEnabled.value = true
        fake._threadCount.value = 6
        fake._inferenceProvider.value = "cpu"
        fake._transcriptionLanguage.value = "it"
        fake._transcriptionBackend.value = BuiltInBackendIds.WHISPER
        fake._sherpaModelPath(BuiltInBackendIds.WHISPER).value = "/m/whisper"

        val raw = ops.handle(TestSpiOps.OP_GET)
        assertFalse("responses must stay single-line for logcat grep", raw.contains('\n'))
        val json = JSONObject(raw)
        assertTrue(json.getBoolean("vadEnabled"))
        assertEquals(6, json.getInt("threadCount"))
        assertEquals("cpu", json.getString("inferenceProvider"))
        assertEquals("it", json.getString("transcriptionLanguage"))
        assertEquals(BuiltInBackendIds.WHISPER, json.getString("transcriptionBackend"))
        assertEquals("/m/whisper", json.getString("activeModelPath"))
        val paths = json.getJSONObject("paths")
        assertEquals("/m/whisper", paths.getString(BuiltInBackendIds.WHISPER))
        for (id in BuiltInBackendIds.ALL + "llm") {
            assertTrue("every static backend appears in paths", paths.has(id))
        }
        assertTrue("unset paths serialize as null", paths.isNull(BuiltInBackendIds.PARAKEET))
    }

    @Test
    fun `get resolves the llm backend to the generic model path`() = runTest {
        fake._transcriptionBackend.value = "llm"
        fake._modelPath.value = "/m/gemma.taskml"

        val json = JSONObject(ops.handle(TestSpiOps.OP_GET))
        assertEquals("/m/gemma.taskml", json.getString("activeModelPath"))
        assertEquals("/m/gemma.taskml", json.getJSONObject("paths").getString("llm"))
    }

    @Test
    fun `get resolves an external backend to the record dir`() = runTest {
        val rec = record()
        fake._externalModelsJson.value = ExternalModelListJson.encode(listOf(rec))
        fake._transcriptionBackend.value = rec.backendId

        val json = JSONObject(ops.handle(TestSpiOps.OP_GET))
        assertEquals(rec.dir, json.getString("activeModelPath"))
    }

    @Test
    fun `set on a text key acks the truncated value it will store`() = runTest {
        // TASK-485: a 600-char prompt send used to ack 600 and read back 500.
        val long = "x".repeat(600)
        val json = JSONObject(ops.handle(TestSpiOps.OP_SET, key = "summary_prompt", value = long))
        assertEquals(500, json.getString("value").length)
        assertEquals(500, fake._summaryPrompt.value.length)

        val cleared = JSONObject(ops.handle(TestSpiOps.OP_GET))
        assertEquals(500, cleared.getString("summaryPrompt").length)

        // Only the prompt savers cap: a verbatim text key must ack in full.
        val url = JSONObject(
            ops.handle(TestSpiOps.OP_SET, key = "external_catalog_url", value = "u".repeat(600))
        )
        assertEquals(600, url.getString("value").length)
    }

    @Test
    fun `set vad writes through and parses booleans strictly`() = runTest {
        val json = JSONObject(ops.handle(TestSpiOps.OP_SET, key = "vad", value = "true"))
        assertEquals(TestSpiOps.OP_SET, json.getString("op"))
        assertEquals("vad", json.getString("key"))
        assertTrue(fake._vadEnabled.value)

        assertTrue(
            "non-boolean value is rejected, not silently coerced",
            JSONObject(ops.handle(TestSpiOps.OP_SET, key = "vad", value = "yes"))
                .getString("error").contains("vad"))
    }

    @Test
    fun `set progressive writes through and parses booleans strictly`() = runTest {
        // 2026-09-04 device session: the only state the SPI could not reach,
        // six UI taps to flip. Same strict-boolean contract as vad.
        val json = JSONObject(ops.handle(TestSpiOps.OP_SET, key = "progressive", value = "false"))
        assertEquals("progressive", json.getString("key"))
        assertFalse(fake._progressiveTranscription.value)

        // "True" (not "1"): toBooleanOrNull would also reject "1", so the
        // case variant is what pins the STRICT parser against a silent
        // relaxation; the vad test's "yes" cannot discriminate.
        assertTrue(
            JSONObject(ops.handle(TestSpiOps.OP_SET, key = "progressive", value = "True"))
                .getString("error").contains("progressive"))
    }

    @Test
    fun `set subtitle_timeout writes through and rejects non-positive values`() = runTest {
        // TASK-515: the choice timeout pref drives the worker delay; the SPI
        // accepts any positive int so a device test can arm a fast timeout.
        val json = JSONObject(ops.handle(TestSpiOps.OP_SET, key = "subtitle_timeout", value = "2"))
        assertEquals("subtitle_timeout", json.getString("key"))
        assertEquals(2, fake._subtitleChoiceTimeout.value)

        assertTrue(
            JSONObject(ops.handle(TestSpiOps.OP_SET, key = "subtitle_timeout", value = "0"))
                .getString("error").contains("subtitle_timeout"))
        assertTrue(
            JSONObject(ops.handle(TestSpiOps.OP_SET, key = "subtitle_timeout", value = "5min"))
                .getString("error").contains("subtitle_timeout"))
    }

    @Test
    fun `set keep_alive writes through and rejects non-positive values`() = runTest {
        // TASK-451: the keep-alive pref gates the LLM idle timer; zero or
        // negative minutes would fall back to the default silently, so the
        // SPI rejects them at write time.
        val json = JSONObject(ops.handle(TestSpiOps.OP_SET, key = "keep_alive", value = "1"))
        assertEquals("keep_alive", json.getString("key"))
        assertEquals(1, fake._keepAliveTimeout.value)

        assertTrue(
            JSONObject(ops.handle(TestSpiOps.OP_SET, key = "keep_alive", value = "0"))
                .getString("error").contains("keep_alive"))
        assertTrue(
            JSONObject(ops.handle(TestSpiOps.OP_SET, key = "keep_alive", value = "soon"))
                .getString("error").contains("keep_alive"))
    }

    @Test
    fun `set threads writes through and rejects non-positive values`() = runTest {
        // sherpa-onnx rejects num_threads < 1 at recognizer load, so a 0
        // stored here would brick the next cold start (verified against the
        // v1.13.5 .so during the 2026-09-08 review).
        JSONObject(ops.handle(TestSpiOps.OP_SET, key = "threads", value = "4"))
        assertEquals(4, fake._threadCount.value)

        for (bad in listOf("four", "0", "-2")) {
            assertTrue(
                JSONObject(ops.handle(TestSpiOps.OP_SET, key = "threads", value = bad))
                    .getString("error").contains("threads"))
        }
        assertEquals("a rejected value must not overwrite the saved preference", 4, fake._threadCount.value)
    }

    @Test
    fun `set whats_new_version arms the popup and rejects negative values`() = runTest {
        // TASK-929 device trial: the What's-New probe pops only when the
        // stored versionCode differs from the running one; 0 is the arm
        // value on purpose (the never-shown sentinel), unlike the strictly
        // positive keys above.
        JSONObject(ops.handle(TestSpiOps.OP_SET, key = "whats_new_version", value = "0"))
        assertEquals(0, fake._whatsNewLastShownVersion.value)

        JSONObject(ops.handle(TestSpiOps.OP_SET, key = "whats_new_version", value = "11500"))
        assertEquals(11500, fake._whatsNewLastShownVersion.value)

        for (bad in listOf("soon", "-1")) {
            assertTrue(
                JSONObject(ops.handle(TestSpiOps.OP_SET, key = "whats_new_version", value = bad))
                    .getString("error").contains("whats_new_version"))
        }
        assertEquals("a rejected value must not overwrite the saved preference", 11500, fake._whatsNewLastShownVersion.value)
    }

    @Test
    fun `set provider writes through and rejects values the app would silently map to cpu`() = runTest {
        ops.handle(TestSpiOps.OP_SET, key = "provider", value = "nnapi")
        assertEquals("nnapi", fake._inferenceProvider.value)

        val error = JSONObject(ops.handle(TestSpiOps.OP_SET, key = "provider", value = "gpu"))
            .getString("error")
        assertTrue(error.contains("gpu"))
        assertEquals("nnapi", fake._inferenceProvider.value)
    }

    @Test
    fun `set backend accepts catalog llm and external ids`() = runTest {
        ops.handle(TestSpiOps.OP_SET, key = "backend", value = BuiltInBackendIds.QWEN3_ASR)
        assertEquals(BuiltInBackendIds.QWEN3_ASR, fake._transcriptionBackend.value)

        ops.handle(TestSpiOps.OP_SET, key = "backend", value = "llm")
        assertEquals("llm", fake._transcriptionBackend.value)

        ops.handle(TestSpiOps.OP_SET, key = "backend", value = "external:a1b2c3d4e5f6")
        assertEquals("external:a1b2c3d4e5f6", fake._transcriptionBackend.value)
    }

    @Test
    fun `set backend rejects unknown ids without writing`() = runTest {
        val error = JSONObject(ops.handle(TestSpiOps.OP_SET, key = "backend", value = "no-such-backend"))
            .getString("error")
        assertTrue(error.contains("no-such-backend"))
        assertEquals(
            "a rejected backend must not overwrite the saved preference",
            PreferencesManager.DEFAULT_TRANSCRIPTION_BACKEND,
            fake._transcriptionBackend.value,
        )
    }

    @Test
    fun `set language writes through`() = runTest {
        ops.handle(TestSpiOps.OP_SET, key = "language", value = "de")
        assertEquals("de", fake._transcriptionLanguage.value)
    }

    @Test
    fun `set model_path writes the generic preference`() = runTest {
        ops.handle(TestSpiOps.OP_SET, key = "model_path", value = "/m/gemma.taskml")
        assertEquals("/m/gemma.taskml", fake._modelPath.value)
    }

    @Test
    fun `set sherpa_path writes the keyed preference for the entry id`() = runTest {
        val json = JSONObject(
            ops.handle(TestSpiOps.OP_SET, key = "sherpa_path", value = "/m/parakeet", entry = BuiltInBackendIds.PARAKEET))
        assertEquals("sherpa_path", json.getString("key"))
        assertEquals(BuiltInBackendIds.PARAKEET, json.getString("entry"))
        assertEquals("/m/parakeet", fake._sherpaModelPath(BuiltInBackendIds.PARAKEET).value)
    }

    @Test
    fun `set sherpa_path requires a valid catalog entry`() = runTest {
        val missing = JSONObject(ops.handle(TestSpiOps.OP_SET, key = "sherpa_path", value = "/m/x"))
            .getString("error")
        assertTrue(missing.contains("entry"))

        val unknown = JSONObject(
            ops.handle(TestSpiOps.OP_SET, key = "sherpa_path", value = "/m/x", entry = "not-a-catalog-id"))
            .getString("error")
        assertTrue(unknown.contains("not-a-catalog-id"))
    }

    @Test
    fun `set with an unknown key returns an error listing the supported keys`() = runTest {
        val json = JSONObject(ops.handle(TestSpiOps.OP_SET, key = "nope", value = "1"))
        assertTrue(json.getString("error").contains("nope"))
        assertEquals(ops.SET_KEYS, json.getJSONArray("supportedKeys").optStringList())
    }

    @Test
    fun `set without key or value returns errors`() = runTest {
        assertTrue(ops.handle(TestSpiOps.OP_SET).contains("missing key"))
        assertTrue(ops.handle(TestSpiOps.OP_SET, key = "vad").contains("missing value"))
    }

    @Test
    fun `set summarize writes through and parses booleans strictly`() = runTest {
        // 2026-09-08 session: the summary-pass memory measurement needed this
        // toggle and found the SPI could not reach it (maintainer rule: add
        // every missing key, same session).
        JSONObject(ops.handle(TestSpiOps.OP_SET, key = "summarize", value = "true"))
        assertTrue(fake._summarizeEnabled.value)

        assertTrue(
            JSONObject(ops.handle(TestSpiOps.OP_SET, key = "summarize", value = "on"))
                .getString("error").contains("summarize"))
    }

    @Test
    fun `set theme and swipe_action write through and reject values the dropdown never offers`() = runTest {
        ops.handle(TestSpiOps.OP_SET, key = "theme", value = "TELEGRAM")
        assertEquals("TELEGRAM", fake._themePreference.value)
        ops.handle(TestSpiOps.OP_SET, key = "swipe_action", value = "IMMEDIATE_DELETE")
        assertEquals("IMMEDIATE_DELETE", fake._swipeActionMode.value)

        assertTrue(
            JSONObject(ops.handle(TestSpiOps.OP_SET, key = "theme", value = "dark"))
                .getString("error").contains("dark"))
        assertTrue(
            JSONObject(ops.handle(TestSpiOps.OP_SET, key = "swipe_action", value = "DELETE"))
                .getString("error").contains("DELETE"))
    }

    @Test
    fun `set output_folder writes the uri and blank clears it to null`() = runTest {
        ops.handle(TestSpiOps.OP_SET, key = "output_folder", value = "content://tree/primary%3ATranscripts")
        assertEquals("content://tree/primary%3ATranscripts", fake._outputFolderUri.value)

        ops.handle(TestSpiOps.OP_SET, key = "output_folder", value = "")
        assertEquals(null, fake._outputFolderUri.value)
    }

    @Test
    fun `get exposes the summary prompt override`() = runTest {
        fake._summaryPrompt.value = "custom"

        val json = JSONObject(ops.handle(TestSpiOps.OP_GET))
        assertEquals("custom", json.getString("summaryPrompt"))
    }

    @Test
    fun `get exposes the summary output and ui preferences`() = runTest {
        fake._summarizeEnabled.value = true
        fake._swipeActionMode.value = "IMMEDIATE_DELETE"
        fake._outputFolderUri.value = "content://tree/x"

        val json = JSONObject(ops.handle(TestSpiOps.OP_GET))
        assertTrue(json.getBoolean("summarizeEnabled"))
        assertEquals("IMMEDIATE_DELETE", json.getString("swipeActionMode"))
        assertEquals("content://tree/x", json.getString("outputFolderUri"))

        fake._outputFolderUri.value = null
        assertTrue(
            "unset folder serializes as null",
            JSONObject(ops.handle(TestSpiOps.OP_GET)).isNull("outputFolderUri"))
    }

    /** TASK-649: a null value (the shell drops empty --es extras) is the
     *  documented blank-clear for these keys, not a malformed broadcast. */
    @Test
    fun `null value clears the blank-clearing keys instead of erroring`() = runTest {
        val json = org.json.JSONObject(
            ops.handle(TestSpiOps.OP_SET, key = "external_catalog_url", value = null))
        assertFalse("must not error: ${json}", json.has("error"))
    }

    @Test
    fun `every SET_KEYS entry dispatches a valid sample without error`() = runTest {
        // The completeness guard: SET_KEYS derives from the dispatch tables,
        // so a key that parses nothing (or a table key missing from help)
        // fails here rather than surfacing mid device session.
        val samples = mapOf(
            "punctuation" to "auto", "provider" to "cpu", "swipe_action" to "REVEAL",
            "speaker_sensitivity" to "BALANCED", "reading_mode" to "SHEET",
            "theme" to "DEFAULT", "theme_mode" to "SYSTEM", "text_scale" to "LARGE", "punctuation_prompt" to "p",
            "default_prompt" to "d",
            "summary_prompt" to "s", "summary_preset" to "action_items",
            "external_catalog_url" to "https://x",
            "output_folder" to "", "keep_alive" to "5", "subtitle_timeout" to "5", "threads" to "4",
            "whats_new_version" to "0",
            "backend" to "llm", "refinement_model" to "llm", "language" to "auto", "model_path" to "/m",
            "model_filter_language" to "it",
            "sherpa_path" to "/m", "transcript_export_format" to "SRT", "markdown_content" to "BOTH",
            "signature_position" to "append", "signature_text" to "sig",
            "biasing_score" to "2.5",
        )
        for (key in ops.SET_KEYS) {
            val sample = samples[key] ?: "true"
            val json = JSONObject(
                ops.handle(TestSpiOps.OP_SET, key = key, value = sample, entry = if (key == "sherpa_path") BuiltInBackendIds.PARAKEET else null))
            assertFalse("'$key' must dispatch '$sample', got: $json", json.has("error"))
        }
    }

    @Test
    fun `records lists every record with its derived backend id`() = runTest {
        val rec = record()
        fake._externalModelsJson.value = ExternalModelListJson.encode(listOf(rec))

        val json = JSONObject(ops.handle(TestSpiOps.OP_RECORDS))
        assertEquals(1, json.getInt("count"))
        val first = json.getJSONArray("records").getJSONObject(0)
        assertEquals(rec.id, first.getString("id"))
        assertEquals(rec.displayName, first.getString("displayName"))
        assertEquals(rec.family.name, first.getString("family"))
        assertEquals(rec.dir, first.getString("dir"))
        assertEquals(rec.backendId, first.getString("backendId"))
        assertEquals(rec.languages, first.getJSONArray("languages").optStringList())
    }

    @Test
    fun `record delete removes the record and tolerates the backend prefix`() = runTest {
        val dir = java.nio.file.Files.createTempDirectory("spi-record-delete").toFile()
        dir.resolve("encoder.int8.onnx").writeText("payload")
        val rec = record(dir = dir.absolutePath)
        fake._externalModelsJson.value = ExternalModelListJson.encode(listOf(rec))

        val json = JSONObject(ops.handle(TestSpiOps.OP_RECORD_DELETE, value = rec.backendId))
        assertTrue(json.getBoolean("deleted"))
        assertEquals(rec.id, json.getString("id"))
        // Nothing pointed at the record: the one-call cleanup reports no resets.
        assertFalse(json.getBoolean("resetActiveBackend"))
        assertFalse(json.getBoolean("clearedRefinementPin"))
        // The files went with the record.
        assertFalse(dir.exists())

        val after = JSONObject(ops.handle(TestSpiOps.OP_RECORDS))
        assertEquals(0, after.getInt("count"))
        // An unknown id stays idempotent: no error, deleted=false, no side effects.
        val unknown = JSONObject(ops.handle(TestSpiOps.OP_RECORD_DELETE, value = "no-such-id"))
        assertFalse(unknown.getBoolean("deleted"))
    }

    @Test
    fun `record delete resets the active backend and refinement pin that pointed at it`() = runTest {
        val dir = java.nio.file.Files.createTempDirectory("spi-record-delete").toFile()
        val rec = record(dir = dir.absolutePath)
        fake._externalModelsJson.value = ExternalModelListJson.encode(listOf(rec))
        fake._transcriptionBackend.value = rec.backendId
        fake._refinementModelBackendId.value = rec.backendId

        val json = JSONObject(ops.handle(TestSpiOps.OP_RECORD_DELETE, value = rec.id))
        assertTrue(json.getBoolean("deleted"))
        assertTrue(json.getBoolean("resetActiveBackend"))
        assertTrue(json.getBoolean("clearedRefinementPin"))
        // The UI delete's semantics: the selection lands on safe defaults,
        // never dangling at the deleted record.
        assertEquals(PreferencesManager.DEFAULT_TRANSCRIPTION_BACKEND, fake._transcriptionBackend.value)
        assertEquals("", fake._refinementModelBackendId.value)
        assertFalse(dir.exists())
        assertEquals(0, JSONObject(ops.handle(TestSpiOps.OP_RECORDS)).getInt("count"))
    }

    @Test
    fun `record delete without a value answers the error contract`() = runTest {
        val json = JSONObject(ops.handle(TestSpiOps.OP_RECORD_DELETE))
        assertTrue(json.getString("error").contains("record id"))
    }

    @Test
    fun `unload without a backend manager answers the SPI error contract, not a throw`() = runTest {
        // The unit fakes construct TestSpiOps without the manager (debug
        // receiver passes the live singleton). handle()'s runCatching must
        // convert the missing-dependency failure into the error JSON like
        // every other op; this also pins the OP_UNLOAD dispatch arm (the
        // reflection OPS test only proves the constant is listed).
        val json = JSONObject(ops.handle(TestSpiOps.OP_UNLOAD))
        assertEquals("unload", json.getString("op"))
        assertTrue(json.getString("error").contains("backend manager"))
    }

    @Test
    fun `help lists ops set keys and the PROCESS_REQUEST pointer`() = runTest {
        val json = JSONObject(ops.handle(TestSpiOps.OP_HELP))
        // help is a known op: it must NOT carry the unknown-op error (device
        // verification 2026-09-03 caught the dispatch bug this pins).
        assertFalse(json.has("error"))
        assertEquals(listOf("get", "set", "records", "record_delete", "identity_cache", "import", "import_state", "import_cancel", "import_retry", "notify_memory_error", "clipboard", "notifications", "ram_tier", "models_state", "unload", "voice_note_state", "model_download", "clear_orphaned", "bundle_export", "bundle_import", "model_present", "backup_export", "backup_import", "backup_state", "search", "log", "log_read", "log_delete", "voice_note_watermark_reset", "voice_note_simulate", "notify_text", "notify_row", "bubble_spike", "tinyasr_crash_sim", "decode_probe", "decode_probe2", "decode_probe2_state", "session_state", "session_resume", "session_pause", "session_cancel", "transcribe_file", "retranscribe", "ask_probe", "auto_copy_state", "retired_model_state", "retired_model_choose", "embed_file", "word_tap", "playback_toggle", "playback_state", "playback_stop", "benchmark", "benchmark_state", "benchmark_cancel", "text_links", "address_probe", "address_probe_state", "toast_read", "share_uri_shape", "dialog", "tour", "revision_plant", "revision_state", "help"), json.getJSONArray("ops").optStringList())
        assertEquals(ops.SET_KEYS, json.getJSONArray("setKeys").optStringList())
        assertTrue(json.getString("usage").contains("com.antivocale.app.TEST_SPI"))
        assertTrue(json.getString("transcription").contains("com.antivocale.app.PROCESS_REQUEST"))
    }

    @Test
    fun `word_tap answers the playback-not-wired error under the unit fakes`() = runTest {
        // TASK-1079: the op is context-wired on the device; under the fakes
        // it must fail closed, never half-act.
        val json = JSONObject(ops.handle(TestSpiOps.OP_WORD_TAP, value = "any"))
        assertTrue(json.has("error"))
    }

    @Test
    fun `notify_row answers the context-required error under the unit fakes`() = runTest {
        // TASK-912: the op posts through the production factory on device;
        // under the fakes it must fail closed (requireContext BEFORE the row
        // lookup, the transcribe_file order).
        val json = JSONObject(ops.handle(TestSpiOps.OP_NOTIFY_ROW, value = "any"))
        assertEquals("notify_row", json.getString("op"))
        assertTrue(json.getString("error").contains("Context"))
    }

    @Test
    fun `playback_toggle answers the dao-required error under the unit fakes`() = runTest {
        // TASK-912: same fail-closed story as word_tap: the row lookup is
        // the first dependency, so the shared fakes (no dao) name it.
        val json = JSONObject(ops.handle(TestSpiOps.OP_PLAYBACK_TOGGLE, value = "any"))
        assertTrue(json.has("error"))
        assertTrue(json.getString("error").contains("log dao"))
    }

    @Test
    fun `benchmark ops answer the coordinator-required error under the unit fakes`() = runTest {
        // TASK-912: the engine is debug-wired; the shared fakes pass no
        // coordinator, so all three ops fail closed, never half-act.
        for (op in listOf(TestSpiOps.OP_BENCHMARK, TestSpiOps.OP_BENCHMARK_STATE,
            TestSpiOps.OP_BENCHMARK_CANCEL)) {
            val json = JSONObject(ops.handle(op, value = "parakeet"))
            assertEquals(op, json.getString("op"))
            assertTrue(json.getString("error").contains("coordinator"))
        }
    }

    @Test
    fun `transcribe_file answers the context-required error under the unit fakes`() = runTest {
        // Pins the dispatch arm and the requireContext-BEFORE-validation
        // order (the share-activity-free enqueue instrument, TASK-1037).
        val json = JSONObject(ops.handle(TestSpiOps.OP_TRANSCRIBE_FILE, value = "/tmp/x.opus"))
        assertTrue(json.has("error"))
        assertTrue(json.getString("error").contains("context"))
    }

    @Test
    fun `backup ops answer the context-required error under the unit fakes`() = runTest {
        // TASK-1173: the settings-archive lane needs the app context and the
        // parts store; the shared fakes pass neither, so both ops must fail
        // closed into the error envelope (the bundle lane's story), never
        // half-act. Also pins both dispatch arms.
        for (op in listOf(TestSpiOps.OP_BACKUP_EXPORT, TestSpiOps.OP_BACKUP_IMPORT)) {
            val json = JSONObject(ops.handle(op, value = "spi.zip"))
            assertEquals(op, json.getString("op"))
            assertTrue(json.getString("error").contains("Context"))
        }
    }

    @Test
    fun `model_download answers the context-required error under the unit fakes`() = runTest {
        val json = JSONObject(ops.handle(TestSpiOps.OP_MODEL_DOWNLOAD, entry = "llm", value = "gemma-4-e2b"))
        assertTrue(json.has("error"))
        assertTrue(json.getString("error").contains("Context"))
    }

    @Test
    fun `model_download refuses a deprecated variant before any dispatch`() = runTest {
        // TASK-1222: with a context present the deprecated refusal must
        // fire in modelDownload before the foreground-service dispatch;
        // the throwing stub makes a missed refusal fail loudly. The
        // bundled catalog carries no deprecated variant since the 1.20.0
        // gemma-3n removal (TASK-1223), so the deprecated shape is seeded
        // synthetically (external catalogs may still carry it).
        com.antivocale.app.data.catalog.BundledCatalog.seed(listOf(
            com.antivocale.app.data.catalog.CatalogEntry(
                id = "test-llm",
                runtime = "litertlm",
                modelType = "",
                family = "",
                display = com.antivocale.app.data.catalog.CatalogDisplay.Resource("llm_backend_name"),
                variants = listOf(
                    com.antivocale.app.data.catalog.CatalogVariant(
                        name = "old-variant",
                        dirName = "old-variant",
                        estimatedSizeMB = 1L,
                        deprecated = true,
                        source = com.antivocale.app.data.catalog.CatalogSource(
                            kind = "huggingface", repo = "test/old"),
                        files = listOf(
                            com.antivocale.app.data.catalog.CatalogFile(name = "old.litertlm")),
                    )))))
        val context = io.mockk.mockk<android.content.Context>()
        io.mockk.every {
            androidx.core.content.ContextCompat.startForegroundService(context, any())
        } throws IllegalStateException("deprecated variant must not dispatch")
        val withContext = TestSpiOps(fake, com.antivocale.app.data.ExternalModelStore(fake), fakeImporter, context)
        val json = JSONObject(
            withContext.handle(TestSpiOps.OP_MODEL_DOWNLOAD, entry = "test-llm", value = "old-variant"))
        assertTrue(json.has("error"))
        assertTrue(json.getString("error").contains("deprecated"))
    }

    @Test
    fun `model_download answers the update-in-flight refusal envelope`() = runTest {
        // TASK-1359 (AC#2): a fresh-download dispatch over a running
        // revision update answers a refusal envelope instead of
        // dispatched. A missed refusal does NOT throw through: the op
        // catches the dispatch failure and answers the foreground-service
        // envelope, so the red is the contains("in flight")
        // discrimination between the two error envelopes, pinned from
        // both sides below. The service's own refusal stays the
        // authoritative guard for the pre-check/dispatch race.
        com.antivocale.app.transcription.seedCatalogForTest()
        val context = io.mockk.mockk<android.content.Context>()
        io.mockk.every {
            androidx.core.content.ContextCompat.startForegroundService(context, any())
        } throws IllegalStateException("update in flight must not dispatch")
        val withContext = TestSpiOps(fake, com.antivocale.app.data.ExternalModelStore(fake), fakeImporter, context)
        val svc = com.antivocale.app.service.ExtractionService
        svc.claimTransferForTest("whistle", "v1", isRevisionUpdate = true)
        try {
            val json = JSONObject(
                withContext.handle(TestSpiOps.OP_MODEL_DOWNLOAD, entry = "whistle", value = "v1"))
            assertTrue("the refusal must answer, got: $json", json.has("error"))
            assertTrue(json.getString("error").contains("in flight"))
            assertFalse(
                "the foreground-service envelope is the missed-refusal shape",
                json.getString("error").contains("foreground-service"))
            assertFalse(json.has("dispatched"))
        } finally {
            svc.releaseTransferForTest("whistle", "v1")
        }
    }

    @Test
    fun `model_download answers unknown for a removed gemma-3n variant`() = runTest {
        // TASK-1223: the 3n variants left the bundled catalog, so the old
        // scripted fixture now resolves as an unknown variant (the catalog
        // validator's error arm), never as the deprecated refusal. A mock
        // context passes requireContext so the validator's arm is the one
        // under test.
        com.antivocale.app.transcription.seedCatalogForTest()
        val context = io.mockk.mockk<android.content.Context>()
        val withContext = TestSpiOps(fake, com.antivocale.app.data.ExternalModelStore(fake), fakeImporter, context)
        val json = JSONObject(
            withContext.handle(TestSpiOps.OP_MODEL_DOWNLOAD, entry = "llm", value = "gemma-3n-e2b"))
        assertTrue(json.has("error"))
        assertTrue(json.getString("error").contains("has no variant"))
    }

    @Test
    fun `clear_orphaned answers the context-required error under the unit fakes`() = runTest {
        // The happy path deletes files (device-trial concern); this pins
        // the dispatch arm, the requireContext-BEFORE-validation order the
        // shared-helper consolidation preserved, and loud failure.
        val json = JSONObject(ops.handle(TestSpiOps.OP_CLEAR_ORPHANED, entry = "whistle", value = "v1"))
        assertTrue(json.has("error"))
        assertTrue(json.getString("error").contains("Context"))
    }

    @Test
    fun `clear_orphaned refuses while a transfer of the variant is in flight`() = runTest {
        // TASK-1355 (AC#3): the op may not delete the live dir of a
        // variant whose download or revision update is running. The
        // refusal reads the ONE owner TASK-1352 named (the service's own
        // job map, claimed here through its test seam: a transfer no
        // ViewModel ever started, the SPI's own dispatch shape). The
        // context and the on-disk dir are REAL, so a missed refusal does
        // not render a polite error: it DELETES the marker file and the
        // red names it.
        com.antivocale.app.transcription.seedCatalogForTest()
        val filesRoot = java.nio.file.Files.createTempDirectory("spi-clear-guard").toFile()
        try {
            val context = io.mockk.mockk<android.content.Context>()
            io.mockk.every { context.filesDir } returns filesRoot
            val dir = java.io.File(java.io.File(filesRoot, "whistle"), "whistle-v1")
                .apply { mkdirs() }
            java.io.File(dir, "marker.onnx").writeText("the install the update is swapping onto")

            com.antivocale.app.service.ExtractionService.claimTransferForTest("whistle", "v1")
            val withContext = TestSpiOps(fake, ExternalModelStore(fake), fakeImporter, context)
            val json = JSONObject(
                withContext.handle(TestSpiOps.OP_CLEAR_ORPHANED, entry = "whistle", value = "v1"))

            assertTrue("the refusal must answer, got: $json", json.has("error"))
            assertTrue(json.getString("error").contains("in flight"))
            assertTrue("a refusal never deletes",
                java.io.File(dir, "marker.onnx").isFile)

            // The guard opens exactly when the transfer ends.
            com.antivocale.app.service.ExtractionService.releaseTransferForTest("whistle", "v1")
            val after = JSONObject(
                withContext.handle(TestSpiOps.OP_CLEAR_ORPHANED, entry = "whistle", value = "v1"))
            assertTrue("the clear lands once the transfer is over, got: $after",
                after.getBoolean("deleted"))
            assertFalse("the dir is gone after the accepted clear", dir.exists())
        } finally {
            com.antivocale.app.service.ExtractionService.releaseTransferForTest("whistle", "v1")
            filesRoot.deleteRecursively()
        }
    }

    @Test
    fun `notifications op answers with the context-required error under the unit fakes`() = runTest {
        // Same rationale as the clipboard op: the happy path needs a live
        // NotificationManager, so it stays a device-trial concern; this
        // pins dispatch and loud failure.
        val json = JSONObject(ops.handle(TestSpiOps.OP_NOTIFICATIONS))
        assertEquals("notifications", json.getString("op"))
        assertTrue(json.getString("error").contains("Context"))
    }

    @Test
    fun `voice_note_state reports the preference facts with honest nulls under the unit fakes`() = runTest {
        // TASK-826: the preference half is always readable; the
        // context-derived probes (audio permission, live grant) and the
        // armed seam answer null instead of a guess, and willArm follows
        // (null in, null out, never a fabricated false). The full boolean
        // contract is the device trial's; this pins dispatch and shapes.
        val json = JSONObject(ops.handle(TestSpiOps.OP_VOICE_NOTE_STATE))
        assertEquals("voice_note_state", json.getString("op"))
        assertFalse(json.getBoolean("enabled"))
        assertTrue(json.isNull("treeUri"))
        // No URI saved: no grant, honestly false without any probe.
        assertFalse(json.getBoolean("grantHeld"))
        assertTrue(json.isNull("audioPermissionGranted"))
        assertTrue(json.isNull("armed"))
        assertTrue(json.isNull("willArm"))

        fake._voiceNoteDetectionEnabled.value = true
        fake._voiceNoteTreeUri.value = "content://tree/x"
        val after = JSONObject(ops.handle(TestSpiOps.OP_VOICE_NOTE_STATE))
        assertTrue(after.getBoolean("enabled"))
        assertEquals("content://tree/x", after.getString("treeUri"))
        // A saved URI whose probe is unavailable reads null, never false:
        // false would assert the grant DEAD, which the fakes cannot know.
        assertTrue(after.isNull("grantHeld"))
        assertTrue(after.isNull("willArm"))
    }

    @Test
    fun `voice_note_state echoes the armed seam when wired`() = runTest {
        val withArmed = TestSpiOps(
            fake, ExternalModelStore(fake), fakeImporter,
            detectionArmed = { true },
            detectionGateState = { com.antivocale.app.data.VoiceNoteGateState.Active })
        val json = JSONObject(withArmed.handle(TestSpiOps.OP_VOICE_NOTE_STATE))
        assertTrue("the debug receiver's lambda is the armed source", json.getBoolean("armed"))
        assertEquals(
            "the gate-state seam reports the data-object name",
            "Active", json.getString("gateState"))
    }

    @Test
    fun `voice_note_state selects the Business coordinator by value`() = runTest {
        // WhatsApp Business support: value=whatsapp_business answers the
        // Business pair and asks the seams for THAT source; no value keeps
        // the original WhatsApp answer (existing scripts unchanged).
        val asked = mutableListOf<com.antivocale.app.data.VoiceNoteSource>()
        val perSource = TestSpiOps(
            fake, ExternalModelStore(fake), fakeImporter,
            detectionArmed = { source -> asked += source; source == com.antivocale.app.data.VoiceNoteSource.WHATSAPP_BUSINESS },
            detectionGateState = { com.antivocale.app.data.VoiceNoteGateState.Inactive })
        fake._voiceNoteBusinessDetectionEnabled.value = true
        fake._voiceNoteBusinessTreeUri.value = "content://tree/w4b"

        val business = JSONObject(perSource.handle(TestSpiOps.OP_VOICE_NOTE_STATE, value = "whatsapp_business"))
        assertEquals("whatsapp_business", business.getString("source"))
        assertTrue(business.getBoolean("enabled"))
        assertEquals("content://tree/w4b", business.getString("treeUri"))
        assertTrue(business.getBoolean("armed"))

        val whatsApp = JSONObject(perSource.handle(TestSpiOps.OP_VOICE_NOTE_STATE))
        assertEquals("whatsapp", whatsApp.getString("source"))
        assertFalse(whatsApp.getBoolean("enabled"))
        assertTrue(whatsApp.isNull("treeUri"))
        assertFalse(whatsApp.getBoolean("armed"))
        assertEquals(
            listOf(com.antivocale.app.data.VoiceNoteSource.WHATSAPP_BUSINESS, com.antivocale.app.data.VoiceNoteSource.WHATSAPP),
            asked)

        val unknown = JSONObject(perSource.handle(TestSpiOps.OP_VOICE_NOTE_STATE, value = "telegram"))
        assertTrue(unknown.getString("error").contains("unknown source"))
    }

    @Test
    fun `get and set cover the Business detection pair`() = runTest {
        JSONObject(ops.handle(TestSpiOps.OP_SET, key = "voice_note_business_detection_enabled", value = "true"))
        assertTrue(fake._voiceNoteBusinessDetectionEnabled.value)
        assertFalse("the WhatsApp gate is a different key", fake._voiceNoteDetectionEnabled.value)
        val json = JSONObject(ops.handle(TestSpiOps.OP_GET))
        assertTrue(json.toString(), json.toString().contains("\"voiceNoteBusinessDetectionEnabled\":true"))
        assertTrue(json.toString().contains("\"voiceNoteBusinessTreeUri\":null"))
    }

    @Test
    fun `every OP_ constant is in OPS so a when arm cannot outlive the help list`() {
        // The ops array and the usage line both render from OPS, so an
        // equality check between them can never fail; the real drift
        // surface is a new OP_ constant plus when arm that never joins
        // OPS (the TASK-469 class). Reflection pins that membership.
        // const vals compile to STATIC fields on the outer class, not the Companion.
        val constants = TestSpiOps::class.java.declaredFields
            .filter { it.name.startsWith("OP_") && it.type == String::class.java }
            .map { it.isAccessible = true; it.get(null) as String }
        assertEquals(TestSpiOps.OPS.sorted(), constants.sorted())
    }

    @Test
    fun `clipboard op answers with the context-required error under the unit fakes`() = runTest {
        // The happy path needs a live ClipboardManager and focus (Android
        // 10+ foreground rule), so it stays a device-trial concern; this
        // pins the op is dispatched and fails loud, not silently.
        val json = JSONObject(ops.handle(TestSpiOps.OP_CLIPBOARD))
        assertEquals("clipboard", json.getString("op"))
        assertTrue(json.getString("error").contains("Context"))
    }

    @Test
    fun `missing op returns help and unknown op returns help with an error`() = runTest {
        // Assert on the JSON field, not the raw string: the ops list now
        // contains "notify_memory_error", whose name would false-positive a
        // substring check.
        assertFalse(JSONObject(ops.handle(null)).has("error"))
        assertTrue(ops.handle("bogus").contains("unknown op 'bogus'"))
    }

    @Test
    fun `import op forwards the url and answers with the imported record`() = runTest {
        val json = JSONObject(ops.handle("import", url = "http://127.0.0.1:8080/persian-small.json"))
        assertEquals("import", json.getString("op"))
        assertEquals("http://127.0.0.1:8080/persian-small.json", fakeImporter.lastUrl)
        assertEquals("external:fromurl", json.getJSONObject("record").getString("backendId"))
    }

    @Test
    fun `import op without a url answers with an error, not a crash`() = runTest {
        val json = JSONObject(ops.handle("import"))
        assertEquals("import", json.getString("op"))
        assertTrue(json.getString("error").contains("url"))
    }

    @Test
    fun `import op forwards the family override and defaults without it`() = runTest {
        // TASK-618: the headless equivalent of the dialog's family chooser.
        ops.handle("import", url = "http://x/repo", family = "MOONSHINE")
        assertEquals(ModelFamily.MOONSHINE, fakeImporter.lastFamily)
        ops.handle("import", url = "http://x/repo")
        assertEquals(ModelFamily.TRANSDUCER, fakeImporter.lastFamily)
    }

    @Test
    fun `import op rejects an unknown family without importing`() = runTest {
        val json = JSONObject(ops.handle("import", url = "http://x/repo", family = "bogus"))
        assertTrue(json.getString("error").contains("bogus"))
        assertTrue(json.getString("error").contains("MOONSHINE"))
        assertNull(fakeImporter.lastUrl)
    }

    @Test
    fun `import op rejects a model type incoherent with the family`() = runTest {
        // TASK-618 review: the pair would persist and native-exit at load.
        val json = JSONObject(ops.handle(
            "import", url = "http://x/repo", family = "MOONSHINE", modelType = "nemo_ctc"))
        assertTrue(json.getString("error").contains("nemo_ctc"))
        assertTrue(json.getString("error").contains("MOONSHINE"))
        assertNull(fakeImporter.lastUrl)
    }

    @Test
    fun `import op accepts a coherent model type and rejects overrides on entry json`() = runTest {
        ops.handle("import", url = "http://x/repo", family = "CTC", modelType = "nemo_ctc")
        assertEquals("nemo_ctc", fakeImporter.lastModelType)
        // Entry JSON carries its own family AND modelType; either override
        // would be silently dropped, so the SPI says so instead.
        val json = JSONObject(ops.handle("import", url = "http://x/entry.json", modelType = "nemo_ctc"))
        assertTrue(json.getString("error").contains("entry JSON"))
        // Rejected BEFORE the importer: the fake still holds the previous call.
        assertEquals("http://x/repo", fakeImporter.lastUrl)
    }

    @Test
    fun `import op rejects an explicit TRANSDUCER family on entry json too`() = runTest {
        // Simplify round: the resolved default made an explicit family=
        // TRANSDUCER override indistinguishable from absent; the override
        // would still be silently dropped by the entry.
        val json = JSONObject(ops.handle("import", url = "http://x/entry.json", family = "TRANSDUCER"))
        assertTrue(json.getString("error").contains("entry JSON"))
    }

    @Test
    fun `import op forwards the schema-1 index metadata extras`() = runTest {
        // TASK-912 parity: the entry/licence/streaming extras are the
        // headless twin of the dialog's catalog pick (the streaming Fritter
        // manifest NEEDS streaming=true here, exactly as its index entry
        // authors it).
        ops.handle(
            "import",
            url = "https://models.carrotcakeai.com/asr/fritter-streaming/latest/manifest.json",
            entry = "Fritter Streaming English int8 (Nemotron 0.6B, CC-BY-NC)",
            licence = "CC-BY-NC-4.0",
            streaming = "true")
        assertEquals("https://models.carrotcakeai.com/asr/fritter-streaming/latest/manifest.json",
            fakeImporter.lastUrl)
        assertEquals("Fritter Streaming English int8 (Nemotron 0.6B, CC-BY-NC)",
            fakeImporter.lastDisplayName)
        assertEquals("CC-BY-NC-4.0", fakeImporter.lastLicence)
        assertEquals(true, fakeImporter.lastStreaming)
        // Absent extras stay null/false: a plain url import is untouched.
        ops.handle("import", url = "http://x/repo")
        assertEquals(null, fakeImporter.lastDisplayName)
        assertEquals(null, fakeImporter.lastLicence)
        assertEquals(false, fakeImporter.lastStreaming)
    }

    @Test
    fun `import op rejects a non-boolean streaming extra`() = runTest {
        val json = JSONObject(ops.handle("import", url = "http://x/repo", streaming = "yes"))
        assertTrue(json.getString("error").contains("streaming"))
        assertNull(fakeImporter.lastUrl)
    }

    @Test
    fun `import op without the streaming extra rejects a streaming manifest through the real importer`() = runTest {
        // The REAL importer's bare gate (a streaming-named schema-1 manifest
        // must come from a catalog entry authoring the flag) reachable
        // headlessly: this is the SPI arm of the ExternalModelImporterTest
        // pin, over a localhost server standing in for the CDN.
        com.antivocale.app.data.LocalModelServer().use { server ->
            val manifestUrl = server.serveSchema1Manifest(model = "fritter-streaming")
            val realStore = ExternalModelStore(fake)
            val realImporter = com.antivocale.app.data.ExternalModelImporter(
                store = realStore,
                filesRoot = { java.io.File("/tmp/av-spi-test-${System.currentTimeMillis()}") })
            val realOps = TestSpiOps(fake, realStore, realImporter)
            val bare = JSONObject(realOps.handle("import", url = manifestUrl))
            assertTrue(bare.getString("error").contains("catalog entry"))
            assertEquals(0, realStore.records().size)
            // With the extra, the same op imports and the record carries the flag.
            val json = JSONObject(realOps.handle(
                "import", url = manifestUrl, streaming = "true",
                entry = "Fritter Streaming English int8 (Nemotron 0.6B, CC-BY-NC)"))
            assertFalse(json.has("error"))
            assertEquals(true, json.getJSONObject("record").getBoolean("streaming"))
        }
    }

    @Test
    fun `search op without the dao answers the error envelope, not a crash`() = runTest {
        val reply = JSONObject(ops.handle(TestSpiOps.OP_SEARCH, value = "castellazzo"))
        assertEquals(TestSpiOps.OP_SEARCH, reply.getString("op"))
        assertTrue(reply.getString("error").contains("debug-only"))
    }

    @Test
    fun `search op validates query and mode before the dao`() = runTest {
        assertTrue(
            JSONObject(ops.handle(TestSpiOps.OP_SEARCH)).getString("error").contains("missing 'value'"),
        )
        assertTrue(
            JSONObject(ops.handle(TestSpiOps.OP_SEARCH, value = "q", mode = "soundex"))
                .getString("error").contains("literal or similar"),
        )
    }

    @Test
    fun `log op without the dao or text answers the error envelope, not a crash`() = runTest {
        val withoutDao = JSONObject(ops.handle(TestSpiOps.OP_LOG, value = "testo di prova"))
        assertEquals(TestSpiOps.OP_LOG, withoutDao.getString("op"))
        assertTrue(withoutDao.getString("error").contains("debug-only"))
        assertTrue(
            JSONObject(ops.handle(TestSpiOps.OP_LOG)).getString("error").contains("missing 'value'"),
        )
    }

    @Test
    fun `log_read and log_delete validate the id before the dao`() = runTest {
        assertTrue(
            JSONObject(ops.handle(TestSpiOps.OP_LOG_READ)).getString("error").contains("missing 'value'"),
        )
        assertTrue(
            JSONObject(ops.handle(TestSpiOps.OP_LOG_DELETE)).getString("error")
                .contains("a row id, or 'planted'"),
        )
        assertTrue(
            JSONObject(ops.handle(TestSpiOps.OP_LOG_READ, value = "x")).getString("error")
                .contains("debug-only"),
        )
        assertTrue(
            JSONObject(ops.handle(TestSpiOps.OP_LOG_DELETE, value = "planted")).getString("error")
                .contains("debug-only"),
        )
    }

    @Test
    fun `the voice-note ops validate their source selector`() = runTest {
        assertTrue(
            JSONObject(ops.handle(TestSpiOps.OP_VOICE_NOTE_WATERMARK_RESET, value = "telegram"))
                .getString("error").contains("valid:"),
        )
        assertTrue(
            JSONObject(ops.handle(TestSpiOps.OP_VOICE_NOTE_SIMULATE, value = "msg.opus", entry = "nope"))
                .getString("error").contains("valid:"),
        )
    }

    @Test
    fun `voice_note_simulate and notify_text answer the missing-dep envelopes`() = runTest {
        // No tree grant under the fakes would come AFTER the transcriber
        // guard; the transcriber itself is the null-under-fakes boundary.
        assertTrue(
            JSONObject(ops.handle(TestSpiOps.OP_VOICE_NOTE_SIMULATE, value = "msg.opus"))
                .getString("error").contains("debug-only"),
        )
        assertTrue(
            JSONObject(ops.handle(TestSpiOps.OP_NOTIFY_TEXT)).getString("error").contains("missing 'value'"),
        )
        assertTrue(
            JSONObject(ops.handle(TestSpiOps.OP_NOTIFY_TEXT, value = "testo")).getString("error")
                .contains("Context"),
        )
    }
    @Test
    fun `import op with an async scope dispatches and acks without awaiting the download`() = runTest {
        // TASK-984: a scope turns the op into fire-and-ack (the broadcast
        // window is never held by a multi-minute download). Unconfined runs
        // the non-suspending fake inline, so the dispatched state is
        // observable deterministically, no virtual-time games.
        val outcomes = mutableListOf<String>()
        val asyncOps = TestSpiOps(
            fake, ExternalModelStore(fake), fakeImporter,
            asyncImportScope = CoroutineScope(Dispatchers.Unconfined),
            asyncImportOutcome = { outcomes.add(it) })
        val json = JSONObject(asyncOps.handle("import", url = "http://127.0.0.1:8080/fi.json"))
        assertEquals("import", json.getString("op"))
        assertTrue(json.getBoolean("dispatched"))
        assertEquals("http://127.0.0.1:8080/fi.json", json.getString("url"))
        assertFalse("the record is not in the ack; it arrives on the TestSpi channel",
            json.has("record"))
        assertEquals("the import itself ran (Unconfined + non-suspending fake)",
            "http://127.0.0.1:8080/fi.json", fakeImporter.lastUrl)
        // The outcome contract: one line, imported, with the backendId.
        assertEquals(1, outcomes.size)
        val outcome = JSONObject(outcomes[0])
        assertEquals("import", outcome.getString("op"))
        assertEquals("imported", outcome.getString("result"))
        assertEquals("external:fromurl", outcome.getString("backendId"))
    }

    @Test
    fun `async import is single-flight and re-arms after completion`() = runTest {
        // TASK-984: a second dispatch while one runs must be rejected, not
        // race the first on the store; the guard re-arms when the import
        // finishes.
        val gate = CompletableDeferred<Unit>()
        fakeImporter.gate = gate
        val outcomes = mutableListOf<String>()
        val asyncOps = TestSpiOps(
            fake, ExternalModelStore(fake), fakeImporter,
            asyncImportScope = CoroutineScope(Dispatchers.Unconfined),
            asyncImportOutcome = { outcomes.add(it) })
        val first = JSONObject(asyncOps.handle("import", url = "http://x/a"))
        assertTrue(first.getBoolean("dispatched"))
        assertTrue("no outcome before the download finishes", outcomes.isEmpty())
        val second = JSONObject(asyncOps.handle("import", url = "http://x/b"))
        assertTrue("the rejection names the in-flight import",
            second.getString("error").contains("already in flight"))
        // Unconfined resumes inline on the completing thread, so the first
        // import has fully finished (guard cleared) once complete() returns.
        // finally-block gate release: an assertion failing before this
        // point must not leave the process-wide guard set (code-review
        // round), or the OTHER async tests would fail with the wrong
        // cause.
        try {
            gate.complete(Unit)
            assertEquals("the import outcome arrived with the completion",
                "imported", JSONObject(outcomes.single()).getString("result"))
            val third = JSONObject(asyncOps.handle("import", url = "http://x/c"))
            assertTrue("the guard re-armed after completion", third.getBoolean("dispatched"))
            assertEquals("http://x/c", fakeImporter.lastUrl)
        } finally {
            gate.complete(Unit)
        }
    }

    @Test
    fun `async import validates synchronously before dispatching`() = runTest {
        // TASK-984: a bad call still answers its error envelope in the ack,
        // because every pre-download check runs before the dispatch arm.
        val asyncOps = TestSpiOps(
            fake, ExternalModelStore(fake), fakeImporter,
            asyncImportScope = CoroutineScope(Dispatchers.Unconfined))
        val json = JSONObject(asyncOps.handle("import", url = "http://x/repo", family = "bogus"))
        assertTrue(json.getString("error").contains("bogus"))
        assertNull(fakeImporter.lastUrl)
        // And the guard was NOT left set by the rejected call.
        val ok = JSONObject(asyncOps.handle("import", url = "http://x/repo"))
        assertTrue(ok.getBoolean("dispatched"))
    }
    @Test
    fun `import affordance ops answer the not-wired envelope when no Models surface exists`() = runTest {
        // TASK-989: the bridge is a process singleton; the suite may leave it
        // unwired (a ViewModel never composed), which is exactly the cold
        // background process the op must answer honestly.
        ExternalImportSpiBridge.renderState = null
        ExternalImportSpiBridge.importInFlight = null
        ExternalImportSpiBridge.cancel = null
        ExternalImportSpiBridge.retry = null
        ExternalImportSpiBridge.dispatchUrlImport = null
        for (op in listOf("import_state", "import_cancel", "import_retry")) {
            val json = JSONObject(ops.handle(op))
            assertEquals(op, json.getString("op"))
            assertTrue(json.getString("error").contains("not wired"))
        }
    }

    @Test
    fun `import affordance ops drive a wired surface`() = runTest {
        // TASK-989: state read, cancel invocation, and the retry's fired
        // report all go through the bridge the ViewModel wires.
        try {
            val cancelled = mutableListOf<Unit>()
            ExternalImportSpiBridge.renderState = { "importing file=1/2 name=enc bytes=10/100" }
            ExternalImportSpiBridge.cancel = { cancelled.add(Unit) }
            ExternalImportSpiBridge.retry = { true }
            val state = JSONObject(ops.handle("import_state"))
            assertEquals("importing file=1/2 name=enc bytes=10/100", state.getString("state"))
            val cancel = JSONObject(ops.handle("import_cancel"))
            assertTrue(cancel.getBoolean("cancelled"))
            assertEquals(1, cancelled.size)
            val retry = JSONObject(ops.handle("import_retry"))
            assertTrue(retry.getBoolean("retry_dispatched"))
        } finally {
            ExternalImportSpiBridge.renderState = null
            ExternalImportSpiBridge.importInFlight = null
            ExternalImportSpiBridge.cancel = null
            ExternalImportSpiBridge.retry = null
            ExternalImportSpiBridge.dispatchUrlImport = null
        }
    }

    @Test
    fun `async import prefers the wired viewmodel surface with default extras`() = runTest {
        // TASK-989: with the bridge dispatch present and no family/model_type
        // overrides, the import rides the ViewModel path (state renders in
        // the UI, cancel/retry live) and the ack names the surface.
        try {
            val dispatched = mutableListOf<String>()
            ExternalImportSpiBridge.dispatchUrlImport = { dispatched.add(it) }
            ExternalImportSpiBridge.renderState = { "idle" }
            val asyncOps = TestSpiOps(
                fake, ExternalModelStore(fake), fakeImporter,
                asyncImportScope = CoroutineScope(Dispatchers.Unconfined))
            val json = JSONObject(asyncOps.handle("import", url = "http://x/entry.json"))
            assertTrue(json.getBoolean("dispatched"))
            assertEquals("viewmodel", json.getString("surface"))
            assertEquals(listOf("http://x/entry.json"), dispatched)
            assertNull("the fake importer is NOT touched on the wired path", fakeImporter.lastUrl)
        } finally {
            ExternalImportSpiBridge.renderState = null
            ExternalImportSpiBridge.importInFlight = null
            ExternalImportSpiBridge.cancel = null
            ExternalImportSpiBridge.retry = null
            ExternalImportSpiBridge.dispatchUrlImport = null
        }
    }

    @Test
    fun `retired_model_state answers the context-required error under the unit fakes`() = runTest {
        val json = JSONObject(ops.handle(TestSpiOps.OP_RETIRED_MODEL_STATE))
        assertEquals("retired_model_state", json.getString("op"))
        assertTrue(json.getString("error").contains("Context"))
    }

    @Test
    fun `retired_model_choose answers the context-required error under the unit fakes`() = runTest {
        val json = JSONObject(ops.handle(TestSpiOps.OP_RETIRED_MODEL_CHOOSE, value = "keep"))
        assertEquals("retired_model_choose", json.getString("op"))
        assertTrue(json.getString("error").contains("Context"))
    }

    @Test
    fun `retired_model_state reads found artifacts, decision and posted flag`() = runTest {
        val context = io.mockk.mockk<android.content.Context>()
        val files = org.junit.rules.TemporaryFolder()
        files.create()
        try {
            val models = java.io.File(files.getRoot(), "models").apply { mkdirs() }
            java.io.File(models, "gemma-3n-e2b").apply { mkdirs() }
                .resolve("gemma-3n-E2B-it-int4.litertlm").writeBytes(ByteArray(64))
            java.io.File(models, "gemma-3n-E4B-it-int4.litertlm").writeBytes(ByteArray(32))
            io.mockk.every { context.filesDir } returns files.getRoot()
            val withContext = TestSpiOps(fake, com.antivocale.app.data.ExternalModelStore(fake), fakeImporter, context)

            val json = JSONObject(withContext.handle(TestSpiOps.OP_RETIRED_MODEL_STATE))
            assertEquals("retired_model_state", json.getString("op"))
            val found = json.getJSONArray("found")
            assertEquals(2, found.length())
            val dirArtifact = (0 until found.length())
                .map { found.getJSONObject(it) }
                .first { it.getString("name") == "gemma-3n-e2b" }
            assertTrue(dirArtifact.getBoolean("directory"))
            assertEquals(64L, dirArtifact.getLong("sizeBytes"))
            assertEquals("Gemma 3n E2B", dirArtifact.getString("displayName"))
            assertTrue(json.isNull("decision"))
            // The shade is unreachable under the mocked context: the flag
            // degrades to null instead of a guess.
            assertTrue(json.isNull("posted"))

            fake._retiredModelChoice.value = "keep"
            val decided = JSONObject(withContext.handle(TestSpiOps.OP_RETIRED_MODEL_STATE))
            assertEquals("keep", decided.getString("decision"))
        } finally {
            files.delete()
        }
    }

    @Test
    fun `retired_model_choose keep free and reset drive the shared handlers`() = runTest {
        val context = io.mockk.mockk<android.content.Context>()
        val files = org.junit.rules.TemporaryFolder()
        files.create()
        try {
            val models = java.io.File(files.getRoot(), "models").apply { mkdirs() }
            val dir = java.io.File(models, "gemma-3n-e2b").apply { mkdirs() }
            java.io.File(dir, "gemma-3n-E2B-it-int4.litertlm").writeBytes(ByteArray(64))
            io.mockk.every { context.filesDir } returns files.getRoot()
            val withContext = TestSpiOps(fake, com.antivocale.app.data.ExternalModelStore(fake), fakeImporter, context)

            val keep = JSONObject(withContext.handle(TestSpiOps.OP_RETIRED_MODEL_CHOOSE, value = "keep"))
            assertEquals("keep", keep.getString("decision"))
            assertTrue(dir.exists())

            val reset = JSONObject(withContext.handle(TestSpiOps.OP_RETIRED_MODEL_CHOOSE, value = "reset"))
            assertTrue(reset.isNull("decision"))
            assertNull(fake._retiredModelChoice.value)

            val free = JSONObject(withContext.handle(TestSpiOps.OP_RETIRED_MODEL_CHOOSE, value = "free"))
            assertEquals("free", free.getString("decision"))
            assertEquals(64L, free.getLong("freedBytes"))
            assertFalse(dir.exists())
        } finally {
            files.delete()
        }
    }

    @Test
    fun `retired_model_choose free refuses when nothing retired is present`() = runTest {
        val context = io.mockk.mockk<android.content.Context>()
        val files = org.junit.rules.TemporaryFolder()
        files.create()
        try {
            java.io.File(files.getRoot(), "models").mkdirs()
            io.mockk.every { context.filesDir } returns files.getRoot()
            val withContext = TestSpiOps(fake, com.antivocale.app.data.ExternalModelStore(fake), fakeImporter, context)
            val json = JSONObject(withContext.handle(TestSpiOps.OP_RETIRED_MODEL_CHOOSE, value = "free"))
            assertTrue(json.has("error"))
            assertTrue(json.getString("error").contains("no retired artifacts"))
        } finally {
            files.delete()
        }
    }

    @Test
    fun `retired_model_choose free acks a fully successful empty delete with the decision`() = runTest {
        val context = io.mockk.mockk<android.content.Context>()
        val files = org.junit.rules.TemporaryFolder()
        files.create()
        try {
            val models = java.io.File(files.getRoot(), "models").apply { mkdirs() }
            // TASK-1281: zero bytes freed, decision still recorded; the
            // ack's verdict is the clean disk, not the total.
            java.io.File(models, "gemma-3n-E4B-it-int4.litertlm").writeBytes(ByteArray(0))
            io.mockk.every { context.filesDir } returns files.getRoot()
            val withContext = TestSpiOps(fake, com.antivocale.app.data.ExternalModelStore(fake), fakeImporter, context)

            val free = JSONObject(withContext.handle(TestSpiOps.OP_RETIRED_MODEL_CHOOSE, value = "free"))
            assertEquals("retired_model_choose", free.getString("op"))
            assertFalse(free.has("error"))
            assertEquals("free", free.getString("decision"))
            assertEquals(0L, free.getLong("freedBytes"))
            assertFalse(java.io.File(models, "gemma-3n-E4B-it-int4.litertlm").exists())

            // The read instrument agrees with the ack: the artifact is gone
            // and the decision stands, the contradiction the byte gate used
            // to open.
            val state = JSONObject(withContext.handle(TestSpiOps.OP_RETIRED_MODEL_STATE))
            assertEquals(0, state.getJSONArray("found").length())
            assertEquals("free", state.getString("decision"))
        } finally {
            files.delete()
        }
    }

    @Test
    fun `retired_model_choose free answers the error envelope over a stale recorded decision`() = runTest {
        val context = io.mockk.mockk<android.content.Context>()
        val files = org.junit.rules.TemporaryFolder()
        files.create()
        val models = java.io.File(files.getRoot(), "models").apply { mkdirs() }
        // The undeletable reappeared artifact: a read-only directory cannot
        // lose its children (POSIX unlink needs the parent's write bit), so
        // the pass frees nothing however hard it tries.
        val survivor = java.io.File(models, "gemma-3n-e2b").apply { mkdirs() }
        java.io.File(survivor, "gemma-3n-E2B-it-int4.litertlm").writeBytes(ByteArray(64))
        assertTrue(survivor.setWritable(false))
        try {
            // The stale decision: an earlier clean pass recorded CHOICE_FREE
            // and the artifact reappeared after it (the import card copies
            // the picked file under its display name, so a retired-named
            // re-import recreates exactly this state).
            fake._retiredModelChoice.value = "free"
            io.mockk.every { context.filesDir } returns files.getRoot()
            val withContext = TestSpiOps(fake, com.antivocale.app.data.ExternalModelStore(fake), fakeImporter, context)

            val free = JSONObject(withContext.handle(TestSpiOps.OP_RETIRED_MODEL_CHOOSE, value = "free"))

            // TASK-1284: the verdict keys on the post-pass disk state, not
            // the recorded decision; the survivor answers the error envelope
            // and the stale free cannot mask a pass that freed nothing.
            assertTrue(free.has("error"))
            assertTrue(free.getString("error").contains("retired artifacts remain"))
            assertTrue(survivor.exists())
            // The read instrument exposes the survivor and the untouched
            // stale decision: the ack fields stay truthful either way.
            val state = JSONObject(withContext.handle(TestSpiOps.OP_RETIRED_MODEL_STATE))
            assertEquals(1, state.getJSONArray("found").length())
            assertEquals("free", state.getString("decision"))
        } finally {
            // Give TemporaryFolder's cleanup back the write bit it needs.
            survivor.setWritable(true)
            files.delete()
        }
    }

    @Test
    fun `retired_model_choose free answers the error envelope for a byte-ful partial pass`() = runTest {
        val context = io.mockk.mockk<android.content.Context>()
        val files = org.junit.rules.TemporaryFolder()
        files.create()
        val models = java.io.File(files.getRoot(), "models").apply { mkdirs() }
        java.io.File(models, "gemma-3n-E4B-it-int4.litertlm").writeBytes(ByteArray(32))
        val survivor = java.io.File(models, "gemma-3n-e2b").apply { mkdirs() }
        java.io.File(survivor, "gemma-3n-E2B-it-int4.litertlm").writeBytes(ByteArray(64))
        assertTrue(survivor.setWritable(false))
        try {
            io.mockk.every { context.filesDir } returns files.getRoot()
            val withContext = TestSpiOps(fake, com.antivocale.app.data.ExternalModelStore(fake), fakeImporter, context)

            val free = JSONObject(withContext.handle(TestSpiOps.OP_RETIRED_MODEL_CHOOSE, value = "free"))

            // The verdict is the survivor, never the freed total: the error
            // envelope carries the bytes that actually left the disk
            // (TASK-1277's before/after accounting) while no decision is
            // recorded over the remains.
            assertTrue(free.has("error"))
            assertEquals(32L, free.getLong("freedBytes"))
            assertFalse(java.io.File(models, "gemma-3n-E4B-it-int4.litertlm").exists())
            assertTrue(survivor.exists())
            assertNull(fake._retiredModelChoice.value)
        } finally {
            // Give TemporaryFolder's cleanup back the write bit it needs.
            survivor.setWritable(true)
            files.delete()
        }
    }

    @Test
    fun `retired_model_choose answers the invalid-value envelope`() = runTest {
        val context = io.mockk.mockk<android.content.Context>()
        val files = org.junit.rules.TemporaryFolder()
        files.create()
        try {
            io.mockk.every { context.filesDir } returns files.getRoot()
            val withContext = TestSpiOps(fake, com.antivocale.app.data.ExternalModelStore(fake), fakeImporter, context)
            val json = JSONObject(withContext.handle(TestSpiOps.OP_RETIRED_MODEL_CHOOSE, value = "nonsense"))
            assertTrue(json.has("error"))
            assertTrue(json.getString("error").contains("unsupported value"))
        } finally {
            files.delete()
        }
    }

    // ---- TASK-1159 slice B: the models_state readback and the card-nav probe ----

    @Test
    fun `models_state reads the banner's absent state and the null-under-fakes fields`() = runTest {
        val json = JSONObject(ops.handle(TestSpiOps.OP_MODELS_STATE))
        assertEquals("models_state", json.getString("op"))
        // No records: the recovery banner the Model tab gates on is absent.
        assertFalse(json.getBoolean("recoveryBanner"))
        assertEquals(0, json.getInt("recoveryCount"))
        // The plain fakes carry no context and no holder lambda: the
        // context-derived fields answer null (the voice_note_state
        // convention) and the chips' band read stays unknown, never guessed.
        assertTrue("tier must be null under the fakes", json.isNull("tier"))
        assertTrue(json.isNull("budgetMb"))
        assertFalse(json.getBoolean("fitChips"))
        assertTrue(json.isNull("fitFilterOn"))
        assertFalse("readback must stay single-line for logcat grep",
            ops.handle(TestSpiOps.OP_MODELS_STATE).contains('\n'))
    }

    @Test
    fun `models_state reports the banner for a recoverable record and clears it for a dead source`() = runTest {
        // The banner's own predicate: a URL-source record whose dir is gone
        // (not loadable, not quarantined) IS the recover-or-forget set.
        val rec = record(id = "wiped1").copy(
            source = ExternalModelSource.URL,
            sourceUrl = "https://example.invalid/m")
        fake._externalModelsJson.value = ExternalModelListJson.encode(listOf(rec))

        val present = JSONObject(ops.handle(TestSpiOps.OP_MODELS_STATE))
        assertTrue(present.getBoolean("recoveryBanner"))
        assertEquals(1, present.getInt("recoveryCount"))

        // The repairer's dead-source exclusion: once the source is PROVEN
        // dead the banner drops it, the same derivation the ViewModel runs.
        fake._wipedRepairDeadSources.value = setOf(rec.id)
        val excluded = JSONObject(ops.handle(TestSpiOps.OP_MODELS_STATE))
        assertFalse(excluded.getBoolean("recoveryBanner"))
        assertEquals(0, excluded.getInt("recoveryCount"))
    }

    @Test
    fun `models_state reflects the fit chip selection through the holder read`() = runTest {
        val on = TestSpiOps(fake, ExternalModelStore(fake), fakeImporter, fitFilterOn = { true })
        assertTrue(JSONObject(on.handle(TestSpiOps.OP_MODELS_STATE)).getBoolean("fitFilterOn"))
        val off = TestSpiOps(fake, ExternalModelStore(fake), fakeImporter, fitFilterOn = { false })
        assertFalse(JSONObject(off.handle(TestSpiOps.OP_MODELS_STATE)).getBoolean("fitFilterOn"))
    }

    @Test
    fun `the models nav probe clears a visible entry and names the build-hidden ones`() {
        // The receiver computes runnerPresent on device; the suite drives
        // the predicate directly so both arms are covered. The loop pins the
        // probe to the ONE hide predicate the render loop applies (the
        // delegation is the invariant: the probe can never reject an id
        // the tab would render); the cohere arm below pins the envelope's
        // shape, which the loop cannot when this variant carries the runner.
        for (id in BuiltInBackendIds.ALL) {
            assertEquals(
                "probe verdict drifted for '$id'",
                BuiltInBackendIds.hiddenOnThisBuild(id, runnerPresent = true),
                ops.navModelsError(id, runnerPresent = true) != null,
            )
        }
        // The runner-less Cohere arm: hiddenOnThisBuild's second axis.
        val cohere = ops.navModelsError(BuiltInBackendIds.COHERE_TRANSCRIBE, runnerPresent = false)
        assertTrue("the runner-less cohere probe must name the entry",
            cohere?.contains(BuiltInBackendIds.COHERE_TRANSCRIBE) == true)
    }
}
