package com.antivocale.app.testing

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.antivocale.app.benchmark.BenchmarkCoordinator
import com.antivocale.app.benchmark.BenchmarkResult
import com.antivocale.app.benchmark.BenchmarkState
import com.antivocale.app.data.ExternalModelListJson
import com.antivocale.app.data.ExternalModelImportOperations
import com.antivocale.app.data.ExternalModelRecord
import com.antivocale.app.data.ExternalModelSource
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.data.FilePin
import com.antivocale.app.data.ModelFamily
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * TASK-912: the benchmark ops' dispatch arms against a mocked coordinator
 * (the engine's own behavior is pinned by BenchmarkViewModelExecLaneTest;
 * these pin the SPI side: entry-id resolution, the loud not-downloaded
 * error where the button is a silent no-op, the state rendering, and the
 * cancel delegation). Robolectric for the app context: the built-in arm
 * resolves through the real catalog and downloader, exactly as on device.
 */
@RunWith(AndroidJUnit4::class)
class TestSpiBenchmarkOpsTest {

    private lateinit var fake: FakePreferencesManager
    private lateinit var context: Context
    private lateinit var coordinator: BenchmarkCoordinator
    private lateinit var scope: CoroutineScope
    private lateinit var ops: TestSpiOps

    private val stubImporter = object : ExternalModelImportOperations {
        override suspend fun importFromDirectory(src: File, modelType: String?, family: ModelFamily, options: Map<String, String>, languages: List<String>, streaming: Boolean, displayName: String?, linkedCatalog: com.antivocale.app.data.LinkedCatalogRef?, licence: String?): ExternalModelRecord = throw UnsupportedOperationException()
        override suspend fun importFromTreeUri(context: android.content.Context, treeUri: android.net.Uri, modelType: String?, family: ModelFamily, options: Map<String, String>, languages: List<String>, streaming: Boolean): ExternalModelRecord = throw UnsupportedOperationException()
        override suspend fun importFromUrl(url: String, modelType: String?, family: ModelFamily, options: Map<String, String>, languages: List<String>, streaming: Boolean, onProgress: com.antivocale.app.data.ExternalImportProgress): ExternalModelRecord = throw UnsupportedOperationException()
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        fake = FakePreferencesManager()
        coordinator = mockk(relaxed = true)
        every { coordinator.state } returns MutableStateFlow(BenchmarkState.Idle)
        every { coordinator.targetName } returns MutableStateFlow("")
        scope = CoroutineScope(Dispatchers.Unconfined)
        ops = TestSpiOps(
            fake, ExternalModelStore(fake), stubImporter,
            appContext = context, benchmarkCoordinator = coordinator,
            asyncImportScope = scope)
    }

    private fun plantRecord(): ExternalModelRecord {
        // byId filters through isLoadable: the record's dir must exist (the
        // record_delete tests' temp-dir pattern).
        val dir = java.nio.file.Files.createTempDirectory("spi-bench-record").toFile()
        val rec = ExternalModelRecord(
            id = "a1b2c3d4e5f6",
            displayName = "GigaAM v3",
            dir = dir.absolutePath,
            family = ModelFamily.TRANSDUCER,
            modelType = "nemo_transducer",
            languages = listOf("ru"),
            source = ExternalModelSource.LOCAL,
            sourceUrl = null,
            files = mapOf("encoder.int8.onnx" to FilePin("aa", verified = true)),
            sizeBytes = 1L,
            importedAt = 1L,
        )
        fake._externalModelsJson.value = ExternalModelListJson.encode(listOf(rec))
        return rec
    }

    @Test
    fun `an external record dispatches the record the section click passes`() = runTest {
        val rec = plantRecord()

        val raw = ops.handle(TestSpiOps.OP_BENCHMARK, value = rec.backendId)
        assertTrue("unexpected reply: $raw", !raw.contains("\"error\""))
        val json = JSONObject(raw)

        assertEquals("benchmark", json.getString("op"))
        assertTrue(json.getBoolean("dispatched"))
        // The ExternalModelsSection click's exact args: backendId, record
        // dir, display name, on the async scope.
        verify {
            coordinator.startBenchmark(rec.backendId, rec.dir, rec.displayName, scope)
        }
    }

    @Test
    fun `an unknown external record is the loud error`() = runTest {
        val json = JSONObject(ops.handle(TestSpiOps.OP_BENCHMARK, value = "external:no-such"))
        assertTrue(json.getString("error").contains("no external record"))
        verify(exactly = 0) { coordinator.startBenchmark(any(), any(), any(), any()) }
    }

    @Test
    fun `an undownloaded built-in variant is the loud error naming the default variant`() = runTest {
        // A fresh app dir has nothing downloaded; the button no-ops
        // silently here, the op must say it.
        val json = JSONObject(ops.handle(TestSpiOps.OP_BENCHMARK, value = "sherpa-onnx"))

        assertTrue(
            "expected the not-downloaded error naming sherpa-onnx/stock-int8, got: $json",
            json.getString("error").contains("'sherpa-onnx/stock-int8' is not downloaded"))
        verify(exactly = 0) { coordinator.startBenchmark(any(), any(), any(), any()) }
    }

    @Test
    fun `an unknown variant of a known entry is named as such`() = runTest {
        val json = JSONObject(ops.handle(TestSpiOps.OP_BENCHMARK, value = "whisper", entry = "nope"))
        assertTrue(json.getString("error").contains("has no variant 'nope'"))
    }

    @Test
    fun `an unknown catalog entry is named and suggests the external form`() = runTest {
        val json = JSONObject(ops.handle(TestSpiOps.OP_BENCHMARK, value = "not-an-entry"))
        assertTrue(json.getString("error").contains("unknown catalog entry 'not-an-entry'"))
    }

    @Test
    fun `a cohere dispatch titles the run with the entry composed title`() = runTest {
        // TASK-1225: the SPI mirror titles exactly like the dialog the
        // button opens: the entry title composed with the bare
        // language-name variant title, never the variant alone. A
        // validator-complete plant: the catalog file name, non-empty (no
        // .size sidecar means complete).
        val dir = File(File(context.filesDir, "cohere-transcribe"), "cohere-transcribe-nano-it")
        dir.mkdirs()
        File(dir, "cohere-transcribe-2.0-nano_it_int8.litertlm").writeText("stub-bundle-bytes")

        val raw = ops.handle(TestSpiOps.OP_BENCHMARK, value = "cohere-transcribe", entry = "nano-it")
        assertTrue("unexpected reply: $raw", !raw.contains("\"error\""))

        verify {
            coordinator.startBenchmark(
                "cohere-transcribe", dir.absolutePath,
                context.getString(com.antivocale.app.R.string.cohere_transcribe_name) + " (" +
                    context.getString(com.antivocale.app.R.string.cohere_transcribe_nano_it_title) + ")",
                scope)
        }
    }

    @Test
    fun `benchmark_state renders every coordinator state shape`() = runTest {
        val idle = JSONObject(ops.handle(TestSpiOps.OP_BENCHMARK_STATE))
        assertEquals("benchmark_state", idle.getString("op"))
        assertEquals("idle", idle.getString("state"))
        assertEquals("", idle.getString("target"))

        every { coordinator.state } returns MutableStateFlow<BenchmarkState>(
            BenchmarkState.Running(0.5f))
        assertEquals(0.5, JSONObject(ops.handle(TestSpiOps.OP_BENCHMARK_STATE))
            .getDouble("progress"), 0.0001)

        every { coordinator.state } returns MutableStateFlow<BenchmarkState>(
            BenchmarkState.Complete(BenchmarkResult(
                modelId = "sherpa-onnx", inferenceTimeMs = 4200,
                audioDurationSeconds = 10f, peakMemoryMb = 512f, provider = "cpu")))
        assertEquals("sherpa-onnx", JSONObject(ops.handle(TestSpiOps.OP_BENCHMARK_STATE))
            .getJSONObject("result").getString("modelId"))

        every { coordinator.state } returns MutableStateFlow<BenchmarkState>(
            BenchmarkState.Error("boom"))
        assertEquals("boom", JSONObject(ops.handle(TestSpiOps.OP_BENCHMARK_STATE))
            .getString("error"))
    }

    @Test
    fun `benchmark_cancel delegates and reports whether a run was in flight`() = runTest {
        var cancelled = false
        // Review R3: the op reports the coordinator's return value, computed
        // inside the cancel's own critical section (no pre-snapshot).
        every { coordinator.cancelBenchmark() } answers { cancelled = true; true }

        val json = JSONObject(ops.handle(TestSpiOps.OP_BENCHMARK_CANCEL))

        assertTrue(json.getBoolean("cancelled"))
        assertTrue(cancelled)

        every { coordinator.cancelBenchmark() } answers { false }
        assertEquals(false, JSONObject(ops.handle(TestSpiOps.OP_BENCHMARK_CANCEL)).getBoolean("cancelled"))
    }
}
