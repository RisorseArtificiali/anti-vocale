package com.antivocale.app.transcription

import android.content.Context
import com.antivocale.app.R
import com.antivocale.app.audio.AudioPreprocessor
import com.antivocale.app.audio.AudioPreprocessor.PreprocessingError
import com.antivocale.app.data.TranscriptionCalibrator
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

@OptIn(ExperimentalCoroutinesApi::class)
class TranscriptionOrchestratorAudioTest : TranscriptionOrchestratorTestBase() {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var backend: TranscriptionBackend

    override fun baseSetUp() {
        super.baseSetUp()
        backend = stubWhisperBackend()
        stubDefaultWhisperPreferences()
    }

    // ---- Helper ----

    private fun singleChunkResult(audioSamples: FloatArray = FloatArray(3) { it.toFloat() }) =
        AudioPreprocessor.PreprocessingResult(
            chunks = listOf(audioSamples),
            sampleRate = 16000,
            totalDurationSeconds = 5.0,
            chunkCount = 1
        )

    private fun stubSingleChunkStream(audioSamples: FloatArray = FloatArray(3) { it.toFloat() }) {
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
                    samples = audioSamples,
                    sampleRate = 16000,
                    chunkIndex = 0,
                    isLast = true
                )
            ))
        }
    }

    private suspend fun CoroutineScope.callProcessRequest(
        taskId: String = "test-1",
        filePath: String? = null,
        prompt: String = "",
        source: String? = null,
        sourcePackage: String? = null
    ): Result<String> {
        val file = filePath ?: temporaryFolder.newFile("audio.ogg").absolutePath
        return orchestrator.processRequest(
            taskId = taskId,
            requestType = "audio",
            filePath = file,
            overrides = RequestOverrides(
                prompt = prompt,
                source = source,
                sourcePackage = sourcePackage,
            ),
            queuePosition = 1,
            queueTotal = 1,
            context = mockk(relaxed = true),
            cacheDir = temporaryFolder.root,
            listener = listener,
            coroutineScope = this@callProcessRequest
        )
    }

    // ---- Tests ----

    @Test
    fun `single chunk success - returns trimmed transcription`() = runTest {
        val audioFile = temporaryFolder.newFile("audio.ogg")
        every {
            audioPreprocessor.prepareAudioForMediaPipe(
                inputPath = audioFile.absolutePath,
                cacheDir = any(),
                maxChunkDurationSeconds = any(),
                context = any(),
                enableVad = any(),
                vadNumThreads = any(),
                vadProvider = any(),
                availableRamBytes = any(),
                maxHeapBytes = any())
        } returns singleChunkResult()
        stubSingleChunkStream()

        coEvery { backend.transcribeAudio(any(), any(), any()) } returns Result.success(TranscriptionResult(text = "  Hello world  "))
        coEvery { logDao.getByTaskId("test-1") } returns com.antivocale.app.data.local.LogEntity(
            id = "1", timestamp = 0L, taskId = "test-1",
            type = "AUDIO", status = "PROCESSING", prompt = "")

        val result = callProcessRequest(filePath = audioFile.absolutePath)

        assertTrue(result.isSuccess)
        assertEquals("Hello world", result.getOrNull())
        verify {
            listener.onSuccess(eq("test-1"), eq("Hello world"), eq(false), isNull(), any(), segments = any())
        }
        // TASK-512: with VAD off this request routes through the pipeline
        // (single chunk); the row carries the run's provenance either way.
        coVerify(atLeast = 1) { logDao.updateRunTerminal(any(), match { e ->
            val pc = com.antivocale.app.data.local.ProcessingContextConverter.fromJson(e.processingContext)
            pc?.decodePath == "pipeline" && pc.totalChunks == 1 && pc.chunkCapSeconds != null
        }) }
    }

    @Test
    fun `single chunk with blank transcription - returns failure`() = runTest {
        val audioFile = temporaryFolder.newFile("audio.ogg")
        every {
            audioPreprocessor.prepareAudioForMediaPipe(
                inputPath = audioFile.absolutePath,
                cacheDir = any(),
                maxChunkDurationSeconds = any(),
                context = any(),
                enableVad = any(),
                vadNumThreads = any(),
                vadProvider = any(),
                availableRamBytes = any(),
                maxHeapBytes = any())
        } returns singleChunkResult()
        stubSingleChunkStream()

        coEvery { backend.transcribeAudio(any(), any(), any()) } returns Result.success(TranscriptionResult(text = "   "))

        val result = callProcessRequest(filePath = audioFile.absolutePath)

        assertTrue(result.isFailure)
        val error = result.exceptionOrNull()
        assertTrue(
            "Expected NoTranscriptionProduced but got: ${error?.javaClass?.simpleName}: ${error?.message}",
            error is TranscriptionException.NoTranscriptionProduced
        )
        assertEquals("No transcription produced", error?.message)
        verify {
            listener.onError(eq("test-1"), eq("INFERENCE_ERROR"), any(), eq(false), eq(false), any())
        }
    }

    @Test
    fun `blank pipeline decode of digital silence sends the no-speech title`() = runTest {
        stubSingleChunkStream(FloatArray(3))
        coEvery { backend.transcribeAudio(any(), any(), any()) } returns
            Result.success(TranscriptionResult(text = ""))

        val result = callProcessRequest()

        val error = result.exceptionOrNull() as? TranscriptionException.NoTranscriptionProduced
        assertEquals(true, error?.noSpeech)
        verify {
            listener.onError(
                eq("test-1"), eq("INFERENCE_ERROR"), any(), eq(false), eq(false), any(),
                noSpeech = eq(true)
            )
        }
    }

    @Test
    fun `blank pipeline decode of low-noise audio sends the no-speech title when probe finds no speech`() = runTest {
        val samples = floatArrayOf(0.01f, -0.01f, 0.02f)
        stubSingleChunkStream(samples)
        every { audioPreprocessor.containsSpeech(any(), eq(samples), eq(4), any()) } returns false
        coEvery { backend.transcribeAudio(any(), any(), any()) } returns
            Result.success(TranscriptionResult(text = ""))

        assertBlankDecodeTitle(callProcessRequest(), R.string.no_speech_detected_title)
        verify(exactly = 1) { audioPreprocessor.containsSpeech(any(), eq(samples), eq(4), any()) }
    }

    @Test
    fun `blank pipeline decode of audio the probe hears speech in sends the generic title`() = runTest {
        val samples = floatArrayOf(0.01f, -0.01f, 0.02f)
        stubSingleChunkStream(samples)
        every { audioPreprocessor.containsSpeech(any(), eq(samples), eq(4), any()) } returns true
        coEvery { backend.transcribeAudio(any(), any(), any()) } returns
            Result.success(TranscriptionResult(text = ""))

        assertBlankDecodeTitle(callProcessRequest(), R.string.transcription_failed)
        verify(exactly = 1) { audioPreprocessor.containsSpeech(any(), eq(samples), eq(4), any()) }
    }

    @Test
    fun `blank whole-file decode uses the no-speech result from preprocessing VAD`() = runTest {
        every { preferencesManager.vadEnabled } returns flowOf(true)
        stubPreprocessing(listOf(floatArrayOf(0.01f)), vadFoundNoSpeech = true)
        coEvery { backend.transcribeAudioStreaming(any(), any(), any(), any()) } returns
            Result.success(TranscriptionResult(text = ""))

        assertBlankDecodeTitle(callProcessRequest(), R.string.no_speech_detected_title)
        verify(exactly = 0) { audioPreprocessor.containsSpeech(any(), any(), any(), any()) }
    }

    @Test
    fun `blank parallel decode uses the no-speech result from preprocessing VAD`() = runTest {
        every { preferencesManager.vadEnabled } returns flowOf(true)
        stubPreprocessing(
            listOf(floatArrayOf(0.01f), floatArrayOf(-0.01f)),
            vadFoundNoSpeech = true,
        )
        coEvery { backend.transcribeAudio(any(), any(), any()) } returns
            Result.success(TranscriptionResult(text = ""))

        assertBlankDecodeTitle(callProcessRequest(), R.string.no_speech_detected_title)
        verify(exactly = 0) { audioPreprocessor.containsSpeech(any(), any(), any(), any()) }
    }

    @Test
    fun `blank whole-file decode with VAD off sends no-speech title when probe finds no speech`() = runTest {
        every { backend.maxChunkDurationSeconds } returns null
        val samples = floatArrayOf(0.01f, -0.01f)
        stubPreprocessing(listOf(samples))
        every { audioPreprocessor.containsSpeech(any(), eq(samples), eq(4), any()) } returns false
        coEvery { backend.transcribeAudioStreaming(any(), any(), any(), any()) } returns
            Result.success(TranscriptionResult(text = ""))

        assertBlankDecodeTitle(callProcessRequest(), R.string.no_speech_detected_title)
        verify(exactly = 1) { audioPreprocessor.containsSpeech(any(), eq(samples), eq(4), any()) }
    }

    @Test
    fun `blank whole-file failure with VAD off sends generic title when probe finds speech`() = runTest {
        every { backend.maxChunkDurationSeconds } returns null
        val samples = floatArrayOf(0.01f, -0.01f)
        stubPreprocessing(listOf(samples))
        every { audioPreprocessor.containsSpeech(any(), eq(samples), eq(4), any()) } returns true
        coEvery { backend.transcribeAudioStreaming(any(), any(), any(), any()) } returns
            Result.failure(TranscriptionException.NoTranscriptionProduced())

        assertBlankDecodeTitle(callProcessRequest(), R.string.transcription_failed)
        verify(exactly = 1) { audioPreprocessor.containsSpeech(any(), eq(samples), eq(4), any()) }
    }

    private fun assertBlankDecodeTitle(result: Result<String>, expectedTitle: Int) {
        val error = result.exceptionOrNull() as? TranscriptionException.NoTranscriptionProduced
        assertEquals(expectedTitle == R.string.no_speech_detected_title, error?.noSpeech)
        verify {
            listener.onError(
                eq("test-1"), eq("INFERENCE_ERROR"), any(), eq(false), eq(false), any(),
                noSpeech = eq(expectedTitle == R.string.no_speech_detected_title)
            )
        }
    }

    @Test
    fun `single chunk with custom prompt - passes prompt to backend`() = runTest {
        val audioFile = temporaryFolder.newFile("audio.ogg")
        every {
            audioPreprocessor.prepareAudioForMediaPipe(
                inputPath = audioFile.absolutePath,
                cacheDir = any(),
                maxChunkDurationSeconds = any(),
                context = any(),
                enableVad = any(),
                vadNumThreads = any(),
                vadProvider = any(),
                availableRamBytes = any(),
                maxHeapBytes = any())
        } returns singleChunkResult()
        stubSingleChunkStream()

        coEvery { backend.transcribeAudio(any(), any(), any()) } returns Result.success(TranscriptionResult(text = "Transcribed text"))

        val result = callProcessRequest(
            filePath = audioFile.absolutePath,
            prompt = "Translate to Italian"
        )

        assertTrue(result.isSuccess)
        coVerify { backend.transcribeAudio(any(), any(), eq("Translate to Italian")) }
    }

    @Test
    fun `single chunk falls back to default prompt from preferences`() = runTest {
        val audioFile = temporaryFolder.newFile("audio.ogg")
        every { preferencesManager.defaultPrompt } returns flowOf("Custom prompt")

        every {
            audioPreprocessor.prepareAudioForMediaPipe(
                inputPath = audioFile.absolutePath,
                cacheDir = any(),
                maxChunkDurationSeconds = any(),
                context = any(),
                enableVad = any(),
                vadNumThreads = any(),
                vadProvider = any(),
                availableRamBytes = any(),
                maxHeapBytes = any())
        } returns singleChunkResult()
        stubSingleChunkStream()

        coEvery { backend.transcribeAudio(any(), any(), any()) } returns Result.success(TranscriptionResult(text = "Transcribed text"))

        val result = callProcessRequest(
            filePath = audioFile.absolutePath,
            prompt = ""
        )

        assertTrue(result.isSuccess)
        coVerify { backend.transcribeAudio(any(), any(), eq("Custom prompt")) }
    }

    @Test
    fun `single chunk with PreprocessingError FileNotFound - returns failure`() = runTest {
        val audioFile = temporaryFolder.newFile("audio.ogg")
        every {
            audioPreprocessor.prepareAudioForMediaPipe(
                inputPath = audioFile.absolutePath,
                cacheDir = any(),
                maxChunkDurationSeconds = any(),
                context = any(),
                enableVad = any(),
                vadNumThreads = any(),
                vadProvider = any(),
                availableRamBytes = any(),
                maxHeapBytes = any())
        } throws PreprocessingError.FileNotFound
        every {
            audioPreprocessor.prepareAudioStream(
                inputPath = any(),
                maxChunkDurationSeconds = any(),
                context = any(),
                enableVad = any(),
                availableRamBytes = any(),
                maxHeapBytes = any())
        } throws PreprocessingError.FileNotFound

        val result = callProcessRequest(filePath = audioFile.absolutePath)

        assertTrue(result.isFailure)
        // TASK-568: streaming failures are wrapped in PipelineFailure so the
        // notification can carry decoded-of-total; the typed cause survives.
        val wrapped = result.exceptionOrNull()
        assertTrue(wrapped is TranscriptionOrchestrator.PipelineFailure)
        assertTrue((wrapped as TranscriptionOrchestrator.PipelineFailure).cause is PreprocessingError.FileNotFound)
        verify {
            // TASK-785: a PreprocessingError cause is decode-family, the
            // flag the Open Transcribe bridge maps to DECODE_FAILED.
            listener.onError(eq("test-1"), eq("INFERENCE_ERROR"), any(), eq(false), eq(false), any(), any(), eq(true))
        }
    }

    @Test
    fun `single chunk with generic preprocessing error - returns failure`() = runTest {
        val audioFile = temporaryFolder.newFile("audio.ogg")
        every {
            audioPreprocessor.prepareAudioForMediaPipe(
                inputPath = audioFile.absolutePath,
                cacheDir = any(),
                maxChunkDurationSeconds = any(),
                context = any(),
                enableVad = any(),
                vadNumThreads = any(),
                vadProvider = any(),
                availableRamBytes = any(),
                maxHeapBytes = any())
        } throws RuntimeException("Codec exploded")
        every {
            audioPreprocessor.prepareAudioStream(
                inputPath = any(),
                maxChunkDurationSeconds = any(),
                context = any(),
                enableVad = any(),
                availableRamBytes = any(),
                maxHeapBytes = any())
        } throws RuntimeException("Codec exploded")

        val result = callProcessRequest(filePath = audioFile.absolutePath)

        assertTrue(result.isFailure)
        val error = result.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertTrue(error?.message?.contains("Pipeline failed") == true)
        verify {
            listener.onError(eq("test-1"), eq("INFERENCE_ERROR"), any(), eq(false), eq(false), any())
        }
    }

    @Test
    fun `null file path - returns failure with IllegalArgumentException`() = runTest {
        val result = orchestrator.processRequest(
            taskId = "test-1",
            requestType = "audio",
            filePath = null,
            overrides = RequestOverrides(source = null, sourcePackage = null),
            queuePosition = 1,
            queueTotal = 1,
            context = mockk(relaxed = true),
            cacheDir = temporaryFolder.root,
            listener = listener,
            coroutineScope = this
        )

        assertTrue(result.isFailure)
        val error = result.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertEquals("No file path provided", error?.message)
        verify {
            listener.onError(eq("test-1"), eq("INFERENCE_ERROR"), any(), eq(false), eq(false), any())
        }
    }

    @Test
    fun `file does not exist - returns failure with FileNotFound`() = runTest {
        every {
            audioPreprocessor.prepareAudioForMediaPipe(
                inputPath = "/nonexistent/path/audio.ogg",
                cacheDir = any(),
                maxChunkDurationSeconds = any(),
                context = any(),
                enableVad = any(),
                vadNumThreads = any(),
                vadProvider = any(),
                availableRamBytes = any(),
                maxHeapBytes = any())
        } throws PreprocessingError.FileNotFound
        every {
            audioPreprocessor.prepareAudioStream(
                inputPath = any(),
                maxChunkDurationSeconds = any(),
                context = any(),
                enableVad = any(),
                availableRamBytes = any(),
                maxHeapBytes = any())
        } throws PreprocessingError.FileNotFound

        val result = callProcessRequest(filePath = "/nonexistent/path/audio.ogg")

        assertTrue(result.isFailure)
        val error = result.exceptionOrNull()
        // TASK-568: wrapped (see the single-chunk test above); cause preserved.
        assertTrue(error is TranscriptionOrchestrator.PipelineFailure)
        assertTrue((error as TranscriptionOrchestrator.PipelineFailure).cause is PreprocessingError.FileNotFound)
        verify {
            // TASK-785: decode-family (see the single-chunk test above).
            listener.onError(eq("test-1"), eq("INFERENCE_ERROR"), any(), eq(false), eq(false), any(), any(), eq(true))
        }
    }

    @Test
    fun `backend does not support audio - returns failure`() = runTest {
        every { backend.isAudioSupported() } returns false

        val audioFile = temporaryFolder.newFile("audio.ogg")
        val result = callProcessRequest(filePath = audioFile.absolutePath)

        assertTrue(result.isFailure)
        val error = result.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertTrue(error?.message?.contains("does not support audio transcription") == true)
        verify {
            listener.onError(eq("test-1"), eq("INFERENCE_ERROR"), any(), eq(false), eq(false), any())
        }
    }
}
