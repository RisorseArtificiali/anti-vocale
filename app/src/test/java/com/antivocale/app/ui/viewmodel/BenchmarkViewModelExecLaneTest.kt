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
import com.antivocale.app.testing.await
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * TASK-1176: the Cohere card's benchmark drives the exec lane. The VM must
 * route the cohere-transcribe entry id to the llm backend instance with a
 * LiteRTConfig over the resolved litertlm bundle FILE (not the variant dir
 * the click passes) and key the result under the ENTRY id (never the shared
 * llm backend id, or a Cohere run would overwrite the Gemma card's cached
 * result).
 *
 * TASK-1178: cancel rides JOB cancellation into OmniRunnerExecutor's
 * per-call watchdog (the cancelled call's own subprocess dies); the
 * coordinator must NEVER kill the shared runner lane itself (the tail race:
 * a user transcription that took the lane after the benchmark's own decode
 * finished would die to a coordinator-side cancelRunner). The llmManager
 * mock stays only to pin that zero-lane rule.
 *
 * TASK-912: the engine now lives in BenchmarkCoordinator (the VM is a thin
 * relay so the test SPI's benchmark op drives the same run). These tests
 * still drive the VM's public surface, pinning the extraction; the
 * ownerCleared tests below drive the coordinator directly.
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
            // TASK-1409 A2: a relaxed mockk fabricates a child mock for the nullable
            // gate; the interface default (no per-file gate) must hold.
            every { fileLanguageGate } returns null

        every { id } returns "llm"
    }

    private val capturedConfigs =
        java.util.concurrent.ConcurrentLinkedQueue<Pair<BackendConfig, String?>>()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        // TASK-1178 review round: production resolves the Cohere arm through
        // the llm BACKEND id (the coordinator's root gate routes catalog
        // entry ids there), so this is the only mapping the tests need.
        coEvery { backendManager.getBackend("llm") } returns llmBackend
        stubSuccessfulRun()
    }

    /** The default success answer, one owner so a test that re-stubs the
     *  manager (the rethrow test overrides it with a cancellation, then
     *  restores) cannot drift from the setUp shape (mockk has no
     *  restore-default operation). */
    private fun stubSuccessfulRun() {
        coEvery {
            benchmarkManager.runBenchmark(any(), any(), any(), any())
        } answers {
            capturedConfigs.add(secondArg<BackendConfig>() to arg<String>(3))
            Result.success(BenchmarkResult(
                modelId = "cohere-transcribe", inferenceTimeMs = 1,
                audioDurationSeconds = 10f, peakMemoryMb = 1f))
        }
    }

    private fun coordinator(): com.antivocale.app.benchmark.BenchmarkCoordinator =
        com.antivocale.app.benchmark.BenchmarkCoordinator(
            benchmarkManager, backendManager, preferencesManager,
            externalModelStore, appContext)

    private fun vm(): BenchmarkViewModel = register(BenchmarkViewModel(coordinator()))

    private suspend fun awaitRun() {
        io.mockk.coVerify(timeout = 10_000) {
            benchmarkManager.runBenchmark(any(), any(), any(), any())
        }
    }

    /**
     * TASK-1209: the run coroutine emits on a REAL Dispatchers.IO lane, so
     * awaiting it with a withTimeout directly on runTest's virtual scheduler
     * races the runner's jump to the pending virtual timer: the timeout
     * fires at ~0 real time whenever the emission trails the suspension by
     * about a millisecond (probe-proven 10/10), which full-suite load makes
     * routine. Awaiting on this real single-thread lane keeps the timeout
     * timer real, per the kotlinx-coroutines-test guidance. The division of
     * labor since TASK-1299: withTimeout-style awaits that must return the
     * Error state OBJECT go through this lane (awaitErrorState), the
     * predicate-only wall-clock waits go through the shared self-diagnosing
     * testing.await (awaitRunComplete below); no site in this class carries
     * a private poll loop.
     */
    private val realTimeLane = Dispatchers.Default.limitedParallelism(1)

    /** TASK-1299: the run's terminal state over the real exec lane, one
     *  shared form for every Complete wait in this class (the state renders
     *  the variant name and target, synchronous reads; the self-diagnosing
     *  timeout names them on a red). */
    private suspend fun kotlinx.coroutines.test.TestScope.awaitRunComplete(
        coordinator: com.antivocale.app.benchmark.BenchmarkCoordinator,
    ) = await("the benchmark run to reach Complete",
        state = {
            "state=${coordinator.state.value::class.java.simpleName}" +
                ", target=${coordinator.targetName.value}"
        }) {
        coordinator.state.value is com.antivocale.app.benchmark.BenchmarkState.Complete
    }

    private suspend fun awaitErrorState(vm: BenchmarkViewModel) =
        try {
            withContext(realTimeLane) {
                withTimeout(10_000) {
                    vm.benchmarkState.first {
                        it is com.antivocale.app.benchmark.BenchmarkState.Error
                    } as com.antivocale.app.benchmark.BenchmarkState.Error
                }
            }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("the benchmark error state never landed within 10s of real time", e)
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
        val state = awaitErrorState(vm)
        assertEquals("missing cohere-transcribe", state.message)
        assertNull(capturedConfigs.peek())
    }

    /**
     * TASK-1178 finding 4: a missing llm BACKEND is an engine-availability
     * problem, not a model-files problem; it must report the distinct
     * benchmark_backend_unavailable message, never the folder-missing one
     * that points the user at a pointless re-download.
     */
    @Test
    fun `a missing llm backend reports the distinct unavailable state`() = kotlinx.coroutines.test.runTest {
        val dir = tmp.newFolder("cohere-transcribe-no-backend")
        File(dir, "cohere.litertlm").writeText("x")
        coEvery { backendManager.getBackend("llm") } returns null
        every {
            appContext.getString(com.antivocale.app.R.string.benchmark_backend_unavailable,
                "cohere-transcribe")
        } returns "unavailable cohere-transcribe"

        val vm = vm()
        vm.startBenchmark("cohere-transcribe", dir.absolutePath, "Cohere")
        val state = awaitErrorState(vm)
        assertEquals("unavailable cohere-transcribe", state.message)
        assertNull(capturedConfigs.peek())
    }

    /**
     * TASK-1273: the bare llm backend id (the SPI op's value=llm dispatch)
     * gets the whistle root refusal. The generic arm would hand the llm
     * catalog entry a SherpaOnnxConfig (the config-type failure the op
     * surfaced on device) only after the manager displaced any warm
     * engine, so the gate fires before any config assembly: the attached
     * catalog proves the rejection precedes the entry lookup, and the
     * dead rerun pins the rejected-engine-never-reruns rule.
     */
    @Test
    fun `the bare llm backend id is refused at the root like whistle`() = kotlinx.coroutines.test.runTest {
        com.antivocale.app.testing.attachBundledCatalog(appContext)
        val dir = tmp.newFolder("gemma-4-e2b")
        File(dir, "gemma-4-E2B-it.litertlm").writeText("stub")
        every {
            appContext.getString(com.antivocale.app.R.string.benchmark_unsupported_engine)
        } returns "unsupported engine"

        val vm = vm()
        vm.startBenchmark("llm", dir.absolutePath, "Gemma 4 E2B")
        val state = awaitErrorState(vm)
        assertEquals("unsupported engine", state.message)
        // Nothing measured (the queue stays empty through the rerun too: a
        // rejected engine never becomes a rerunnable target).
        vm.rerunBenchmark()
        assertNull(capturedConfigs.peek())
    }

    /**
     * TASK-1273 review nit: the gate line's whistle half, pinned. The llm
     * disjunct joined an existing condition; a future gate merge that drops
     * the whistle arm would re-open the TASK-853 unload-then-fail trap
     * silently, so both halves of the line carry a refusal pin.
     */
    @Test
    fun `the whistle id stays refused at the same root`() = kotlinx.coroutines.test.runTest {
        coEvery { backendManager.getBackend("whistle") } returns llmBackend
        every {
            appContext.getString(com.antivocale.app.R.string.benchmark_unsupported_engine)
        } returns "unsupported engine"

        val vm = vm()
        vm.startBenchmark("whistle", "/whistle-dir", "Whistle")
        val state = awaitErrorState(vm)
        assertEquals("unsupported engine", state.message)
        assertNull(capturedConfigs.peek())
    }

    /**
     * TASK-1178: a mid-flight cancel stops the run through JOB cancellation
     * (the executor's per-call watchdog destroys the subprocess); the
     * coordinator never touches the shared runner lane itself. This test
     * HOLDS the run open (the manager answer blocks on a latch) and cancels
     * mid-flight.
     */
    @Test
    @kotlinx.coroutines.ExperimentalCoroutinesApi
    // Review F5: the real-time latches below race the harness's whole-test
    // timeout, so this test pins its own instead of leaning on the default.
    fun `cancel stops the run without touching the shared runner lane`() = kotlinx.coroutines.test.runTest(timeout = 60.seconds) {
        val dir = tmp.newFolder("cohere-transcribe-nano-en")
        File(dir, "cohere.litertlm").writeText("x")

        val runStarted = java.util.concurrent.CountDownLatch(1)
        val runHold = java.util.concurrent.CountDownLatch(1)
        coEvery { benchmarkManager.runBenchmark(any(), any(), any(), any()) } answers {
            runStarted.countDown()
            runHold.await(5, java.util.concurrent.TimeUnit.SECONDS)
            capturedConfigs.add(secondArg<BackendConfig>() to arg<String>(3))
            Result.success(BenchmarkResult(
                modelId = "cohere-transcribe", inferenceTimeMs = 1,
                audioDurationSeconds = 10f, peakMemoryMb = 1f))
        }

        val vm = vm()
        vm.startBenchmark("cohere-transcribe", dir.absolutePath, "Cohere nano en")
        check(runStarted.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "run never started" }
        // Review R3: the cancel's Boolean is computed in the same critical
        // section as the cancel itself.
        assertTrue(vm.cancelBenchmark())
        runHold.countDown()

        // TASK-1178: the runner teardown is the executor watchdog's job now;
        // the coordinator-side kill is the tail-race bug this task closes.
        verify(exactly = 0) { llmManager.cancelRunner() }
    }

    /**
     * TASK-1178: an idle dialog must not touch the shared runner lane (the
     * zero-lane rule in the class KDoc).
     */
    @Test
    fun `cancel with no run in flight never touches the runner`() {
        assertEquals(false, vm().cancelBenchmark())

        verify(exactly = 0) { llmManager.cancelRunner() }
    }



    /**
     * TASK-1313: the manager now RETHROWS the cancellation (the engine-lane
     * alignment; see BenchmarkManagerCancellationTest for the red-then-green
     * proof). This is the consumer-side pin, green before AND after that
     * change: a cancelled run whose runBenchmark surfaces the CancellationException
     * keeps the user state exactly where the folded shape kept it (Idle,
     * cancelBenchmark's synchronous write; no Error lands after the cancel),
     * and the coordinator's scope survives the rethrow - the rerun reaches
     * the manager again and completes.
     */
    @Test
    fun `a rethrown cancellation keeps the cancelled run silent and the coordinator rerunnable`() = kotlinx.coroutines.test.runTest(timeout = 60.seconds) {
        val dir = tmp.newFolder("cohere-transcribe-nano-rethrow")
        File(dir, "cohere.litertlm").writeText("x")

        val runStarted = java.util.concurrent.CountDownLatch(1)
        val ceSurfaced = java.util.concurrent.CountDownLatch(1)
        coEvery { benchmarkManager.runBenchmark(any(), any(), any(), any()) } coAnswers {
            runStarted.countDown()
            try {
                kotlinx.coroutines.awaitCancellation()
            } catch (e: kotlinx.coroutines.CancellationException) {
                ceSurfaced.countDown()
                throw e
            }
        }

        val coordinator = coordinator()
        val laneJob = kotlinx.coroutines.SupervisorJob()
        val asyncLane = register(kotlinx.coroutines.CoroutineScope(
            Dispatchers.IO + laneJob))
        coordinator.startBenchmark("cohere-transcribe", dir.absolutePath, "Cohere nano rethrow", asyncLane)
        check(runStarted.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "run never started" }
        assertTrue(coordinator.cancelBenchmark())
        check(ceSurfaced.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "the cancellation never surfaced" }
        // ceSurfaced counts down BEFORE the mock rethrows, so join the run
        // job itself before reading state: the Idle assertion then has a
        // happens-before edge with the cancelled coroutine's completion and
        // cannot race a hypothetical post-cancel coordinator write.
        laneJob.children.toList().forEach { it.join() }

        assertTrue("the cancelled run must stay Idle, never Error",
            coordinator.state.value is com.antivocale.app.benchmark.BenchmarkState.Idle)

        // The rethrown CE must not take the lane down: a rerun reaches the
        // manager again and completes normally.
        stubSuccessfulRun()
        coordinator.rerunBenchmark(asyncLane)
        awaitRunComplete(coordinator)
    }



    /**
     * TASK-1341: the INNER half of the rethrow contract (the twin test above
     * pins the external half). runBenchmark rethrows the CancellationException
     * (TASK-1313), and this class is born inside the engine chain while the
     * run job is still ALIVE: nobody cancels anything, the mock reports
     * progress through the real onProgress path and then throws. With no CE
     * terminal in the launch, the coroutine dies cancelled, the fold never
     * runs, and BenchmarkState.Running becomes terminal (the endless-spinner
     * class; the state the dialog and the SPI benchmark_state op read
     * forever). The catch must land Error instead, exactly where the folded
     * shape landed it before the rethrow.
     */
    @Test
    fun `an inner cancellation with the run job alive lands Error instead of stranding Running`() = kotlinx.coroutines.test.runTest(timeout = 60.seconds) {
        val dir = tmp.newFolder("cohere-transcribe-nano-inner-ce")
        File(dir, "cohere.litertlm").writeText("x")

        val runStarted = java.util.concurrent.CountDownLatch(1)
        coEvery { benchmarkManager.runBenchmark(any(), any(), any(), any()) } coAnswers {
            // Report progress first through the coordinator's real
            // onProgress callback, so the stranded state under the bug is
            // Running (the production shape), not an incidental Idle.
            thirdArg<(Float) -> Unit>().invoke(0.5f)
            runStarted.countDown()
            throw kotlinx.coroutines.CancellationException("engine-born cancellation")
        }

        val coordinator = coordinator()
        val laneJob = kotlinx.coroutines.SupervisorJob()
        val asyncLane = register(kotlinx.coroutines.CoroutineScope(
            Dispatchers.IO + laneJob))
        coordinator.startBenchmark("cohere-transcribe", dir.absolutePath, "Cohere nano inner", asyncLane)
        check(runStarted.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "run never started" }
        // Join the run job itself before reading state (the twin test's
        // happens-before rule): the assertion then cannot race the
        // coroutine's completion, whichever way it completes.
        laneJob.children.toList().forEach { it.join() }

        val state = coordinator.state.value
        assertTrue("an inner cancellation must land a terminal Error, was: $state",
            state is com.antivocale.app.benchmark.BenchmarkState.Error)
        assertEquals("engine-born cancellation",
            (state as com.antivocale.app.benchmark.BenchmarkState.Error).message)

        // The inner CE must not take the lane down either: a rerun reaches
        // the manager again and completes normally.
        stubSuccessfulRun()
        coordinator.rerunBenchmark(asyncLane)
        awaitRunComplete(coordinator)
    }

    @Test
    fun `resolveBundleFile finds the litertlm file under the variant dir`() {
        val dir = tmp.newFolder("cohere-transcribe-nano-en")
        val nested = File(dir, "nested").apply { mkdirs() }
        File(dir, "notes.txt").writeText("x")
        val bundle = File(nested, "cohere-transcribe-2.0-nano_en_int8.litertlm").apply { writeText("x") }

        val coordinator = coordinator()
        assertEquals(bundle.absolutePath, coordinator.resolveBundleFile(dir.absolutePath)?.absolutePath)
        assertNull(coordinator.resolveBundleFile(tmp.root.absolutePath + "/does-not-exist"))
    }

    /**
     * TASK-912: a cleared owner (the dialog's ViewModel going away) cancels
     * ONLY its own scope's run; an async-lane run the SPI started must
     * survive the tab navigation. TASK-1178: the subprocess teardown is the
     * executor watchdog's, never this class's (the zero-lane rule).
     */
    @Test
    // Review F5's timeout rationale: real-time latches race the harness's
    // whole-test timeout, pinned explicitly here.
    fun `ownerCleared cancels its own run but not another scope's`() = kotlinx.coroutines.test.runTest(timeout = 60.seconds) {
        val dir = tmp.newFolder("cohere-transcribe-nano-it")
        File(dir, "cohere.litertlm").writeText("x")

        val runStarted = java.util.concurrent.CountDownLatch(1)
        val runHold = java.util.concurrent.CountDownLatch(1)
        coEvery { benchmarkManager.runBenchmark(any(), any(), any(), any()) } answers {
            runStarted.countDown()
            runHold.await(5, java.util.concurrent.TimeUnit.SECONDS)
            Result.success(BenchmarkResult(
                modelId = "cohere-transcribe", inferenceTimeMs = 1,
                audioDurationSeconds = 10f, peakMemoryMb = 1f))
        }

        // The SPI-style owner: its own scope, NOT the ViewModel's.
        val asyncLane = register(kotlinx.coroutines.CoroutineScope(
            Dispatchers.IO + kotlinx.coroutines.SupervisorJob()))
        val coordinator = coordinator()
        coordinator.startBenchmark("cohere-transcribe", dir.absolutePath, "Cohere", asyncLane)
        check(runStarted.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "run never started" }

        // A different scope clearing (the dialog going away) must leave the
        // async-lane run untouched: no runner kill while it is in flight.
        val dialogScope = register(kotlinx.coroutines.CoroutineScope(
            Dispatchers.Unconfined + kotlinx.coroutines.SupervisorJob()))
        coordinator.ownerCleared(dialogScope)
        verify(exactly = 0) { llmManager.cancelRunner() }

        // The run's own owner clearing cancels it; the subprocess teardown is
        // the executor watchdog's job, never this class (TASK-1178).
        coordinator.ownerCleared(asyncLane)
        runHold.countDown()
        verify(exactly = 0) { llmManager.cancelRunner() }
    }

    /**
     * TASK-912: with nothing left in flight, a cleared owner resets the
     * presentation state, exactly as the per-ViewModel state flow died with
     * the ViewModel before the extraction (the next dialog composes fresh).
     */
    @Test
    fun `ownerCleared with an idle run clears the presentation state`() = kotlinx.coroutines.test.runTest(timeout = 60.seconds) {
        val dir = tmp.newFolder("cohere-transcribe-nano-idle")
        File(dir, "cohere.litertlm").writeText("x")

        val coordinator = coordinator()
        val dialogScope = register(kotlinx.coroutines.CoroutineScope(
            Dispatchers.Unconfined + kotlinx.coroutines.SupervisorJob()))
        coordinator.startBenchmark("cohere-transcribe", dir.absolutePath, "Cohere", dialogScope)
        // The setUp mock answers success immediately; the launch rides IO
        // (REAL time), so a virtual-time withTimeout inside runTest would
        // expire before the state ever lands. The shared await polls on the
        // wall clock and its timeout names the hop state (TASK-1299).
        awaitRunComplete(coordinator)
        assertEquals("Cohere", coordinator.targetName.value)

        coordinator.ownerCleared(dialogScope)
        assertTrue(coordinator.state.value is com.antivocale.app.benchmark.BenchmarkState.Idle)
        assertEquals("", coordinator.targetName.value)
    }

    /**
     * Review R2: closing the dialog (dismiss) must not wipe the
     * presentation under a FOREIGN in-flight run (an SPI-lane benchmark
     * would read idle until its next progress write); the owner's dismiss
     * still resets.
     */
    @Test
    fun `dismiss keeps a foreign in-flight run visible and resets for its owner`() = kotlinx.coroutines.test.runTest(timeout = 60.seconds) {
        val dir = tmp.newFolder("cohere-transcribe-nano-dismiss")
        File(dir, "cohere.litertlm").writeText("x")

        val runStarted = java.util.concurrent.CountDownLatch(1)
        val runHold = java.util.concurrent.CountDownLatch(1)
        coEvery { benchmarkManager.runBenchmark(any(), any(), any(), any()) } answers {
            // Write Running(0.5) synchronously inside the run, like the
            // production onProgress path does, then hold.
            thirdArg<(Float) -> Unit>().invoke(0.5f)
            runStarted.countDown()
            runHold.await(5, java.util.concurrent.TimeUnit.SECONDS)
            Result.success(BenchmarkResult(
                modelId = "cohere-transcribe", inferenceTimeMs = 1,
                audioDurationSeconds = 10f, peakMemoryMb = 1f))
        }

        val asyncLane = register(kotlinx.coroutines.CoroutineScope(
            Dispatchers.IO + kotlinx.coroutines.SupervisorJob()))
        val dialogScope = register(kotlinx.coroutines.CoroutineScope(
            Dispatchers.Unconfined + kotlinx.coroutines.SupervisorJob()))
        val coordinator = coordinator()
        coordinator.startBenchmark("cohere-transcribe", dir.absolutePath, "Cohere", asyncLane)
        check(runStarted.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "run never started" }

        // Foreign dismiss: the Running state survives untouched.
        coordinator.dismissBenchmark(dialogScope)
        val running = coordinator.state.value as com.antivocale.app.benchmark.BenchmarkState.Running
        assertEquals(0.5f, running.progress, 0.001f)

        // The owner's clear cancels and resets.
        coordinator.ownerCleared(asyncLane)
        runHold.countDown()
        assertTrue(coordinator.state.value is com.antivocale.app.benchmark.BenchmarkState.Idle)
    }

    /**
     * Review R4: a non-owner clear (an unrelated tab navigation) must not
     * erase the rerun target of a finished SPI run - the dialog's Retry
     * button keeps working.
     */
    @Test
    fun `a non-owner clear keeps the rerun target alive`() = kotlinx.coroutines.test.runTest(timeout = 60.seconds) {
        val dir = tmp.newFolder("cohere-transcribe-nano-rerun")
        File(dir, "cohere.litertlm").writeText("x")

        val asyncLane = register(kotlinx.coroutines.CoroutineScope(
            Dispatchers.IO + kotlinx.coroutines.SupervisorJob()))
        val dialogScope = register(kotlinx.coroutines.CoroutineScope(
            Dispatchers.Unconfined + kotlinx.coroutines.SupervisorJob()))
        val coordinator = coordinator()
        coordinator.startBenchmark("cohere-transcribe", dir.absolutePath, "Cohere", asyncLane)
        awaitRunComplete(coordinator)

        coordinator.ownerCleared(dialogScope)
        coordinator.rerunBenchmark(dialogScope)
        // The rerun target survived the non-owner clear: a SECOND run fires.
        io.mockk.coVerify(timeout = 10_000, exactly = 2) {
            benchmarkManager.runBenchmark(any(), any(), any(), any())
        }
    }
}
