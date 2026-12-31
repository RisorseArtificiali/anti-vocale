package com.antivocale.app.transcription

import android.content.Context
import com.antivocale.app.audio.AudioPreprocessor
import com.antivocale.app.testing.mockStrContext
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * TASK-1409 A2 (review): the per-file language contract on the multi-group
 * VAD arms. The TinyASR VAD run segments a clip into ~28s groups, and every
 * group used to re-run the per-call language policy:
 *
 *  - a pin the pack does not cover (or a confident out-of-pack verdict)
 *    failed EVERY group and the typed verdict drowned in the arms' generic
 *    aggregates ("All N segments failed");
 *  - a noise-only group failed with the language-suspect error instead of
 *    counting as a blank group (partial row, a full parallel retry);
 *  - groups of the same file could decode under different languages.
 *
 * The contract: the backend decides ONCE per file (the gate's [decide],
 * on the first group), the decision is threaded to every group decode, and
 * with a decided language an empty group is a blank group like any other
 * engine's. All-blank then answers the same typed verdict as the
 * single-piece path; a proven-silent clip answers the no-speech message.
 */
class TranscriptionOrchestratorFileLanguageGateTest : TranscriptionOrchestratorTestBase() {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var backend: TranscriptionBackend
    private lateinit var gate: RecordingGate

    /** The gate's recorded group decodes: first sample -> decided language. */
    private class RecordingGate : TranscriptionBackend.FileLanguageGate {
        data class GroupCall(val firstSample: Float, val decided: String)

        val groups = CopyOnWriteArrayList<GroupCall>()
        val decideInputSizes = CopyOnWriteArrayList<Int>()
        var decideCalls = 0
        var decideAnswer: Result<String> = Result.success("it")
        /** A3: a FIFO of answers; polled first, falling back to [decideAnswer]. */
        var decideAnswers: ArrayDeque<Result<String>>? = null
        var answer: (firstSample: Float, decided: String) -> Result<TranscriptionResult> =
            { _, _ -> Result.success(TranscriptionResult(text = "")) }

        override suspend fun decide(samples: FloatArray, sampleRate: Int): Result<String> {
            decideCalls++
            decideInputSizes += samples.size
            val queued = decideAnswers?.removeFirstOrNull()
            return queued ?: decideAnswer
        }

        override suspend fun transcribeGroup(
            samples: FloatArray,
            sampleRate: Int,
            prompt: String,
            decidedLanguage: String,
        ): Result<TranscriptionResult> {
            groups += GroupCall(samples[0], decidedLanguage)
            return answer(samples[0], decidedLanguage)
        }
    }

    override fun baseSetUp() {
        super.baseSetUp()
        backend = stubStreamingBackend("whisper", "Whisper")
        gate = RecordingGate()
        every { backend.fileLanguageGate } returns gate
        every { preferencesManager.transcriptionBackend } returns flowOf("whisper")
        every { preferencesManager.vadEnabled } returns flowOf(true)
        every { preferencesManager.threadCount } returns flowOf(4)
        every { preferencesManager.defaultPrompt } returns flowOf("")
        every { preferencesManager.keepAliveTimeout } returns flowOf(5)
        every { preferencesManager.sherpaModelPath("whisper") } returns flowOf("/models/whisper")
        every { preferencesManager.inferenceProvider } returns flowOf("auto")
        every { audioPreprocessor.getAudioDuration(any()) } returns 90.0
        coEvery { transcriptionCalibrator.getEstimate(any(), any()) } returns null
    }

    /** The per-call policy stub (what the pre-gate code actually called). */
    private fun stubPerCallDecodes(
        answer: (firstSample: Float) -> Result<TranscriptionResult>,
    ) {
        coEvery { backend.transcribeAudio(any(), any(), any()) } answers {
            answer(firstArg<FloatArray>()[0])
        }
        coEvery { backend.transcribeAudioStreaming(any(), any(), any(), any()) } answers {
            answer(firstArg<FloatArray>()[0])
        }
    }

    private fun stubVadSegments(
        chunkValues: List<Float>,
        vadFoundNoSpeech: Boolean = false,
    ): List<FloatArray> {
        val chunks = chunkValues.map { v -> FloatArray(1000) { v } }
        stubPreprocessing(
            chunks = chunks,
            totalDurationSeconds = 90.0,
            isVadSegmented = true,
            vadFoundNoSpeech = vadFoundNoSpeech,
        )
        return chunks
    }

    private suspend fun CoroutineScope.runAudio(): Result<String> {
        val audioFile = File(temporaryFolder.root, "audio.wav")
        audioFile.writeBytes(byteArrayOf(1, 2, 3, 4))
        val context = mockStrContext(temporaryFolder.newFolder())
        return orchestrator.processRequest(
            taskId = "test-gate",
            requestType = "audio",
            filePath = audioFile.absolutePath,
            overrides = RequestOverrides(source = null, sourcePackage = null),
            queuePosition = 1,
            queueTotal = 1,
            context = context,
            cacheDir = temporaryFolder.root,
            listener = listener,
            coroutineScope = this,
        )
    }

    private fun progressiveScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // ---- The progressive (sequential VAD-segmented) path ----

    @Test
    fun `progressive - the file language is decided once and threaded to every group`() = runTest {
        every { preferencesManager.progressiveTranscription } returns flowOf(true)
        // The blank group would enter the empty-chunk ladder (two extra gate
        // rungs); the ladder is its own tested machinery, so this test keeps
        // the rung noise out and asserts the group count exactly.
        orchestrator.emptyChunkRecoveryEnabled = false
        stubVadSegments(listOf(1f, 2f, 3f))
        stubPerCallDecodes { first ->
            if (first == 2f) {
                Result.failure(TranscriptionException.EmptyTranscriptLanguageSuspect())
            } else {
                Result.success(TranscriptionResult(text = "ciao", detectedLanguage = "it"))
            }
        }
        gate.answer = { first, _ ->
            if (first == 2f) Result.success(TranscriptionResult(text = ""))
            else Result.success(TranscriptionResult(text = "ciao", detectedLanguage = "it"))
        }

        val scope = progressiveScope()
        try {
            val result = scope.runAudio()

            assertTrue("expected success, got ${result.exceptionOrNull()}", result.isSuccess)
            assertEquals(1, gate.decideCalls)
            assertEquals(
                "every group decoded under the file's decided language",
                listOf("it", "it", "it"),
                gate.groups.map { it.decided })
            assertEquals("ciao ciao", result.getOrNull())
            // The noise-only group is a blank group through the gate: the
            // per-call decode (whose empty decode is the suspect FAILURE)
            // never ran.
            coVerify(exactly = 0) { backend.transcribeAudio(any(), any(), any()) }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `progressive - a pin the pack does not cover fails the whole run typed`() = runTest {
        every { preferencesManager.progressiveTranscription } returns flowOf(true)
        stubVadSegments(listOf(1f, 2f, 3f))
        stubPerCallDecodes {
            Result.failure(TranscriptionException.LanguageNotAvailable("de", listOf("en", "es", "it", "pt")))
        }
        gate.decideAnswer = Result.failure(
            TranscriptionException.LanguageNotAvailable("de", listOf("en", "es", "it", "pt")))

        val scope = progressiveScope()
        try {
            val result = scope.runAudio()

            val error = result.exceptionOrNull()
            assertTrue("typed refusal, got $error",
                error is TranscriptionException.LanguageNotAvailable)
            assertEquals("no group decoded", 0, gate.groups.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `progressive - every group blank answers the check-language typed verdict`() = runTest {
        every { preferencesManager.progressiveTranscription } returns flowOf(true)
        stubVadSegments(listOf(1f, 2f, 3f))
        stubPerCallDecodes {
            Result.failure(TranscriptionException.EmptyTranscriptLanguageSuspect())
        }
        // The decided-language groups decode empty: blanks, and the run's
        // aggregate is the single-piece typed verdict.
        gate.answer = { _, _ -> Result.success(TranscriptionResult(text = "")) }

        val scope = progressiveScope()
        try {
            val result = scope.runAudio()

            val error = result.exceptionOrNull()
            assertTrue("typed check-language verdict, got $error",
                error is TranscriptionException.EmptyTranscriptLanguageSuspect)
        } finally {
            scope.cancel()
        }
    }

    // ---- B1: the streaming pipeline arm (the A2-deferred gate) ----

    /** The pipeline fixture: VAD off engages the streaming pipeline. */
    private fun stubPipelineStream() {
        every { preferencesManager.vadEnabled } returns flowOf(false)
        // The pipeline reads the toggle before its first chunk; an unstubbed
        // relaxed Flow explodes on first() (the modelPath trap).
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
    fun `pipeline - the file language is decided once and threaded to every chunk`() = runTest {
        orchestrator.emptyChunkRecoveryEnabled = false
        stubPipelineStream()
        stubPerCallDecodes { Result.success(TranscriptionResult(text = "ciao", detectedLanguage = "it")) }
        gate.decideAnswer = Result.success("it")
        gate.answer = { _, _ -> Result.success(TranscriptionResult(text = "ciao")) }

        val scope = progressiveScope()
        try {
            val result = scope.runAudio()

            assertTrue("expected success, got ${result.exceptionOrNull()}", result.isSuccess)
            assertEquals("the decision ran once at the first chunk", 1, gate.decideCalls)
            assertEquals("every chunk decoded under the file's decided language",
                listOf("it", "it"), gate.groups.map { it.decided })
            // The per-call policy (whose decode would not be gate-routed) never ran.
            coVerify(exactly = 0) { backend.transcribeAudio(any(), any(), any()) }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `pipeline - a typed refusal is the terminal verdict for the stint`() = runTest {
        stubPipelineStream()
        stubPerCallDecodes {
            Result.failure(TranscriptionException.LanguageNotAvailable("de", listOf("en", "es", "it", "pt")))
        }
        gate.decideAnswer = Result.failure(
            TranscriptionException.LanguageNotAvailable("de", listOf("en", "es", "it", "pt")))

        val scope = progressiveScope()
        try {
            val result = scope.runAudio()

            val error = result.exceptionOrNull()
            assertTrue("typed refusal, got $error",
                error is TranscriptionException.LanguageNotAvailable)
            assertEquals("no chunk decoded", 0, gate.groups.size)
        } finally {
            scope.cancel()
        }
    }

    // ---- A3 point 1: the decision probe is the file's speech, not group one ----

    @Test
    fun `progressive - the decision probe is the concatenated speech from the start, not the first group`() = runTest {
        every { preferencesManager.progressiveTranscription } returns flowOf(true)
        stubVadSegments(listOf(1f, 2f, 3f))
        stubPerCallDecodes { Result.success(TranscriptionResult(text = "")) }
        gate.answer = { _, _ ->
            Result.success(TranscriptionResult(text = "ciao", detectedLanguage = "it"))
        }

        val scope = progressiveScope()
        try {
            val result = scope.runAudio()

            assertTrue("expected success, got ${result.exceptionOrNull()}", result.isSuccess)
            assertEquals(1, gate.decideCalls)
            // Three 1000-sample groups at 16 kHz sit far under the 60 s probe
            // ceiling, so the decision hears ALL of them concatenated, not the
            // one-second first group a short noise head would leave it.
            assertEquals("the decision heard the whole head of the file",
                3000, gate.decideInputSizes.first())
        } finally {
            scope.cancel()
        }
    }

    // ---- A3 point 2: the NotInitialized heal on the decision ----

    @Test
    fun `progressive - an engine unloaded during preprocessing is re-ensured and the decision retried`() = runTest {
        every { preferencesManager.progressiveTranscription } returns flowOf(true)
        stubVadSegments(listOf(1f, 2f))
        stubPerCallDecodes { Result.success(TranscriptionResult(text = "")) }
        gate.decideAnswers = ArrayDeque(listOf(
            Result.failure(TranscriptionException.NotInitialized()),
            Result.success("it")))
        gate.answer = { _, _ ->
            Result.success(TranscriptionResult(text = "ciao", detectedLanguage = "it"))
        }

        val scope = progressiveScope()
        try {
            val result = scope.runAudio()

            assertTrue("expected the healed run to succeed, got ${result.exceptionOrNull()}",
                result.isSuccess)
            assertEquals(2, gate.decideCalls)
            assertEquals("ciao ciao", result.getOrNull())
        } finally {
            scope.cancel()
        }
    }

    // ---- A3 point 5: a native error among the blanks is not check-language ----

    @Test
    fun `progressive - a native error among the blanks is not renamed check-language`() = runTest {
        every { preferencesManager.progressiveTranscription } returns flowOf(true)
        stubVadSegments(listOf(1f, 2f, 3f))
        stubPerCallDecodes {
            Result.failure(TranscriptionException.EmptyTranscriptLanguageSuspect())
        }
        gate.answer = { first, _ ->
            if (first == 2f) Result.failure(TranscriptionException.NativeError("boom"))
            else Result.success(TranscriptionResult(text = ""))
        }

        val scope = progressiveScope()
        try {
            val result = scope.runAudio()

            val error = result.exceptionOrNull()
            assertTrue("blank-with-failures aggregate, got $error",
                error is TranscriptionOrchestrator.BlankSegmentsException)
        } finally {
            scope.cancel()
        }
    }

    // ---- The parallel path ----

    @Test
    fun `parallel - the file language is decided once and a noise group counts as blank`() = runTest {
        every { preferencesManager.progressiveTranscription } returns flowOf(false)
        stubVadSegments(listOf(1f, 2f, 3f))
        stubPerCallDecodes { first ->
            if (first == 2f) {
                Result.failure(TranscriptionException.EmptyTranscriptLanguageSuspect())
            } else {
                Result.success(TranscriptionResult(text = "ciao", detectedLanguage = "it"))
            }
        }
        gate.answer = { first, _ ->
            if (first == 2f) Result.success(TranscriptionResult(text = ""))
            else Result.success(TranscriptionResult(text = "ciao", detectedLanguage = "it"))
        }

        val scope = progressiveScope()
        try {
            val result = scope.runAudio()

            assertTrue("expected success, got ${result.exceptionOrNull()}", result.isSuccess)
            assertEquals(1, gate.decideCalls)
            assertEquals("ciao ciao", result.getOrNull())
            // The noise group must not have burned the GC retry second attempt.
            coVerify(exactly = 0) { backend.transcribeAudio(any(), any(), any()) }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `parallel - a pin the pack does not cover fails the whole run typed`() = runTest {
        every { preferencesManager.progressiveTranscription } returns flowOf(false)
        stubVadSegments(listOf(1f, 2f, 3f))
        stubPerCallDecodes {
            Result.failure(TranscriptionException.LanguageNotAvailable("de", listOf("en", "es", "it", "pt")))
        }
        gate.decideAnswer = Result.failure(
            TranscriptionException.LanguageNotAvailable("de", listOf("en", "es", "it", "pt")))

        val scope = progressiveScope()
        try {
            val result = scope.runAudio()

            val error = result.exceptionOrNull()
            assertTrue("typed refusal, got $error",
                error is TranscriptionException.LanguageNotAvailable)
            assertEquals("no group decoded", 0, gate.groups.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `parallel - every group blank answers the check-language typed verdict`() = runTest {
        every { preferencesManager.progressiveTranscription } returns flowOf(false)
        stubVadSegments(listOf(1f, 2f, 3f))
        stubPerCallDecodes {
            Result.failure(TranscriptionException.EmptyTranscriptLanguageSuspect())
        }
        gate.answer = { _, _ -> Result.success(TranscriptionResult(text = "")) }

        val scope = progressiveScope()
        try {
            val result = scope.runAudio()

            val error = result.exceptionOrNull()
            assertTrue("typed check-language verdict, got $error",
                error is TranscriptionException.EmptyTranscriptLanguageSuspect)
        } finally {
            scope.cancel()
        }
    }

    // ---- A3 point 4: a gated proven-silence verdict never counts toward demotion ----

    @Test
    fun `parallel - proven silence never counts toward the gated demotion`() = runTest {
        every { preferencesManager.progressiveTranscription } returns flowOf(false)
        stubVadSegments(listOf(1f, 2f, 3f), vadFoundNoSpeech = true)
        stubPerCallDecodes {
            Result.failure(TranscriptionException.EmptyTranscriptLanguageSuspect())
        }
        gate.answer = { _, _ -> Result.success(TranscriptionResult(text = "")) }

        val scope = progressiveScope()
        try {
            repeat(2) { scope.runAudio() }
            // Two proven-silent runs land on the same threshold the real
            // demoter counts; the verdict was silence, not a broken model.
            assertFalse("proven silence must not demote the gated backend",
                silentModelDemoter.isDemoted("whisper"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `single chunk - proven silence never counts toward the gated demotion`() = runTest {
        every { preferencesManager.progressiveTranscription } returns flowOf(false)
        stubPreprocessing(
            chunks = listOf(FloatArray(1000) { 0.5f }),
            totalDurationSeconds = 5.0,
            isVadSegmented = true,
            vadFoundNoSpeech = true,
        )
        stubPerCallDecodes {
            Result.failure(TranscriptionException.EmptyTranscriptLanguageSuspect())
        }

        val scope = progressiveScope()
        try {
            repeat(2) { scope.runAudio() }
            assertFalse("proven silence must not demote the gated backend",
                silentModelDemoter.isDemoted("whisper"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `parallel - proven silence answers the no-speech verdict, not check-language`() = runTest {
        every { preferencesManager.progressiveTranscription } returns flowOf(false)
        stubVadSegments(listOf(1f, 2f, 3f), vadFoundNoSpeech = true)
        stubPerCallDecodes {
            Result.failure(TranscriptionException.EmptyTranscriptLanguageSuspect())
        }
        gate.answer = { _, _ -> Result.success(TranscriptionResult(text = "")) }

        val scope = progressiveScope()
        try {
            val result = scope.runAudio()

            val error = result.exceptionOrNull()
            assertTrue("no-speech verdict, got $error",
                error is TranscriptionException.NoTranscriptionProduced)
            assertTrue(
                (error as TranscriptionException.NoTranscriptionProduced).noSpeech)
        } finally {
            scope.cancel()
        }
    }

    // ---- The single-chunk (whole-file) arm: proven silence ----

    @Test
    fun `single chunk - a silent note answers no-speech, not check-language`() = runTest {
        every { preferencesManager.progressiveTranscription } returns flowOf(false)
        stubPreprocessing(
            chunks = listOf(FloatArray(1000) { 0.5f }),
            totalDurationSeconds = 5.0,
            isVadSegmented = true,
            vadFoundNoSpeech = true,
        )
        stubPerCallDecodes {
            Result.failure(TranscriptionException.EmptyTranscriptLanguageSuspect())
        }

        val scope = progressiveScope()
        try {
            val result = scope.runAudio()

            val error = result.exceptionOrNull()
            assertTrue("no-speech verdict, got $error",
                error is TranscriptionException.NoTranscriptionProduced)
            assertTrue((error as TranscriptionException.NoTranscriptionProduced).noSpeech)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `single chunk - an empty decode without proven silence stays the typed suspect`() = runTest {
        every { preferencesManager.progressiveTranscription } returns flowOf(false)
        stubPreprocessing(
            chunks = listOf(FloatArray(1000) { 0.5f }),
            totalDurationSeconds = 5.0,
            isVadSegmented = true,
            vadFoundNoSpeech = false,
        )
        stubPerCallDecodes {
            Result.failure(TranscriptionException.EmptyTranscriptLanguageSuspect())
        }

        val scope = progressiveScope()
        try {
            val result = scope.runAudio()

            val error = result.exceptionOrNull()
            assertTrue("typed suspect preserved, got $error",
                error is TranscriptionException.EmptyTranscriptLanguageSuspect)
        } finally {
            scope.cancel()
        }
    }
}
