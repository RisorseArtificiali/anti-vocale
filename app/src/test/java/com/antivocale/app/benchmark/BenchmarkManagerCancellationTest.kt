package com.antivocale.app.benchmark

import android.content.Context
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.transcription.BackendConfig
import com.antivocale.app.transcription.BackendRegistry
import com.antivocale.app.transcription.CancelProbe
import com.antivocale.app.transcription.TranscriptionBackend
import com.antivocale.app.transcription.launchCancelProbe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1313, site 8 (maintainer decision 2026-12-28): the benchmark lane
 * aligns with the engine lanes. The explicit catch(CancellationException)
 * used to fold the cancellation into Result.failure, so a cancelled run was
 * ANSWERED with a failure; it must rethrow instead. Unlike the engine lanes
 * there is no withContext exit around the suspend calls, so the fold
 * swallowed EVERY CancellationException class: the external cancel (the one
 * production has a trigger for today: cancelBenchmark cancels the run job
 * mid-initialize) and an inner cancellation born inside the engine chain
 * while the run job is alive (no production trigger today; the
 * transcription-lane twin of that class is TASK-1337). Both tests pin
 * propagation with the same drain pins; the consumer-side consequence of
 * the inner class (no CE terminal in BenchmarkCoordinator's launch) is
 * tracked as TASK-1341.
 */
class BenchmarkManagerCancellationTest {

    private val context = mockk<Context>(relaxed = true)
    private val preferencesManager = mockk<PreferencesManager>(relaxed = true)
    // Same harness shape as BenchmarkManagerResidencyTest: a SPY registry
    // whose byBackendId answers null (this test never reaches the
    // display-name resolve; the cancel lands inside initialize).
    private val backendRegistry = io.mockk.spyk(
        BackendRegistry(mockk(relaxed = true), mockk(relaxed = true))) {
        every { byBackendId(any()) } returns null
    }

    private fun backend(): TranscriptionBackend = mockk(relaxed = true) {
        every { id } returns "whisper"
        every { displayName } returns "Whisper"
        every { isReady() } returns false
        every { isBusy() } returns false
    }

    @Test
    fun `an external cancel mid-initialize propagates instead of answering with a failure`() = runBlocking {
        val backend = backend()
        val initializeReached = CompletableDeferred<Unit>()
        coEvery { backend.initialize(any(), any()) } coAnswers {
            initializeReached.complete(Unit)
            awaitCancellation()
        }
        val manager = BenchmarkManager(context, preferencesManager, backendRegistry)
        val config = BackendConfig.SherpaOnnxConfig(
            modelDir = "/models/whisper-b", modelType = "whisper", numThreads = 4)

        val probe = CancelProbe()
        launchCancelProbe(probe) { manager.runBenchmark(backend, config) }
        withTimeout(10_000) { initializeReached.await() }
        probe.job.cancelAndJoin()

        assertFalse("a cancelled benchmark must not be answered with a failure",
            probe.answered.get())
        assertTrue("the surfacing exception must be the cancellation",
            probe.completion.get() is CancellationException)
        // Release pin: the rethrow must not skip the drain finally (the cold
        // engine is unloaded exactly once; no displacement happened).
        verify(exactly = 1) { backend.unload() }
        // TASK-1010 pin: the dictionary re-arm gate resets on the cancel exit.
        assertFalse(BenchmarkManager.running)
    }

    /**
     * INNER cancellation (the class with no production trigger today, the
     * TASK-1337 twin): an engine-born CancellationException surfacing while
     * the run job is alive. The fold answered this class with a failure too;
     * the rethrow arm must propagate it. The meaningful isCancelled pin
     * lives here (nobody cancels the job: the propagated CE is what ends
     * it).
     */
    @Test
    fun `an inner cancellation propagates instead of answering with a failure`() = runBlocking {
        val backend = backend()
        coEvery { backend.initialize(any(), any()) } coAnswers {
            throw CancellationException("child scope cancelled upstream")
        }
        val manager = BenchmarkManager(context, preferencesManager, backendRegistry)
        val config = BackendConfig.SherpaOnnxConfig(
            modelDir = "/models/whisper-b", modelType = "whisper", numThreads = 4)

        val probe = CancelProbe()
        launchCancelProbe(probe) { manager.runBenchmark(backend, config) }
        probe.job.join()

        assertFalse("an inner cancellation must not be answered with a failure",
            probe.answered.get())
        assertTrue("the propagated cancellation is what ends the job",
            probe.job.isCancelled)
        val cause = probe.completion.get()
        assertNotNull("the job must complete with the cancellation, not return", cause)
        assertTrue("expected the CancellationException to propagate, got: $cause",
            cause is CancellationException)
        // Same drain pins as the external class.
        verify(exactly = 1) { backend.unload() }
        assertFalse(BenchmarkManager.running)
    }
}
