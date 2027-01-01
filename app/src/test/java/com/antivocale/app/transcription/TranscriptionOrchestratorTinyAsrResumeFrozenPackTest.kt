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
 * TASK-1409 B1-fix3 (review rule 6), the stint half: the resumed request
 * RELOADS the session's frozen TinyASR pack (the [RequestOverrides.tinyasrPackDir]
 * the service hydrates from the resume plan) and persists NOTHING over the
 * global saved path another note's language decision moved. The gate half
 * (Ready vs the global-path refusal) lives in
 * [TranscriptionOrchestratorTinyAsrSessionTest].
 */
class TranscriptionOrchestratorTinyAsrResumeFrozenPackTest : TranscriptionOrchestratorTestBase() {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var context: android.content.Context
    private lateinit var filesDir: File
    private val sessionDao = RecordingSessionDao()
    private val gate = RecordingGate()
    private lateinit var backend: TranscriptionBackend
    private val loadedDirs = mutableListOf<String>()

    /** The resident's dir, following every load (the in-memory authority the
     *  B1-fix4 heal reads: after a mid-stint switch it names the SWITCHED
     *  pack, not the frozen one). */
    private val lastLoadedDir = java.util.concurrent.atomic.AtomicReference<String?>("/models/tinyasr-stale-resident")

    /** Above the 1 MB probe floor and the 30-minute engage floor. */
    private val sessionFile: File = File.createTempFile("tinyasr-frozen", ".wav").apply {
        java.io.RandomAccessFile(this, "rw").setLength(1_200_000)
        deleteOnExit()
    }

    @Before
    override fun baseSetUp() {
        super.baseSetUp()
        filesDir = temporaryFolder.newFolder("files")
        context = mockStrContext(filesDir)
        val fixture = setUpTinyAsrSessionStint(filesDir, sessionDao, gate) { cfg ->
            val dir = File(File(cfg.asrPath).parent)
            loadedDirs += dir.name
            lastLoadedDir.set(dir.absolutePath)
        }
        backend = fixture.backend
        // The resident's path follows every load (the in-memory authority
        // the switch's row naming and the B1-fix4 heal read).
        every { backend.getModelPath() } answers { lastLoadedDir.get() }
    }

    @Test
    fun `the resumed stint reloads the frozen pack and moves no saved path`() = runTest {
        stageTinyasrPack(filesDir, "en-es-it-pt")
        stageTinyasrPack(filesDir, "zh")
        val enDir = File(filesDir, "tinyasr/tinyasr-en-es-it-pt").absolutePath
        val zhDir = File(filesDir, "tinyasr/tinyasr-zh").absolutePath
        // A parked session frozen on the en pack (planted directly in the
        // store: the park itself is the session test's fixture).
        coEvery { logDao.getByTaskId("frozen-stint") } returns
            com.antivocale.app.data.local.LogEntity(
                id = "1", timestamp = 0L, taskId = "frozen-stint",
                type = "AUDIO", status = "PAUSED", prompt = "")
        sessionDao.upsertSession(TranscriptionSessionEntity(
            taskId = "frozen-stint",
            filePath = sessionFile.absolutePath,
            fileSizeBytes = sessionFile.length(), fileMtimeMs = sessionFile.lastModified(),
            backendId = "tinyasr", modelPath = enDir,
            source = "share", state = TranscriptionSessionEntity.STATE_PAUSED_USER,
            createdAtMs = 1L, updatedAtMs = 1L,
        ))

        // Another note's language decision moved the global state onto zh
        // (the saved path AND the resident engine; the reviewer's scenario).
        val savedPath = stubTinyAsrSavedPathStore()
        savedPath.value = zhDir
        every { backend.getModelPath() } returns zhDir
        val plan = orchestrator.prepareSessionResume("frozen-stint", context)
        assertTrue("resume must be Ready, got $plan",
            plan is TranscriptionOrchestrator.SessionResumePlan.Ready)
        val frozenPackDir = (plan as TranscriptionOrchestrator.SessionResumePlan.Ready).tinyasrPackDir
        assertEquals(enDir, frozenPackDir)

        // The stint itself (the hydrated override the service would copy):
        // reloads the FROZEN pack and moves nothing onto the saved slot.
        gate.decideAnswer = Result.success("en")
        loadedDirs.clear()
        val resumeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            orchestrator.processRequest(
                taskId = "frozen-resume", requestType = "audio",
                filePath = sessionFile.absolutePath,
                overrides = RequestOverrides(
                    source = "share", sourcePackage = "org.telegram.messenger",
                    backendOverride = "tinyasr",
                    tinyasrPackDir = frozenPackDir),
                queuePosition = 1, queueTotal = 1,
                context = context, cacheDir = temporaryFolder.root,
                listener = listener, coroutineScope = resumeScope)
        } finally {
            resumeScope.cancel()
        }
        assertEquals("the stint reloaded the FROZEN pack (dirs=$loadedDirs)",
            listOf("tinyasr-en-es-it-pt"), loadedDirs)
        assertEquals("the global saved path keeps the other note's pack",
            zhDir, savedPath.value)
    }

    /**
     * TASK-1409 B1-fix4 (review rule 5): the mid-stint NotInitialized heal
     * reloads the pack the SESSION runs on NOW. A below-threshold hearing
     * switches the stint onto another pack mid-run; the heal after the
     * switch must not rewind to the FROZEN dispatch-time pack (it reloaded
     * the wrong pack and the stint died on it).
     */
    @Test
    fun `a mid-stint pack switch survives the NotInitialized heal`() = runTest {
        stageTinyasrPack(filesDir, "en-es-it-pt")
        stageTinyasrPack(filesDir, "zh")
        val enDir = File(filesDir, "tinyasr/tinyasr-en-es-it-pt").absolutePath
        coEvery { logDao.getByTaskId("frozen-stint") } returns
            com.antivocale.app.data.local.LogEntity(
                id = "1", timestamp = 0L, taskId = "frozen-stint",
                type = "AUDIO", status = "PAUSED", prompt = "")
        sessionDao.upsertSession(TranscriptionSessionEntity(
            taskId = "frozen-stint",
            filePath = sessionFile.absolutePath,
            fileSizeBytes = sessionFile.length(), fileMtimeMs = sessionFile.lastModified(),
            backendId = "tinyasr", modelPath = enDir,
            source = "share", state = TranscriptionSessionEntity.STATE_PAUSED_USER,
            createdAtMs = 1L, updatedAtMs = 1L,
        ))
        // The global slot starts on the frozen pack (the switch moves it).
        val savedPath = stubTinyAsrSavedPathStore()
        savedPath.value = enDir
        // The first decision hears zh below the threshold: the switch loads
        // the zh pack; the re-decision accepts it.
        gate.decideAnswers = ArrayDeque(listOf(
            Result.failure(TranscriptionException.LanguageNotAvailable(
                "zh-Hans", listOf("en", "es", "it", "pt"), belowThresholdVerdict = true)),
            Result.success("zh-Hans"),
        ))
        // The first GROUP decode then dies NotInitialized (the engine
        // unloaded mid-stint): the heal reloads and the retry decodes.
        gate.groupAnswers = ArrayDeque(listOf(
            Result.failure(TranscriptionException.NotInitialized()),
            Result.success(TranscriptionResult(text = "ciao", detectedLanguage = "zh-Hans")),
        ))

        loadedDirs.clear()
        val resumeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            orchestrator.processRequest(
                taskId = "heal-stint", requestType = "audio",
                filePath = sessionFile.absolutePath,
                overrides = RequestOverrides(
                    source = "share", sourcePackage = "org.telegram.messenger",
                    backendOverride = "tinyasr",
                    tinyasrPackDir = enDir),
                queuePosition = 1, queueTotal = 1,
                context = context, cacheDir = temporaryFolder.root,
                listener = listener, coroutineScope = resumeScope)
            // The fixture's fake stream (two 3-sample chunks against a 2400s
            // header claim) parks the engaged session at its end regardless
            // (the same ambient park the frozen test above runs under); the
            // point-5 signal is the LOAD list, not the terminal outcome.
            // Both chunks must have DECODED through the gate (the heal's
            // retry included), or the loads prove nothing.
            assertEquals("the heal's retry decoded (decides=${gate.decideCalls}, groups=${gate.groups})",
                listOf("zh-Hans", "zh-Hans", "zh-Hans"), gate.groups)
            assertEquals("loads (dirs=$loadedDirs)",
                listOf("tinyasr-en-es-it-pt", "tinyasr-zh"), loadedDirs)
        } finally {
            resumeScope.cancel()
        }
    }
}
