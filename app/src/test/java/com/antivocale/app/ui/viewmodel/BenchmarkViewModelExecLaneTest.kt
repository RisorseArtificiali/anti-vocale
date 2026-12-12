package com.antivocale.app.ui.viewmodel

import android.content.Context
import com.antivocale.app.benchmark.BenchmarkManager
import com.antivocale.app.benchmark.BenchmarkResult
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.manager.LlmManager
import com.antivocale.app.transcription.BackendConfig
import com.antivocale.app.transcription.TranscriptionBackend
import com.antivocale.app.transcription.TranscriptionBackendManager
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * TASK-1176: the Cohere card's benchmark drives the exec lane. The VM must
 * route the cohere-transcribe entry id to the llm backend instance with a
 * LiteRTConfig over the resolved litertlm bundle FILE (not the variant dir
 * the click passes), key the result under the ENTRY id (never the shared
 * llm backend id, or a Cohere run would overwrite the Gemma card's cached
 * result), and cancel through LlmManager.cancelRunner (the runner's
 * blocking waitFor only unblocks when the PROCESS is destroyed).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BenchmarkViewModelExecLaneTest : ViewModelTeardownTest() {

    @get:Rule
    val tmp = TemporaryFolder()

    private val benchmarkManager = mockk<BenchmarkManager>(relaxed = true)
    private val backendManager = mockk<TranscriptionBackendManager>()
    private val preferencesManager = mockk<PreferencesManager>(relaxed = true)
    private val externalModelStore = mockk<ExternalModelStore>(relaxed = true)
    private val llmManager = mockk<LlmManager>(relaxed = true)
    private val appContext = mockk<Context>(relaxed = true)

    /** The llm backend instance the route must resolve (relaxed: id only). */
    private val llmBackend = mockk<TranscriptionBackend>(relaxed = true) {
        every { id } returns "llm"
    }

    private val capturedConfigs =
        java.util.concurrent.ConcurrentLinkedQueue<Pair<BackendConfig, String?>>()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        every { backendManager.getBackend("cohere-transcribe") } returns llmBackend
        every { backendManager.getBackend("llm") } returns llmBackend
        coEvery {
            benchmarkManager.runBenchmark(any(), any(), any(), any())
        } answers {
            capturedConfigs.add(secondArg<BackendConfig>() to arg<String>(3))
            Result.success(BenchmarkResult(
                modelId = "cohere-transcribe", inferenceTimeMs = 1,
                audioDurationSeconds = 10f, peakMemoryMb = 1f))
        }
    }

    private fun vm(): BenchmarkViewModel = register(BenchmarkViewModel(
        benchmarkManager, backendManager, preferencesManager,
        externalModelStore, appContext, llmManager))

    private suspend fun awaitRun() {
        io.mockk.coVerify(timeout = 10_000) {
            benchmarkManager.runBenchmark(any(), any(), any(), any())
        }
    }

    @Test
    @kotlinx.coroutines.ExperimentalCoroutinesApi
    fun `cohere entry routes to the llm backend with a LiteRTConfig over the bundle file`() = kotlinx.coroutines.test.runTest {
        val dir = tmp.newFolder("cohere-transcribe-nano-it")
        File(dir, "cohere-transcribe-2.0-nano_it_int8.litertlm").writeText("x")

        val vm = vm()
        vm.startBenchmark("cohere-transcribe", dir.absolutePath, "Cohere nano it")
        awaitRun()

        val (config, resultModelId) = capturedConfigs.peek()
        assertEquals(dir.resolve("cohere-transcribe-2.0-nano_it_int8.litertlm").absolutePath,
            (config as BackendConfig.LiteRTConfig).modelPath)
        assertEquals("cohere-transcribe", resultModelId)
    }

    @Test
    fun `a missing bundle file fails into the existing folder-missing state`() = kotlinx.coroutines.test.runTest {
        val dir = tmp.newFolder("cohere-transcribe-nano-empty")
        every {
            appContext.getString(com.antivocale.app.R.string.benchmark_model_folder_missing,
                "cohere-transcribe")
        } returns "missing cohere-transcribe"

        val vm = vm()
        vm.startBenchmark("cohere-transcribe", dir.absolutePath, "Cohere")
        // Routing (and the dir walk) happens on IO; await the error state.
        val state = kotlinx.coroutines.withTimeout(10_000) {
            vm.benchmarkState.first {
                it is com.antivocale.app.benchmark.BenchmarkState.Error
            } as com.antivocale.app.benchmark.BenchmarkState.Error
        }
        assertEquals("missing cohere-transcribe", state.message)
        assertNull(capturedConfigs.peek())
    }

    /**
     * Code-review round: cancelRunner fires only while the benchmark's own
     * run is genuinely in flight, so this test HOLDS the run open (the
     * manager answer blocks on a latch) and cancels mid-flight; a completed
     * run must answer cancel without touching the lane (the next test).
     */
    @Test
    @kotlinx.coroutines.ExperimentalCoroutinesApi
    // Review F5: the real-time latches below race runTest's default 10s
    // dispatch timeout, so this test carries its own generous timeout.
    fun `cancel destroys the runner subprocess through cancelRunner`() = kotlinx.coroutines.test.runTest(timeout = 60.seconds) {
        val dir = tmp.newFolder("cohere-transcribe-nano-en")
        File(dir, "cohere.litertlm").writeText("x")

        val runStarted = java.util.concurrent.CountDownLatch(1)
        val runHold = java.util.concurrent.CountDownLatch(1)
        coEvery { benchmarkManager.runBenchmark(any(), any(), any(), any()) } answers {
            runStarted.countDown()
            runHold.await(10, java.util.concurrent.TimeUnit.SECONDS)
            capturedConfigs.add(secondArg<BackendConfig>() to arg<String>(3))
            Result.success(BenchmarkResult(
                modelId = "cohere-transcribe", inferenceTimeMs = 1,
                audioDurationSeconds = 10f, peakMemoryMb = 1f))
        }

        val vm = vm()
        vm.startBenchmark("cohere-transcribe", dir.absolutePath, "Cohere nano en")
        check(runStarted.await(10, java.util.concurrent.TimeUnit.SECONDS)) { "run never started" }
        vm.cancelBenchmark()
        runHold.countDown()

        verify(exactly = 1) { llmManager.cancelRunner() }
    }

    /**
     * Code-review round: cancelRunner fires ONLY while the benchmark's own
     * run is in flight, so an idle dialog must not touch the lane.
     */
    @Test
    fun `cancel with no run in flight never touches the runner`() {
        vm().cancelBenchmark()

        verify(exactly = 0) { llmManager.cancelRunner() }
    }



    @Test
    fun `resolveBundleFile finds the litertlm file under the variant dir`() {
        val dir = tmp.newFolder("cohere-transcribe-nano-en")
        val nested = File(dir, "nested").apply { mkdirs() }
        File(dir, "notes.txt").writeText("x")
        val bundle = File(nested, "cohere-transcribe-2.0-nano_en_int8.litertlm").apply { writeText("x") }

        val vm = vm()
        assertEquals(bundle.absolutePath, vm.resolveBundleFile(dir.absolutePath)?.absolutePath)
        assertNull(vm.resolveBundleFile(tmp.root.absolutePath + "/does-not-exist"))
    }
}
