package com.antivocale.app.transcription

import com.antivocale.app.audio.AudioPreprocessor
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * TASK-873: the orchestrator-side pins of the native-label seam fusion. The
 * pipeline arm gates the pass on the RUN backend's emitsNativeSpeakerLabels:
 * a VibeVoice-class producer's per-chunk "Speaker 1" restarts fuse into one
 * global numbering on the delivered row, and a Gemma-class (non-emitting)
 * backend's speaker-like text passes through byte-identical even at the same
 * seams. The rule itself is pinned in NativeSpeakerLabelSeamFuserTest.
 */
class TranscriptionOrchestratorNativeLabelSeamTest : TranscriptionOrchestratorTestBase() {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var backend: TranscriptionBackend
    private val chunkTexts = ArrayDeque<String>()
    private var deliveredCues: List<TimedSegment> = emptyList()

    override fun baseSetUp() {
        super.baseSetUp()
        backend = stubWhisperBackend()
        stubDefaultWhisperPreferences()
        every { preferencesManager.speakerLabelsEnabled } returns flowOf(false)
        every { backend.emitsNativeSpeakerLabels } returns false
        coEvery { backend.transcribeAudio(any(), any(), any()) } answers {
            Result.success(TranscriptionResult(text = chunkTexts.removeFirst()))
        }
        every {
            listener.onSuccess(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } answers {
            @Suppress("UNCHECKED_CAST")
            deliveredCues = args[10] as List<TimedSegment>
        }
    }

    /** A two-chunk streaming run: one restart seam between the chunks. */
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
                    sampleRate = 16000, totalDurationSeconds = 1.0, expectedChunkCount = 2)))
            listOf(FloatArray(16000), FloatArray(16000)).forEachIndexed { index, samples ->
                emit(AudioPreprocessor.StreamEvent.Chunk(
                    AudioPreprocessor.StreamChunk(
                        samples = samples, sampleRate = 16000,
                        chunkIndex = index, isLast = index == 1)))
            }
        }
    }

    private fun stubChunks(first: String, second: String) {
        chunkTexts.clear()
        chunkTexts.addLast(first)
        chunkTexts.addLast(second)
    }

    private suspend fun CoroutineScope.run(): Result<String> {
        val audioFile = temporaryFolder.newFile("audio.ogg")
        return orchestrator.processRequest(
            taskId = "seam-fusion", requestType = "audio",
            filePath = audioFile.absolutePath,
            overrides = RequestOverrides(source = null, sourcePackage = null),
            queuePosition = 1, queueTotal = 1,
            context = mockk<android.content.Context>(relaxed = true),
            cacheDir = temporaryFolder.root,
            listener = listener,
            coroutineScope = this,
        )
    }

    @Test
    fun `a native-label run fuses the per-chunk restarts at the seam`() = runTest {
        every { backend.emitsNativeSpeakerLabels } returns true
        stubChunks("Speaker 1: a\nSpeaker 2: b", "Speaker 1: c\nSpeaker 2: d")
        stubTwoChunkStream()

        val result = run()

        assertTrue("run failed: ${result.exceptionOrNull()}", result.isSuccess)
        assertEquals("Speaker 1: a\nSpeaker 2: b Speaker 3: c\nSpeaker 4: d", result.getOrNull())
    }

    @Test
    fun `a non-emitting backend's speaker-like text passes through untouched`() = runTest {
        // The gate pin: the same seam shape on a Gemma-class backend (the
        // flag false) must reach the row byte-identical, restarts included.
        stubChunks("Speaker 1: a\nSpeaker 2: b", "Speaker 1: c\nSpeaker 2: d")
        stubTwoChunkStream()

        val result = run()

        assertTrue("run failed: ${result.exceptionOrNull()}", result.isSuccess)
        assertEquals(
            "Speaker 1: a\nSpeaker 2: b Speaker 1: c\nSpeaker 2: d", result.getOrNull())
    }

    @Test
    fun `the fused row's cue texts carry the same global numbers`() = runTest {
        // The agreement pin: the delivered text and the cues are one fused
        // form, not two (the cues are one per chunk on this token-less
        // producer class).
        every { backend.emitsNativeSpeakerLabels } returns true
        stubChunks("Speaker 1: a\nSpeaker 2: b", "Speaker 1: c\nSpeaker 2: d")
        stubTwoChunkStream()

        val result = run()

        assertTrue("run failed: ${result.exceptionOrNull()}", result.isSuccess)
        assertEquals(
            listOf("Speaker 1: a\nSpeaker 2: b", "Speaker 3: c\nSpeaker 4: d"),
            deliveredCues.map { it.text })
    }
}
