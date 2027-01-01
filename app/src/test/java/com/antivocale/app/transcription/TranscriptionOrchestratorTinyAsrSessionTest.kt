package com.antivocale.app.transcription

import com.antivocale.app.data.local.TranscriptionSessionEntity
import com.antivocale.app.testing.mockStrContext
import io.mockk.coEvery
import io.mockk.every
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
 * B1-fix3 (review rule 6): the GATE half of the frozen-pack resume: a
 * parked session stays resumable even when another note's language
 * decision moved the global saved path (the stint half lives in
 * [TranscriptionOrchestratorTinyAsrResumeFrozenPackTest]).
 */
class TranscriptionOrchestratorTinyAsrSessionTest : TranscriptionOrchestratorTestBase() {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var context: android.content.Context
    private lateinit var filesDir: File

    private val sessionDao = RecordingSessionDao()
    private val gate = RecordingGate()
    private lateinit var backend: TranscriptionBackend
    private lateinit var tinyasrSavedPath: kotlinx.coroutines.flow.MutableStateFlow<String>
    private val lastLoadedDir = java.util.concurrent.atomic.AtomicReference<String?>("/models/tinyasr-stale-resident")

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
        val fixture = setUpTinyAsrSessionStint(filesDir, sessionDao, gate) { cfg ->
            lastLoadedDir.set(File(File(cfg.asrPath).parent).absolutePath)
        }
        backend = fixture.backend
        tinyasrSavedPath = fixture.savedPath
        // The resident's model path follows the load (the in-memory
        // authority the switch site's row naming reads).
        every { backend.getModelPath() } answers { lastLoadedDir.get() }
    }

    /** The cooperative-pause wrapper both park fixtures share: the FIRST
     *  group decode arms the pause, so the stint parks with the engaged
     *  session instead of completing it. */
    private fun armedPauseGate(taskId: String): TranscriptionBackend.FileLanguageGate {
        val armed = java.util.concurrent.atomic.AtomicBoolean(false)
        return object : TranscriptionBackend.FileLanguageGate by gate {
            override suspend fun transcribeGroup(
                samples: FloatArray, sampleRate: Int, prompt: String, decidedLanguage: String,
            ): Result<TranscriptionResult> {
                if (armed.compareAndSet(false, true)) {
                    orchestrator.requestSessionPause(taskId)
                }
                return gate.transcribeGroup(samples, sampleRate, prompt, decidedLanguage)
            }
        }
    }

    private suspend fun parkStint(taskId: String) {
        io.mockk.coEvery { logDao.getByTaskId(taskId) } returns
            com.antivocale.app.data.local.LogEntity(
                id = "1", timestamp = 0L, taskId = taskId,
                type = "AUDIO", status = "PAUSED", prompt = "")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            orchestrator.processRequest(
                taskId = taskId, requestType = "audio",
                filePath = sessionFile.absolutePath,
                overrides = RequestOverrides(
                    source = "share", sourcePackage = "org.telegram.messenger"),
                queuePosition = 1, queueTotal = 1,
                context = context, cacheDir = temporaryFolder.root,
                listener = listener, coroutineScope = scope)
        } finally {
            scope.cancel()
        }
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
        every { backend.fileLanguageGate } returns armedPauseGate("tinyasr-session")

        parkStint("tinyasr-session")

        val parked = sessionDao.sessions["tinyasr-session"]
        assertTrue("the stint must park a session (got $parked)", parked != null)
        val zhDir = File(filesDir, "tinyasr/tinyasr-zh").absolutePath
        assertEquals("the frozen path follows the pack that decodes",
            zhDir, parked!!.modelPath)
        // The resume gate's answer: Ready, never the frozen-path refusal.
        val plan = orchestrator.prepareSessionResume("tinyasr-session", context)
        assertTrue("resume must be Ready, got $plan",
            plan is TranscriptionOrchestrator.SessionResumePlan.Ready)
    }

    /**
     * TASK-1409 B1-fix3 (review rule 6), the gate half: a parked session
     * whose frozen pack is still installed resumes even when ANOTHER
     * note's language decision moved both the saved path and the resident
     * engine onto another pack: the gate compares the FROZEN pack, not
     * the global saved path.
     */
    @Test
    fun `a parked session stays resumable after another note moved the global pack`() = runTest {
        stageTinyasrPack(filesDir, "en-es-it-pt")
        stageTinyasrPack(filesDir, "zh")
        val enDir = File(filesDir, "tinyasr/tinyasr-en-es-it-pt").absolutePath
        tinyasrSavedPath.value = enDir
        // Park a session frozen on the en pack (the first group decode
        // arms the pause; the decision decodes en directly).
        gate.decideAnswer = Result.success("en")
        every { backend.fileLanguageGate } returns armedPauseGate("frozen-gate")

        parkStint("frozen-gate")

        val parked = sessionDao.sessions["frozen-gate"]
        assertTrue("the stint must park a session (got $parked)", parked != null)
        assertEquals("the session froze on the pack it decoded", enDir, parked!!.modelPath)

        // Another note's language decision moves the global state onto zh
        // (the saved path AND the resident engine; the reviewer's scenario).
        tinyasrSavedPath.value = File(filesDir, "tinyasr/tinyasr-zh").absolutePath
        every { backend.getModelPath() } returns tinyasrSavedPath.value

        // The gate: Ready on the FROZEN pack (the old global-path
        // comparison refused here and closed the session as partial).
        val plan = orchestrator.prepareSessionResume("frozen-gate", context)
        assertTrue("resume must be Ready on the frozen pack, got $plan",
            plan is TranscriptionOrchestrator.SessionResumePlan.Ready)
    }
}
