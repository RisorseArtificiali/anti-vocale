package com.antivocale.app.transcription

import com.antivocale.app.audio.AudioPreprocessor
import com.antivocale.app.data.local.SessionChunkEntity
import com.antivocale.app.data.local.SessionDao
import com.antivocale.app.data.local.TranscriptionSessionEntity
import com.antivocale.app.testing.mockStrContext
import io.mockk.coEvery
import io.mockk.every
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * TASK-1409 B1-fix2 (review rule 4): the pipeline arm's session engage
 * freezes the SAVED pack path at the header, BEFORE the first chunk's
 * language plan runs; a mid-run pack switch moves the saved path, and the
 * resume gate compares the frozen path against the CURRENT saved one, so
 * an unmoved freeze refused every later resume with "no longer available
 * at its frozen path". The switch site re-freezes the pack that decodes.
 */
class TranscriptionOrchestratorTinyAsrSessionTest : TranscriptionOrchestratorTestBase() {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var context: android.content.Context
    private lateinit var filesDir: File

    private val sessionDao = RecordingSessionDao()
    private lateinit var tinyasrSavedPath: MutableStateFlow<String>
    private val gate = TranscriptionOrchestratorTinyAsrPackTest.RecordingGate()
    private lateinit var backend: TranscriptionBackend

    /** Above the 1 MB probe floor, or the session never engages at dispatch. */
    private val sessionFile: File = File.createTempFile("tinyasr-session", ".wav").apply {
        java.io.RandomAccessFile(this, "rw").setLength(1_200_000)
        deleteOnExit()
    }

    @Before
    override fun baseSetUp() {
        super.baseSetUp()
        filesDir = temporaryFolder.newFolder("files")
        context = mockStrContext(filesDir)
        every { preferencesManager.transcriptionBackend } returns flowOf("tinyasr")
        every { preferencesManager.threadCount } returns flowOf(4)
        every { preferencesManager.keepAliveTimeout } returns flowOf(5)
        every { preferencesManager.vadEnabled } returns flowOf(false)
        every { preferencesManager.inferenceProvider } returns flowOf("auto")
        every { preferencesManager.defaultPrompt } returns flowOf("")
        every { preferencesManager.progressiveTranscription } returns flowOf(false)
        every { preferencesManager.speakerLabelsEnabled } returns flowOf(false)
        orchestrator.emptyChunkRecoveryEnabled = false
        tinyasrSavedPath = stubTinyAsrSavedPathStore()
        // The eligibility probe: far above the 30-minute engage floor.
        every { audioPreprocessor.getAudioDuration(any()) } returns 2400.0
        coEvery { transcriptionCalibrator.getEstimate(any(), any()) } returns null
        // The pipeline stream: one honest 2400s header, then chunks whose
        // first group decode arms the cooperative pause so the stint parks
        // with the engaged session instead of completing it.
        every {
            audioPreprocessor.prepareAudioStream(
                inputPath = any(), maxChunkDurationSeconds = any(), context = any(),
                enableVad = any(), availableRamBytes = any(), maxHeapBytes = any())
        } returns flow {
            emit(AudioPreprocessor.StreamEvent.Header(AudioPreprocessor.StreamHeader(
                sampleRate = 16000, totalDurationSeconds = 2400.0, expectedChunkCount = 2)))
            emit(AudioPreprocessor.StreamEvent.Chunk(AudioPreprocessor.StreamChunk(
                samples = FloatArray(3) { it.toFloat() }, sampleRate = 16000,
                chunkIndex = 0, isLast = false)))
            emit(AudioPreprocessor.StreamEvent.Chunk(AudioPreprocessor.StreamChunk(
                samples = FloatArray(3) { 9f }, sampleRate = 16000,
                chunkIndex = 1, isLast = true)))
        }
        backend = stubStreamingBackend("tinyasr", "TinyASR")
        every { backend.getModelPath() } returns "/models/tinyasr-stale-resident"
        every { backend.fileLanguageGate } returns gate
        // The resident's model path follows the load (the same in-memory
        // authority the switch site's row naming reads).
        val lastLoadedDir = java.util.concurrent.atomic.AtomicReference<String?>("/models/tinyasr-stale-resident")
        every { backend.getModelPath() } answers { lastLoadedDir.get() }
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } coAnswers {
            (thirdArg<BackendConfig>() as? BackendConfig.TinyAsrConfig)?.asrPath?.let {
                lastLoadedDir.set(File(File(it).parent).absolutePath)
            }
            Result.success(Unit)
        }
        // Rebuild the orchestrator with the REAL fake session store (the
        // base builds it with a relaxed mock).
        orchestrator = TranscriptionOrchestrator(
            preferencesManager, logDao, transcriptionCalibrator, backendManager, audioPreprocessor,
            staticRegistry(), llmManager, io.mockk.mockk(relaxed = true), io.mockk.mockk(relaxed = true),
            fakeStore, silentModelDemoter,
            OomBreadcrumbRecorder(preferencesManager, backendManager, llmManager, staticRegistry()),
            com.antivocale.app.transcription.diarization.SpeakerIdentityStore(
                File.createTempFile("speaker-ids", null).let { f -> f.delete(); f.mkdirs(); f }),
            sessionDao,
            transcriptTextStore,
        )
    }

    @Test
    fun `a mid-run pack switch re-freezes the engaged session's model path`() = runTest {
        stageTinyasrPack(filesDir, "en-es-it-pt")
        stageTinyasrPack(filesDir, "zh")
        val savedEnDir = File(filesDir, "tinyasr/tinyasr-en-es-it-pt").absolutePath
        tinyasrSavedPath.value = savedEnDir
        // The plan (first chunk): zh heard below threshold, the zh pack is
        // INSTALLED: the switchable refusal, the switch serves it, the
        // re-decide hears zh. The first group decode arms the pause.
        gate.decideAnswers = ArrayDeque(listOf(
            Result.failure(TranscriptionException.LanguageNotAvailable(
                "zh-Hans", listOf("en", "es", "it", "pt"), belowThresholdVerdict = true)),
            Result.success("zh-Hans"),
        ))
        val armed = java.util.concurrent.atomic.AtomicBoolean(false)
        val wrapper = object : TranscriptionBackend.FileLanguageGate by gate {
            override suspend fun transcribeGroup(
                samples: FloatArray, sampleRate: Int, prompt: String, decidedLanguage: String,
            ): Result<TranscriptionResult> {
                if (armed.compareAndSet(false, true)) {
                    orchestrator.requestSessionPause("tinyasr-session")
                }
                return gate.transcribeGroup(samples, sampleRate, prompt, decidedLanguage)
            }
        }
        every { backend.fileLanguageGate } returns wrapper

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            orchestrator.processRequest(
                taskId = "tinyasr-session", requestType = "audio",
                filePath = sessionFile.absolutePath,
                overrides = RequestOverrides(
                    source = "share", sourcePackage = "org.telegram.messenger"),
                queuePosition = 1, queueTotal = 1,
                context = context, cacheDir = temporaryFolder.root,
                listener = listener, coroutineScope = scope)
        } finally {
            scope.cancel()
        }

        val parked = sessionDao.sessions["tinyasr-session"]
        assertTrue("the stint must park a session (got $parked)", parked != null)
        val zhDir = File(filesDir, "tinyasr/tinyasr-zh").absolutePath
        assertEquals("the frozen path follows the pack that decodes",
            zhDir, parked!!.modelPath)
        // The resume gate's answer: Ready, never the frozen-path refusal.
        io.mockk.coEvery { logDao.getByTaskId("tinyasr-session") } returns
            com.antivocale.app.data.local.LogEntity(
                id = "1", timestamp = 0L, taskId = "tinyasr-session",
                type = "AUDIO", status = "PAUSED", prompt = "")
        val plan = orchestrator.prepareSessionResume("tinyasr-session", context)
        assertTrue("resume must be Ready, got $plan",
            plan is TranscriptionOrchestrator.SessionResumePlan.Ready)
    }
}
