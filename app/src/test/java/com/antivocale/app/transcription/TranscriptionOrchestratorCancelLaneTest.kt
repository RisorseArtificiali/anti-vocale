package com.antivocale.app.transcription

import android.content.Context
import com.antivocale.app.audio.AudioPreprocessor
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * TASK-1313 (the orchestrator side): a cancellation arriving from an engine
 * lane must settle through the cancellation arms (RequestMainOutcome.
 * Cancelled rethrown in the small frame, no Room work inside the cancelled
 * coroutine), never through the failure writeback. The engines were the
 * fold: a CancellationException caught inside a decode used to come back as
 * Result.failure and land here as a FAILED row. These tests pin the
 * receiving contract with the ENGINE'S NEW SHAPE (a backend that throws the
 * CE instead of folding it) and its counterproof (a real failure still
 * writes the failure arms; the pre-1313 folded shape lands in the failure
 * arms too, which is exactly why the engines must not fold).
 *
 * TASK-1337 (review F1 follow-up): the CANCELLED-JOB half of that contract
 * stays, and the INNER half gains one: a CE thrown while the request's job
 * is still LIVE must close the row through the failure arms instead of
 * self-cancelling the request job (the derivation lives at the catch that
 * decides it, TranscriptionOrchestrator.runRequestMain).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TranscriptionOrchestratorCancelLaneTest : TranscriptionOrchestratorTestBase() {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var backend: TranscriptionBackend

    override fun baseSetUp() {
        super.baseSetUp()
        backend = stubWhisperBackend()
        stubDefaultWhisperPreferences()
    }

    private fun stubSingleChunkStream() {
        every {
            audioPreprocessor.prepareAudioStream(
                inputPath = any(),
                maxChunkDurationSeconds = any(),
                context = any(),
                enableVad = any(),
                availableRamBytes = any(),
                maxHeapBytes = any())
        } returns flow {
            emit(AudioPreprocessor.StreamEvent.Header(
                AudioPreprocessor.StreamHeader(
                    sampleRate = 16000,
                    totalDurationSeconds = 5.0,
                    expectedChunkCount = 1
                )
            ))
            emit(AudioPreprocessor.StreamEvent.Chunk(
                AudioPreprocessor.StreamChunk(
                    samples = FloatArray(3) { it.toFloat() },
                    sampleRate = 16000,
                    chunkIndex = 0,
                    isLast = true
                )
            ))
        }
    }

    /** Review F4: the multi-chunk arm (the sequential/parallel decode loops,
     *  a different code path from the single-chunk pipeline the first cancel
     *  test drives) needs its own CE-shaped pin: a lane-local fold added
     *  there later would fail silently otherwise. */
    private fun stubTwoChunkStream() {
        every {
            audioPreprocessor.prepareAudioStream(
                inputPath = any(),
                maxChunkDurationSeconds = any(),
                context = any(),
                enableVad = any(),
                availableRamBytes = any(),
                maxHeapBytes = any())
        } returns flow {
            emit(AudioPreprocessor.StreamEvent.Header(
                AudioPreprocessor.StreamHeader(
                    sampleRate = 16000,
                    totalDurationSeconds = 10.0,
                    expectedChunkCount = 2
                )
            ))
            emit(AudioPreprocessor.StreamEvent.Chunk(
                AudioPreprocessor.StreamChunk(
                    samples = FloatArray(3) { it.toFloat() },
                    sampleRate = 16000,
                    chunkIndex = 0,
                    isLast = false
                )
            ))
            emit(AudioPreprocessor.StreamEvent.Chunk(
                AudioPreprocessor.StreamChunk(
                    samples = FloatArray(3) { it.toFloat() },
                    sampleRate = 16000,
                    chunkIndex = 1,
                    isLast = true
                )
            ))
        }
    }

    @Test
    fun `a cancellation thrown by the engine on the multi-chunk arm writes no failure either`() = runTest {
        stubTwoChunkStream()
        val decodeStarted = CompletableDeferred<Unit>()
        coEvery { backend.transcribeAudio(any(), any(), any()) } coAnswers {
            decodeStarted.complete(Unit)
            awaitCancellation()
        }

        val probe = CancelProbe()
        launchCancelProbe(probe) { runAudioRequest("cancel-lane-4") }
        withTimeout(10_000) { decodeStarted.await() }
        probe.job.cancelAndJoin()

        assertFalse("a cancelled request must not be answered", probe.answered.get())
        verify(exactly = 0) {
            listener.onError(any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) { logDao.closeAsError(any(), any(), any()) }
    }

    /** TASK-1337: an INNER cancellation (the second CE class in
     *  [decodeResultCatching]'s KDoc: thrown at a suspension point while
     *  the request's job is alive; no cancelAndJoin ever happens). The
     *  engine answers neither success nor a job-cancel suspension, it
     *  THROWS, exactly the shape the 1313 lanes pinned from the other
     *  side. */
    private fun stubEngineThrowsInnerCancellation(decodeStarted: CompletableDeferred<Unit>) {
        coEvery { backend.transcribeAudio(any(), any(), any()) } coAnswers {
            decodeStarted.complete(Unit)
            throw CancellationException("child scope cancelled upstream")
        }
    }

    /** The TASK-1337 inner-CE lane: the stream arm (single- vs multi-chunk,
     *  two decode code paths feeding the same main-frame catch) is the only
     *  difference between the two tests riding this helper. */
    private suspend fun CoroutineScope.assertInnerCancelClosesAsFailure(
        taskId: String,
        stubStream: () -> Unit,
    ) {
        stubStream()
        val decodeStarted = CompletableDeferred<Unit>()
        stubEngineThrowsInnerCancellation(decodeStarted)

        val probe = CancelProbe()
        launchCancelProbe(probe) { runAudioRequest(taskId) }
        withTimeout(10_000) { decodeStarted.await() }
        probe.job.join()

        assertTrue("a live-job inner cancellation must be answered as a failure",
            probe.answered.get())
        assertFalse("nobody cancelled this job; it must not end cancelled",
            probe.job.isCancelled)
        verify(exactly = 1) {
            listener.onError(any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(atLeast = 1) { logDao.closeAsError(any(), any(), any()) }
    }

    @Test
    fun `an inner cancellation at a live job closes the row as a failure instead of parking it`() = runTest {
        assertInnerCancelClosesAsFailure("inner-ce-1") { stubSingleChunkStream() }
    }

    /** Review-shape twin (the 1313 F4 pattern): the multi-chunk arm needs
     *  its own inner-CE pin. The stub fires on the FIRST decode attempt
     *  (the 1313 twin's same fidelity limit), so this drives the arm's
     *  entry dispatch into the same main-frame catch, not the loops'
     *  second chunk. */
    @Test
    fun `an inner cancellation at a live job on the multi-chunk arm closes the row too`() = runTest {
        assertInnerCancelClosesAsFailure("inner-ce-2") { stubTwoChunkStream() }
    }

    private suspend fun CoroutineScope.runAudioRequest(taskId: String): Result<String> =
        orchestrator.processRequest(
            taskId = taskId,
            requestType = "audio",
            filePath = temporaryFolder.newFile("audio.ogg").absolutePath,
            overrides = RequestOverrides(prompt = "", source = null, sourcePackage = null),
            queuePosition = 1,
            queueTotal = 1,
            context = mockk<Context>(relaxed = true),
            cacheDir = temporaryFolder.root,
            listener = listener,
            coroutineScope = this
        )

    @Test
    fun `a cancellation thrown by the engine settles through the cancellation arms, no failure writeback`() = runTest {
        stubSingleChunkStream()
        val decodeStarted = CompletableDeferred<Unit>()
        coEvery { backend.transcribeAudio(any(), any(), any()) } coAnswers {
            decodeStarted.complete(Unit)
            awaitCancellation()
        }

        val probe = CancelProbe()
        launchCancelProbe(probe) { runAudioRequest("cancel-lane-1") }
        withTimeout(10_000) { decodeStarted.await() }
        probe.job.cancelAndJoin()

        assertTrue("the cancelled request job must end cancelled", probe.job.isCancelled)
        assertFalse("a cancelled request must not be answered", probe.answered.get())
        assertTrue("the surfacing exception must be the cancellation",
            probe.completion.get() is CancellationException)
        verify(exactly = 0) {
            listener.onError(any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) { logDao.closeAsError(any(), any(), any()) }
    }

    /** The failure-lane counterproof: the mock's failure payload is the
     *  only difference between the two tests riding this helper. */
    private suspend fun CoroutineScope.assertFailureLane(failure: Throwable, taskId: String) {
        stubSingleChunkStream()
        coEvery { backend.transcribeAudio(any(), any(), any()) } returns Result.failure(failure)

        val result = runAudioRequest(taskId)

        assertTrue("the real failure must fail the request", result.isFailure)
        verify(exactly = 1) {
            listener.onError(any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(atLeast = 1) { logDao.closeAsError(any(), any(), any()) }
    }

    @Test
    fun `a real decode failure still reaches the failure arms`() = runTest {
        assertFailureLane(
            TranscriptionException.NativeError("engine died for real"), "cancel-lane-2")
    }

    @Test
    fun `the pre-1313 folded shape lands in the failure arms, which is why engines must not fold`() = runTest {
        // The OLD engine contract: the cancellation wrapped in a failure.
        assertFailureLane(
            TranscriptionException.NativeError(
                "folded", CancellationException("the user's cancel, swallowed by the engine")),
            "cancel-lane-3")
    }
}
