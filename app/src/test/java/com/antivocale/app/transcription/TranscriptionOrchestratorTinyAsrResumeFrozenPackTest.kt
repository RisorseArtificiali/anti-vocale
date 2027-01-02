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
            loadedDirs += File(File(cfg.asrPath).parent).name
        }
        backend = fixture.backend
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
     * TASK-1422: the one production shape where a mid-note heard-language
     * switch meets a saved pack that COVERS the heard language: a resumed
     * stint runs its FROZEN pack (here fr-de, which covers no en) while the
     * global saved slot names the user's selected en-ru-uk (another note's
     * decision moved it, or the user re-picked it between park and resume).
     * The switch among the installed covering packs must honor the
     * selection, and the session re-freezes onto the pack that decodes.
     */
    @Test
    fun `a mid-stint switch prefers the selected pack among the covering ones`() = runTest {
        stageTinyasrPack(filesDir, "en-es-it-pt")
        val ruDir = stageTinyasrPack(filesDir, "en-ru-uk")
        val frDeDir = stageTinyasrPack(filesDir, "fr-de")
        coEvery { logDao.getByTaskId("frozen-en") } returns
            com.antivocale.app.data.local.LogEntity(
                id = "1", timestamp = 0L, taskId = "frozen-en",
                type = "AUDIO", status = "PAUSED", prompt = "")
        sessionDao.upsertSession(TranscriptionSessionEntity(
            taskId = "frozen-en",
            filePath = sessionFile.absolutePath,
            fileSizeBytes = sessionFile.length(), fileMtimeMs = sessionFile.lastModified(),
            backendId = "tinyasr", modelPath = frDeDir.absolutePath,
            source = "share", state = TranscriptionSessionEntity.STATE_PAUSED_USER,
            createdAtMs = 1L, updatedAtMs = 1L,
        ))
        // The user's selection: en-ru-uk, installed and covering the heard en.
        val savedPath = stubTinyAsrSavedPathStore()
        savedPath.value = ruDir.absolutePath
        // The stint hears en below threshold on the frozen fr-de pack: the
        // switchable refusal, then the re-decide accepts en.
        gate.decideAnswers = ArrayDeque(listOf(
            Result.failure(TranscriptionException.LanguageNotAvailable(
                "en", listOf("de", "fr"), belowThresholdVerdict = true)),
            Result.success("en"),
        ))

        loadedDirs.clear()
        val resumeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            orchestrator.processRequest(
                taskId = "frozen-en", requestType = "audio",
                filePath = sessionFile.absolutePath,
                overrides = RequestOverrides(
                    source = "share", sourcePackage = "org.telegram.messenger",
                    backendOverride = "tinyasr",
                    tinyasrPackDir = frDeDir.absolutePath),
                queuePosition = 1, queueTotal = 1,
                context = context, cacheDir = temporaryFolder.root,
                listener = listener, coroutineScope = resumeScope)
        } finally {
            resumeScope.cancel()
        }
        assertEquals("the stint ran its frozen pack, then the switch honored the selection (dirs=$loadedDirs)",
            listOf("tinyasr-fr-de", "tinyasr-en-ru-uk"), loadedDirs)
        // The session row's re-freeze is the session suite's pinned rule
        // (a completing stint deletes its row, so it is unobservable here).
        assertEquals("the global saved slot keeps the user's selection",
            ruDir.absolutePath, savedPath.value)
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
            // B2 (review residual 1): the third load is the HEAL's, and it
            // must name the pack the SESSION switched onto (zh), never the
            // stale frozen dispatch pack (en): with the old resident-only
            // read and this honest fake (getModelPath/isReady null exactly
            // while unloaded) the heal rewound to en and the stint died.
            assertEquals("loads (dirs=$loadedDirs)",
                listOf("tinyasr-en-es-it-pt", "tinyasr-zh", "tinyasr-zh"), loadedDirs)
        } finally {
            resumeScope.cancel()
        }
    }
}
