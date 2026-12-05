package com.antivocale.app.transcription

import android.content.Context
import com.antivocale.app.audio.AudioPreprocessor
import io.mockk.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class TranscriptionOrchestratorPipelineProgressiveTest : TranscriptionOrchestratorTestBase() {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var backend: TranscriptionBackend

    override fun baseSetUp() {
        super.baseSetUp()

        backend = stubWhisperBackend()

        every { preferencesManager.transcriptionBackend } returns flowOf("whisper")
        every { preferencesManager.vadEnabled } returns flowOf(false)
        every { preferencesManager.threadCount } returns flowOf(4)
        every { preferencesManager.defaultPrompt } returns flowOf("")
        every { preferencesManager.keepAliveTimeout } returns flowOf(5)
        every { preferencesManager.sherpaModelPath("whisper") } returns flowOf("/models/whisper")
        every { preferencesManager.inferenceProvider } returns flowOf("auto")
        every { preferencesManager.progressiveTranscription } returns flowOf(true)
        coEvery { transcriptionCalibrator.getEstimate(any(), any()) } returns null
    }

    // ---- Helpers ----

    /**
     * Sequences the backend's per-chunk decodes to [texts], in chunk order:
     * call k answers chunk k's text. The one variable across the tests that
     * need it is the text list; the stub shape itself never changes.
     */
    private fun stubChunkTexts(texts: List<String>) {
        var index = 0
        coEvery { backend.transcribeAudio(any(), any(), any()) } answers {
            Result.success(TranscriptionResult(text = texts[index++]))
        }
    }

    private fun stubMultiChunkStream(
        chunkCount: Int,
        durationSeconds: Double = 120.0
    ): List<FloatArray> {
        val chunks = (1..chunkCount).map { idx -> FloatArray(1000) { idx.toFloat() } }

        val streamEvents = buildList {
            add(AudioPreprocessor.StreamEvent.Header(
                AudioPreprocessor.StreamHeader(
                    sampleRate = 16000,
                    totalDurationSeconds = durationSeconds,
                    expectedChunkCount = chunkCount
                )
            ))
            chunks.forEachIndexed { index, samples ->
                add(AudioPreprocessor.StreamEvent.Chunk(
                    AudioPreprocessor.StreamChunk(
                        samples = samples,
                        sampleRate = 16000,
                        chunkIndex = index,
                        isLast = index == chunks.lastIndex
                    )
                ))
            }
        }

        every {
            audioPreprocessor.prepareAudioStream(
                inputPath = any(),
                maxChunkDurationSeconds = any(),
                context = any(),
                enableVad = any(),
                availableRamBytes = any(),
                maxHeapBytes = any())
        } returns flow {
            streamEvents.forEach { emit(it) }
        }

        return chunks
    }

    private suspend fun CoroutineScope.runPipelineRequest(
        taskId: String = "test-pipeline"
    ): Result<String> {
        val audioFile = File(temporaryFolder.root, "audio.wav")
        audioFile.writeBytes(byteArrayOf(1, 2, 3, 4))

        return orchestrator.processRequest(
            taskId = taskId,
            requestType = "audio",
            filePath = audioFile.absolutePath,
            overrides = RequestOverrides(source = null, sourcePackage = null),
            queuePosition = 1,
            queueTotal = 1,
            context = mockk(relaxed = true),
            cacheDir = temporaryFolder.root,
            listener = listener,
            coroutineScope = this
        )
    }

    // ---- Progressive pipeline tests ----

    @Test
    fun `pipeline with progressive ON emits interim results after each chunk`() = runTest {
        stubMultiChunkStream(chunkCount = 3)

        val chunkTexts = listOf("first", "second", "third")
        stubChunkTexts(chunkTexts)

        val result = runPipelineRequest()

        assertTrue("Expected success but got: ${result.exceptionOrNull()}", result.isSuccess)
        assertEquals("first second third", result.getOrNull())

        verify(ordering = io.mockk.Ordering.ORDERED) {
            listener.onInterimResult(
                contentText = "first",
                bigText = "first",
                subText = "Chunk 1/3",
                chunkIndex = 0,
                chunkText = "first",
                totalChunks = 3
            )
            listener.onInterimResult(
                contentText = "second",
                bigText = "second",
                subText = "Chunk 2/3",
                chunkIndex = 1,
                chunkText = "second",
                totalChunks = 3
            )
            listener.onInterimResult(
                contentText = "third",
                bigText = "third",
                subText = "Chunk 3/3",
                chunkIndex = 2,
                chunkText = "third",
                totalChunks = 3
            )
        }
    }

    @Test
    fun `pipeline with progressive ON updates interim result in database`() = runTest {
        stubMultiChunkStream(chunkCount = 2)

        val entity = com.antivocale.app.data.local.LogEntity(
            id = "1", timestamp = 0L, taskId = "test-pipeline",
            type = "AUDIO", status = "PROCESSING", prompt = ""
        )
        coEvery { logDao.getByTaskId("test-pipeline") } returns entity

        stubChunkTexts(listOf("hello", "world"))

        val result = runPipelineRequest()

        assertTrue(result.isSuccess)
        coVerify(atLeast = 1) { transcriptTextStore.landPreview("test-pipeline", any()) }
    }

    @Test
    fun `pipeline with progressive ON skips blank chunks in interim results`() = runTest {
        stubMultiChunkStream(chunkCount = 3)

        // TASK-664: content-keyed, because the blank chunk's ladder adds
        // re-feed calls (answered blank here; overlap feeds are not
        // chunk-sized).
        backend.stubContentKeyedDecodes { size, first ->
            when {
                size == 1000 && first == 1.0f -> Result.success(TranscriptionResult(text = "first"))
                size == 1000 && first == 3.0f -> Result.success(TranscriptionResult(text = "third"))
                else -> Result.success(TranscriptionResult(text = "   "))
            }
        }
        // logSuccess reads the row before its update write (the final
        // processing-context land requires it).
        coEvery { logDao.getByTaskId("test-pipeline") } returns com.antivocale.app.data.local.LogEntity(
            id = "1", timestamp = 0L, taskId = "test-pipeline",
            type = "AUDIO", status = "PROCESSING", prompt = "")

        val result = runPipelineRequest()

        assertTrue(result.isSuccess)
        assertEquals("first third", result.getOrNull())

        verify(exactly = 1) {
            listener.onInterimResult(
                contentText = "first",
                bigText = "first",
                subText = "Chunk 1/3",
                chunkIndex = 0,
                chunkText = "first",
                totalChunks = 3
            )
        }
        verify(exactly = 1) {
            listener.onInterimResult(
                contentText = "third",
                bigText = "third",
                subText = "Chunk 3/3",
                chunkIndex = 2,
                chunkText = "third",
                totalChunks = 3
            )
        }
        // TASK-622: the blank chunk is counted on the persisted row (the
        // source-side wiring the converter tests cannot see).
        coVerify(atLeast = 1) { logDao.updateRunTerminal(any(), match { e ->
            val pc = com.antivocale.app.data.local.ProcessingContextConverter.fromJson(e.processingContext)
            pc?.blankChunks == 1 && pc.totalChunks == 3
        }) }
    }

    @Test
    fun `pipeline with progressive ON handles chunk failures gracefully`() = runTest {
        stubMultiChunkStream(chunkCount = 3)

        var callIndex = 0
        val failedSampleRef = mutableSetOf<FloatArray>()
        coEvery { backend.transcribeAudio(any(), any(), any()) } answers {
            val samples = firstArg<FloatArray>()
            // Fail if we've seen this exact samples array fail before (retry detection)
            if (failedSampleRef.any { it.contentEquals(samples) }) {
                Result.failure(RuntimeException("Chunk retry failed"))
            } else {
                val idx = callIndex++
                if (idx == 1) {
                    failedSampleRef.add(samples)
                    Result.failure(RuntimeException("Chunk failed"))
                } else {
                    Result.success(TranscriptionResult(text = listOf("first", "second", "third")[idx]))
                }
            }
        }

        val result = runPipelineRequest()

        assertTrue("Expected success with partial results", result.isSuccess)
        assertEquals("first third", result.getOrNull())

        verify(exactly = 1) {
            listener.onInterimResult(
                contentText = "first",
                bigText = "first",
                subText = "Chunk 1/3",
                chunkIndex = 0,
                chunkText = "first",
                totalChunks = 3
            )
        }
        verify(exactly = 1) {
            listener.onInterimResult(
                contentText = "third",
                bigText = "third",
                subText = "Chunk 3/3",
                chunkIndex = 2,
                chunkText = "third",
                totalChunks = 3
            )
        }
    }

    @Test
    fun `pipeline with progressive OFF does not emit interim results`() = runTest {
        every { preferencesManager.progressiveTranscription } returns flowOf(false)
        stubMultiChunkStream(chunkCount = 3)

        stubChunkTexts(listOf("a", "b", "c"))

        val result = runPipelineRequest()

        assertTrue(result.isSuccess)
        assertEquals("a b c", result.getOrNull())
        verify(exactly = 0) { listener.onInterimResult(any(), any(), any()) }
    }

    @Test
    fun `interim accumulation neither duplicates nor drops words at the chunk seam`() = runTest {
        // TASK-673 AC4: the k-th interim write is exactly chunks 1..k joined by
        // one space. The texts repeat their boundary words so a dropped or
        // duplicated join cannot pass the exact-equality check.
        stubMultiChunkStream(chunkCount = 4)
        val chunkTexts = listOf("alpha beta", "beta gamma", "gamma delta", "delta epsilon")
        stubChunkTexts(chunkTexts)

        // The 5s interim Room-write throttle (TASK-340 Fix 2b) would collapse
        // the four fast test chunks into one write; step the injectable clock
        // past the interval on every read so every accumulation is observable.
        var fakeNowMs = 1_000_000L
        orchestrator.throttleClock = { fakeNowMs += 60_000L; fakeNowMs }

        val result = runPipelineRequest()

        assertTrue("Expected success but got: ${result.exceptionOrNull()}", result.isSuccess)
        val interimTexts = mutableListOf<String>()
        coVerify(atLeast = 0) {
            transcriptTextStore.landPreview("test-pipeline", capture(interimTexts))
        }
        assertEquals(
            (1..chunkTexts.size).map { n -> chunkTexts.take(n).joinToString(" ") },
            interimTexts)
    }

    @Test
    fun `pipeline with progressive ON returns correct final combined text`() = runTest {
        stubMultiChunkStream(chunkCount = 4)

        val chunkTexts = listOf("Hello", "world", "from", "pipeline")
        coEvery { logDao.getByTaskId("test-pipeline") } returns com.antivocale.app.data.local.LogEntity(
            id = "1", timestamp = 0L, taskId = "test-pipeline",
            type = "AUDIO", status = "PROCESSING", prompt = "")
        stubChunkTexts(chunkTexts)

        val result = runPipelineRequest()

        assertTrue(result.isSuccess)
        assertEquals("Hello world from pipeline", result.getOrNull())
        verify { listener.onSuccess(eq("test-pipeline"), eq("Hello world from pipeline"), any(), any(), any(), segments = any()) }
        // TASK-512: the row write carries the run's provenance (path, chunk
        // count, cap; the codec itself is unit-tested separately).
        coVerify(atLeast = 1) { logDao.updateRunTerminal(any(), match { e ->
            val pc = com.antivocale.app.data.local.ProcessingContextConverter.fromJson(e.processingContext)
            pc?.decodePath == "pipeline" && pc.totalChunks == 4 && pc.chunkCapSeconds != null &&
                pc.vadRequested != null
        }) }
    }

    // ---- TASK-568: mid-stream failure preserves the transcribed text ----

    /**
     * The stream dies after two decoded chunks (progressive OFF: no interim
     * write ever ran). The catch must persist the accumulated text and the
     * decoded-at-failure seconds before failing, or the ERROR row would show
     * zero output exactly like the v1.5.x reports.
     */
    @Test
    fun `mid-stream failure with progressive OFF persists accumulated text and decoded seconds`() = runTest {
        every { preferencesManager.progressiveTranscription } returns flowOf(false)

        // Header + 2 chunks, then the decode stream itself dies.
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
                    totalDurationSeconds = 300.0,
                    expectedChunkCount = 6)))
            emit(AudioPreprocessor.StreamEvent.Chunk(
                AudioPreprocessor.StreamChunk(
                    samples = FloatArray(1000), sampleRate = 16000, chunkIndex = 0, isLast = false)))
            emit(AudioPreprocessor.StreamEvent.Chunk(
                AudioPreprocessor.StreamChunk(
                    samples = FloatArray(1000), sampleRate = 16000, chunkIndex = 1, isLast = false)))
            throw IllegalStateException("decode died")
        }

        stubChunkTexts(listOf("first", "second"))

        val result = runPipelineRequest()

        assertTrue(result.isFailure)
        // The FINAL unthrottled persist: everything transcribed before death.
        coVerify(exactly = 1) { transcriptTextStore.landFullInterim("test-pipeline", "first second") }
        // 2000 samples at 16 kHz = 0.125 s decoded at the failure point.
        coVerify(exactly = 1) { logDao.updateFailureDecodedMs("test-pipeline", 125L) }
        // TASK-570: the structured diagnostics ride the same failure (the
        // JSON is codec-tested separately; here we pin that it was written
        // with the chunk coverage and durations of this run).
        coVerify(exactly = 1) {
            logDao.updateFailureContext("test-pipeline", match { json ->
                json!!.contains("\"processedChunks\":2") && json.contains("\"decodedSeconds\":0.125")
            })
        }
        // The failure carries the decoded-of-total context for the notification.
        val err = result.exceptionOrNull()
        assertTrue("expected PipelineFailure, got $err",
            err is TranscriptionOrchestrator.PipelineFailure)
        err as TranscriptionOrchestrator.PipelineFailure
        assertEquals(0.125, err.decodedSeconds, 1e-9)
        assertEquals(300.0, err.totalSeconds, 1e-9)
    }

    /**
     * TASK-568: logError must PRESERVE the decoded-at-failure ms the catch
     * wrote (updateFailureDecodedMs) instead of clobbering it with an
     * elapsed value; the failure site passes no duration, so the row keeps
     * whatever the entity already carried.
     */
    @Test
    fun `failure writeback preserves the row's decoded-at-failure duration`() = runTest {
        every { preferencesManager.progressiveTranscription } returns flowOf(false)

        val entity = com.antivocale.app.data.local.LogEntity(
            id = "1", timestamp = 0L, taskId = "test-pipeline",
            type = "AUDIO", status = "PROCESSING", prompt = "",
            durationMs = 125L)
        // TASK-1122: the error close reads the stored duration through the
        // small-column projection (the whole-row read is gone).
        coEvery { logDao.getByTaskId("test-pipeline") } returns entity
        coEvery { logDao.durationMsByTaskId("test-pipeline") } returns 125L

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
                    sampleRate = 16000, totalDurationSeconds = 60.0, expectedChunkCount = 1)))
            emit(AudioPreprocessor.StreamEvent.Chunk(
                AudioPreprocessor.StreamChunk(
                    samples = FloatArray(1000), sampleRate = 16000, chunkIndex = 0, isLast = true)))
            throw IllegalStateException("decode died")
        }
        coEvery { backend.transcribeAudio(any(), any(), any()) } answers {
            Result.success(TranscriptionResult(text = "partial"))
        }

        val result = runPipelineRequest()

        assertTrue(result.isFailure)
        // TASK-1122: the error close is column-scoped (closeAsError +
        // durationMsByTaskId), so the decoded figure is asserted on the
        // fallback read the close consumed, not on a whole-row write.
        val closed = io.mockk.slot<Long>()
        coVerify(atLeast = 1) { logDao.closeAsError(eq("test-pipeline"), any(), capture(closed)) }
        assertEquals("decoded-at-failure ms must survive the error writeback",
            125L, closed.captured)
    }

    /** A failure with NOTHING transcribed must not write an empty result. */
    @Test
    fun `mid-stream failure with no accumulated text writes no interim result`() = runTest {
        every { preferencesManager.progressiveTranscription } returns flowOf(false)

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
                    totalDurationSeconds = 60.0,
                    expectedChunkCount = 2)))
            throw IllegalStateException("decode died before any chunk")
        }

        val result = runPipelineRequest()

        assertTrue(result.isFailure)
        coVerify(exactly = 0) { transcriptTextStore.landPreview(any(), any()) }
        coVerify(exactly = 0) { transcriptTextStore.landFullInterim(any(), any()) }
        coVerify(exactly = 0) { logDao.updateFailureDecodedMs(any(), any()) }
    }

    // ---- TASK-186: early preview on the pipeline's first chunk ----

    /**
     * A stream whose chunk 0 is FULL cap-sized (30s at 16kHz; the cap the
     * whisper stub declares and the memory policy fails open to in tests).
     * Later chunks keep the suite's 1000-sample shape.
     */
    private fun stubPreviewCapableStream(chunkCount: Int = 3): List<FloatArray> {
        val chunks = buildList {
            add(FloatArray(30 * 16_000) { 1.0f })
            repeat(chunkCount - 1) { idx -> add(FloatArray(1000) { (idx + 2).toFloat() }) }
        }
        val streamEvents = buildList {
            add(AudioPreprocessor.StreamEvent.Header(
                AudioPreprocessor.StreamHeader(
                    sampleRate = 16000,
                    totalDurationSeconds = 120.0,
                    expectedChunkCount = chunkCount)))
            chunks.forEachIndexed { index, samples ->
                add(AudioPreprocessor.StreamEvent.Chunk(
                    AudioPreprocessor.StreamChunk(
                        samples = samples,
                        sampleRate = 16000,
                        chunkIndex = index,
                        isLast = index == chunks.lastIndex)))
            }
        }
        every {
            audioPreprocessor.prepareAudioStream(
                inputPath = any(),
                maxChunkDurationSeconds = any(),
                context = any(),
                enableVad = any(),
                availableRamBytes = any(),
                maxHeapBytes = any())
        } returns flow { streamEvents.forEach { emit(it) } }
        return chunks
    }

    /**
     * Content-keyed decode stub for preview runs: the 10s head (160k samples
     * of chunk 0's fill value) answers the rough preview text, every other
     * feed answers by its own content. Also records the feed sizes so the
     * call ORDER is observable.
     */
    private fun stubPreviewDecodes(feedSizes: MutableList<Int>) {
        coEvery { backend.transcribeAudio(any(), any(), any()) } answers {
            val feed = firstArg<FloatArray>()
            feedSizes.add(feed.size)
            val text = when {
                feed.size == 160_000 -> "rough head"
                feed.size == 30 * 16_000 -> "first"
                feed.size == 1000 && feed[0] == 2.0f -> "second"
                else -> "third"
            }
            Result.success(TranscriptionResult(text = text))
        }
    }

    @Test
    fun `early preview ON decodes the head of chunk 0 before the full chunk`() = runTest {
        every { preferencesManager.earlyPreviewEnabled } returns flowOf(true)
        stubPreviewCapableStream(chunkCount = 3)
        coEvery { logDao.getByTaskId("test-pipeline") } returns com.antivocale.app.data.local.LogEntity(
            id = "1", timestamp = 0L, taskId = "test-pipeline",
            type = "AUDIO", status = "PROCESSING", prompt = "")
        val feedSizes = mutableListOf<Int>()
        stubPreviewDecodes(feedSizes)

        val result = runPipelineRequest()

        assertTrue("Expected success but got: ${result.exceptionOrNull()}", result.isSuccess)
        // The head decode precedes the full chunk 0 decode; no other call shape exists.
        assertEquals(listOf(160_000, 30 * 16_000, 1000, 1000), feedSizes)
        // The preview surfaced, and BEFORE the real chunk 0's interim (the
        // chunk-nav path only ever starts at the real chunk's onInterimResult).
        verify(ordering = io.mockk.Ordering.ORDERED) {
            listener.onPreviewResult("rough head")
            listener.onInterimResult(
                contentText = "first",
                bigText = "first",
                subText = "Chunk 1/3",
                chunkIndex = 0,
                chunkText = "first",
                totalChunks = 3)
        }
        verify(exactly = 1) { listener.onPreviewResult("rough head") }
        // The preview text landed on the replaceable interim row exactly once.
        coVerify(exactly = 1) { transcriptTextStore.landPreview("test-pipeline", "rough head") }
        // The final text and the final row carry ONLY the real chunk texts.
        assertEquals("first second third", result.getOrNull())
        coVerify(atLeast = 1) { logDao.updateRunTerminal(any(), match { e -> e.result == "first second third" }) }
    }

    @Test
    fun `early preview OFF keeps the identity call shape and never previews`() = runTest {
        // The base fixture already stubs the flag false; make that explicit.
        every { preferencesManager.earlyPreviewEnabled } returns flowOf(false)
        stubPreviewCapableStream(chunkCount = 3)
        val feedSizes = mutableListOf<Int>()
        stubPreviewDecodes(feedSizes)

        val result = runPipelineRequest()

        assertTrue(result.isSuccess)
        // Exactly one decode per chunk; no head call ever fired.
        assertEquals(listOf(30 * 16_000, 1000, 1000), feedSizes)
        verify(exactly = 0) { listener.onPreviewResult(any()) }
        assertEquals("first second third", result.getOrNull())
    }

    @Test
    fun `early preview ON with a non-cap first chunk never previews`() = runTest {
        every { preferencesManager.earlyPreviewEnabled } returns flowOf(true)
        stubMultiChunkStream(chunkCount = 3)
        val feedSizes = mutableListOf<Int>()
        stubPreviewDecodes(feedSizes)

        val result = runPipelineRequest()

        assertTrue(result.isSuccess)
        // The suite's 1000-sample chunks are far below the 30s cap: the
        // policy must not fire, so the identity call shape holds.
        assertEquals(listOf(1000, 1000, 1000), feedSizes)
        verify(exactly = 0) { listener.onPreviewResult(any()) }
    }
}
