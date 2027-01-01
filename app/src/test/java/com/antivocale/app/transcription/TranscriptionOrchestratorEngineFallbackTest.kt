package com.antivocale.app.transcription

import android.content.Context
import android.content.SharedPreferences
import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.data.local.TranscriptionSessionEntity
import com.antivocale.app.testing.mockStrContext
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
 * TASK-1409 B2 (criterion 3): the engine-fallback arms. A TinyASR load the
 * engine cannot serve (a typed load failure, a pack set aside after the
 * engine closed the app) must not lose the note: the request reruns on
 * another installed working engine and the delivered row says so. The
 * quarantine store rides a REAL in-memory SharedPreferences (the relaxed
 * context mocks swallow prefs writes), so the fixture layers one over
 * [mockStrContext].
 */
class TranscriptionOrchestratorEngineFallbackTest : TranscriptionOrchestratorTestBase() {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var filesDir: File
    private val loadedBackendIds = mutableListOf<String>()
    private val loadedDirs = mutableListOf<String>()
    private val sessionDao = RecordingSessionDao()
    private val gate: RecordingGate = RecordingGate()

    /** The in-memory SharedPreferences layer the quarantine store rides. */
    private class MapBackedSharedPreferences : SharedPreferences {
        val values = mutableMapOf<String, Any?>()
        private val listeners = mutableListOf<SharedPreferences.OnSharedPreferenceChangeListener>()

        private inner class Editor : SharedPreferences.Editor {
            val pending = mutableMapOf<String, Any?>()
            val removed = mutableSetOf<String>()
            var clearAll = false
            override fun putString(key: String?, value: String?) = apply { key?.let { pending[it] = value } }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { key?.let { pending[it] = values } }
            override fun putInt(key: String, value: Int) = apply { pending[key] = value }
            override fun putLong(key: String, value: Long) = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float) = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { pending[key] = value }
            override fun remove(key: String) = apply { removed += key }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { flush(); return true }
            override fun apply() { flush() }
            private fun flush() {
                if (clearAll) values.clear()
                values -= removed
                values.putAll(pending)
            }
        }

        override fun getAll(): MutableMap<String, *> = values.toMutableMap()
        override fun getString(key: String, defValue: String?): String? = values[key] as? String ?: defValue
        override fun getStringSet(key: String, defValue: MutableSet<String>?): MutableSet<String>? =
            @Suppress("UNCHECKED_CAST") (values[key] as? MutableSet<String>) ?: defValue
        override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = Editor()
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener) { listeners += listener }
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener) { listeners -= listener }
    }

    @Before
    override fun baseSetUp() {
        super.baseSetUp()
        filesDir = temporaryFolder.newFolder("files")
        val prefsStore = mutableMapOf<String, MapBackedSharedPreferences>()
        context = com.antivocale.app.testing.mockStrContext(filesDir)
        every { context.getSharedPreferences(any<String>(), any<Int>()) } answers {
            prefsStore.computeIfAbsent(firstArg()) { MapBackedSharedPreferences() }
        }
        every { preferencesManager.transcriptionBackend } returns flowOf("tinyasr")
        every { preferencesManager.threadCount } returns flowOf(4)
        every { preferencesManager.keepAliveTimeout } returns flowOf(5)
        stubTinyAsrSavedPathStore()
        every { preferencesManager.vadEnabled } returns flowOf(true)
        every { preferencesManager.inferenceProvider } returns flowOf("auto")
        every { preferencesManager.defaultPrompt } returns flowOf("")
        every { preferencesManager.progressiveTranscription } returns flowOf(true)
        every { preferencesManager.transcriptionLanguage } returns flowOf("auto")
        orchestrator.emptyChunkRecoveryEnabled = false
        val backend = stubStreamingBackend("tinyasr", "TinyASR")
        every { backend.fileLanguageGate } returns gate
        gate.decideAnswer = Result.success("en")
        // The warm-resident dance the PackTest fixture documents: the stub
        // backend answers a STALE path so the residency rule enters the
        // load dispatch, and the path FOLLOWS every successful load (per
        // config family) so the rerun settles warm instead of looping.
        val lastLoadedDir = java.util.concurrent.atomic.AtomicReference<String?>("/models/tinyasr-stale-resident")
        every { backend.getModelPath() } answers { lastLoadedDir.get() }
        every { backend.getConfiguredLanguage() } answers { "auto" }
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } answers {
            val backendId = firstArg<String>()
            loadedBackendIds += backendId
            when (val cfg = thirdArg<BackendConfig>()) {
                is BackendConfig.TinyAsrConfig -> {
                    loadedDirs += File(File(cfg.asrPath).parent).name
                    lastLoadedDir.set(File(File(cfg.asrPath).parent).absolutePath)
                }
                is BackendConfig.SherpaOnnxConfig -> {
                    loadedDirs += File(cfg.modelDir).name
                    lastLoadedDir.set(File(cfg.modelDir).absolutePath)
                }
                else -> Unit
            }
            Result.success(Unit)
        }
        every { audioPreprocessor.getAudioDuration(any()) } returns 90.0
        coEvery { transcriptionCalibrator.getEstimate(any(), any()) } returns null
        stubPreprocessing(
            chunks = listOf(FloatArray(1000) { 1f }),
            totalDurationSeconds = 90.0,
            isVadSegmented = true,
        )
        backend.stubContentKeyedDecodes { _, _ ->
            Result.success(TranscriptionResult(text = "ciao", detectedLanguage = "it"))
        }
        // Rebuild the orchestrator with the recording session store (the
        // resume-conversion tests need the real row).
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

    /** Stages the app-default engine's declared default variant as an
     *  installed dir (the shared staging convention). */
    private fun stageFallbackEngine(): File {
        val dir = stageCatalogVariant(filesDir, "sherpa-onnx")
        every { preferencesManager.sherpaModelPath("sherpa-onnx") } returns flowOf(dir.absolutePath)
        return dir
    }

    private suspend fun CoroutineScope.runAudio(taskId: String = "fallback-run"): Result<String> {
        val audioFile = File(temporaryFolder.root, "audio.wav")
        audioFile.writeBytes(byteArrayOf(1, 2, 3, 4))
        return orchestrator.processRequest(
            taskId = taskId,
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

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // ---- 1a: a load failure reruns the note on a working engine ----

    @Test
    fun `a tinyasr load failure reruns the note on the default engine and stamps the row`() = runTest {
        stageTinyasrPack(filesDir, "en-es-it-pt")
        stageFallbackEngine()
        // The engine cannot load (the typed class: library absent on the
        // ABI, an engine refusal): every tinyasr activation fails.
        // The eq-stub REPLACES the recorder for matching calls (mockk's
        // last-stub-wins), so it must record its own attempt too.
        coEvery { backendManager.setActiveBackend(eq("tinyasr"), any(), any()) } answers {
            loadedBackendIds += "tinyasr"
            Result.failure(TranscriptionException.ModelLoadError(
                "TinyASR engine unavailable on this ABI"))
        }

        val s = scope()
        try {
            val result = s.runAudio("load-fallback")
            assertTrue("the note must deliver (got ${result.exceptionOrNull()})", result.isSuccess)
            assertEquals("the rerun loaded the app-default engine (ids=$loadedBackendIds)",
                listOf("tinyasr", "sherpa-onnx"), loadedBackendIds)
            coVerify { logDao.setEngineFallbackFrom("load-fallback", "tinyasr") }
        } finally {
            s.cancel()
        }
    }

    @Test
    fun `no other installed engine - the honest no-model failure`() = runTest {
        stageTinyasrPack(filesDir, "en-es-it-pt")
        coEvery { backendManager.setActiveBackend(eq("tinyasr"), any(), any()) } answers {
            loadedBackendIds += "tinyasr"
            Result.failure(TranscriptionException.ModelLoadError(
                "TinyASR engine unavailable on this ABI"))
        }

        val s = scope()
        try {
            val result = s.runAudio("load-nofallback")
            val error = result.exceptionOrNull()
            assertTrue("the no-model class must surface (got $error)",
                error is TranscriptionException.NotInitialized)
            assertEquals("only the failed engine was asked (ids=$loadedBackendIds)",
                listOf("tinyasr"), loadedBackendIds)
        } finally {
            s.cancel()
        }
    }

    // ---- 1b: the set-aside pack never reloads; the fallback serves ----

    @Test
    fun `a set-aside saved pack auto-falls onto another installed pack`() = runTest {
        val enDir = stageTinyasrPack(filesDir, "en-es-it-pt")
        stageTinyasrPack(filesDir, "zh")
        TinyAsrPackQuarantine.quarantine(context, enDir.absolutePath)

        val s = scope()
        try {
            val result = s.runAudio("auto-aside")
            assertTrue("the note must deliver (got ${result.exceptionOrNull()})", result.isSuccess)
            assertEquals("auto resolved onto the pack that may still load (dirs=$loadedDirs)",
                listOf("tinyasr-zh"), loadedDirs)
        } finally {
            s.cancel()
        }
    }

    // TASK-1409 B2-fix (rule 2): the OLD verdict here ("a set-aside
    // covering pack answers the download offer") consecrated the defect:
    // an INSTALLED pack is never "not installed", and the note died with
    // a download command instead of the fallback or the honest error.

    @Test
    fun `a set-aside covering pack with a covering fallback serves the note there`() = runTest {
        val frDeDir = stageTinyasrPack(filesDir, "fr-de")
        TinyAsrPackQuarantine.quarantine(context, frDeDir.absolutePath)
        stageFallbackEngine()
        every { preferencesManager.transcriptionLanguage } returns flowOf("de")

        val s = scope()
        try {
            val result = s.runAudio("pin-aside")
            assertTrue("the note must deliver on the fallback (got ${result.exceptionOrNull()})",
                result.isSuccess)
            assertEquals("tinyasr never reloaded; the fallback did (ids=$loadedBackendIds)",
                listOf("sherpa-onnx"), loadedBackendIds)
            coVerify { logDao.setEngineFallbackFrom("pin-aside", "tinyasr") }
        } finally {
            s.cancel()
        }
    }

    @Test
    fun `a set-aside covering pack with no covering fallback answers the honest error`() = runTest {
        val frDeDir = stageTinyasrPack(filesDir, "fr-de")
        TinyAsrPackQuarantine.quarantine(context, frDeDir.absolutePath)
        every { preferencesManager.transcriptionLanguage } returns flowOf("de")

        val s = scope()
        try {
            val result = s.runAudio("pin-aside-none")
            val error = result.exceptionOrNull()
            // de is covered ONLY by the set-aside pack and no installed
            // engine covers it: the typed honest verdict, never the
            // download offer for an installed pack.
            assertTrue("the honest set-aside error, got $error",
                error is TranscriptionException.TinyAsrCrashUnrecoverable)
            assertEquals(frDeDir.absolutePath,
                (error as TranscriptionException.TinyAsrCrashUnrecoverable).packDir)
            assertEquals("de", error.language)
            assertTrue("no load may reach the engine (ids=$loadedBackendIds)",
                loadedBackendIds.isEmpty())
        } finally {
            s.cancel()
        }
    }

    // ---- 1b: the quarantined resume converts to a fresh fallback run ----

    @Test
    fun `a parked session on a set-aside pack reruns fresh on a working engine`() = runTest {
        val enDir = stageTinyasrPack(filesDir, "en-es-it-pt")
        TinyAsrPackQuarantine.quarantine(context, enDir.absolutePath)
        stageFallbackEngine()
        val audioFile = File(temporaryFolder.root, "resume.wav")
        audioFile.writeBytes(byteArrayOf(1, 2, 3, 4))
        coEvery { logDao.getByTaskId("resume-aside") } returns
            com.antivocale.app.data.local.LogEntity(
                id = "1", timestamp = 0L, taskId = "resume-aside",
                type = "AUDIO", status = "PAUSED", prompt = "")
        sessionDao.upsertSession(TranscriptionSessionEntity(
            taskId = "resume-aside",
            filePath = audioFile.absolutePath,
            fileSizeBytes = audioFile.length(), fileMtimeMs = audioFile.lastModified(),
            backendId = "tinyasr", modelPath = enDir.absolutePath,
            source = "share", state = TranscriptionSessionEntity.STATE_PAUSED_USER,
            createdAtMs = 1L, updatedAtMs = 1L,
        ))

        val s = scope()
        try {
            val result = orchestrator.processRequest(
                taskId = "resume-aside",
                requestType = "audio",
                filePath = audioFile.absolutePath,
                overrides = RequestOverrides(
                    source = "share", sourcePackage = "org.telegram.messenger",
                    backendOverride = "tinyasr",
                    tinyasrPackDir = enDir.absolutePath),
                queuePosition = 1, queueTotal = 1,
                context = context, cacheDir = temporaryFolder.root,
                listener = listener, coroutineScope = s)
            assertTrue("the resumed note must deliver fresh (got ${result.exceptionOrNull()})",
                result.isSuccess)
            assertEquals("the conversion never loaded tinyasr, the rerun loaded the fallback " +
                "(ids=$loadedBackendIds)", listOf("sherpa-onnx"), loadedBackendIds)
            assertEquals("the unusable session is gone",
                null, sessionDao.getSession("resume-aside"))
            coVerify { logDao.setEngineFallbackFrom("resume-aside", "tinyasr") }
        } finally {
            s.cancel()
        }
    }

    @Test
    fun `a parked session with no working engine keeps the text and answers no-model`() = runTest {
        val enDir = stageTinyasrPack(filesDir, "en-es-it-pt")
        TinyAsrPackQuarantine.quarantine(context, enDir.absolutePath)
        val audioFile = File(temporaryFolder.root, "resume-none.wav")
        audioFile.writeBytes(byteArrayOf(1, 2, 3, 4))
        coEvery { logDao.getByTaskId("resume-none") } returns
            com.antivocale.app.data.local.LogEntity(
                id = "1", timestamp = 0L, taskId = "resume-none",
                type = "AUDIO", status = "PAUSED", prompt = "",
                filePath = audioFile.absolutePath, result = "testo parcheggiato")
        sessionDao.upsertSession(TranscriptionSessionEntity(
            taskId = "resume-none",
            filePath = audioFile.absolutePath,
            fileSizeBytes = audioFile.length(), fileMtimeMs = audioFile.lastModified(),
            backendId = "tinyasr", modelPath = enDir.absolutePath,
            source = "share", state = TranscriptionSessionEntity.STATE_PAUSED_USER,
            createdAtMs = 1L, updatedAtMs = 1L,
        ))

        val s = scope()
        try {
            val result = orchestrator.processRequest(
                taskId = "resume-none",
                requestType = "audio",
                filePath = audioFile.absolutePath,
                overrides = RequestOverrides(
                    source = "share", sourcePackage = "org.telegram.messenger",
                    backendOverride = "tinyasr",
                    tinyasrPackDir = enDir.absolutePath),
                queuePosition = 1, queueTotal = 1,
                context = context, cacheDir = temporaryFolder.root,
                listener = listener, coroutineScope = s)
            // TASK-1409 B2-fix (rule 3): the session stays RESTORABLE
            // (no close, no delete) and the row carries the typed honest
            // error, not the old wired English close-as-partial.
            val error = result.exceptionOrNull()
            assertTrue("the honest set-aside error, got $error",
                error is TranscriptionException.TinyAsrCrashUnrecoverable)
            assertEquals("the parked session stays restorable",
                "resume-none", sessionDao.getSession("resume-none")?.taskId)
        } finally {
            s.cancel()
        }
    }

    @Test
    fun `a resumable session never rides the engine-fallback rerun cross-engine`() = runTest {
        // Code review round (criterion 3): the LOAD arm (not the
        // quarantined-resume arm) with a resumable session frozen on
        // tinyasr must not let the rerun resume the stint's tail on
        // another engine: the session is closed and the file re-runs
        // fresh, the same rule the quarantined arm follows.
        val enDir = stageTinyasrPack(filesDir, "en-es-it-pt")
        stageFallbackEngine()
        val audioFile = File(temporaryFolder.root, "resume-load.wav")
        audioFile.writeBytes(byteArrayOf(1, 2, 3, 4))
        coEvery { logDao.getByTaskId("resume-load") } returns
            com.antivocale.app.data.local.LogEntity(
                id = "1", timestamp = 0L, taskId = "resume-load",
                type = "AUDIO", status = "PAUSED", prompt = "")
        sessionDao.upsertSession(TranscriptionSessionEntity(
            taskId = "resume-load",
            filePath = audioFile.absolutePath,
            fileSizeBytes = audioFile.length(), fileMtimeMs = audioFile.lastModified(),
            backendId = "tinyasr", modelPath = enDir.absolutePath,
            source = "share", state = TranscriptionSessionEntity.STATE_PAUSED_USER,
            createdAtMs = 1L, updatedAtMs = 1L,
        ))
        // The tinyasr load FAILS without any quarantine (a plain engine
        // refusal): the load arm fires.
        coEvery { backendManager.setActiveBackend(eq("tinyasr"), any(), any()) } answers {
            loadedBackendIds += "tinyasr"
            Result.failure(TranscriptionException.ModelLoadError(
                "TinyASR engine unavailable on this ABI"))
        }

        val s = scope()
        try {
            val result = orchestrator.processRequest(
                taskId = "resume-load",
                requestType = "audio",
                filePath = audioFile.absolutePath,
                overrides = RequestOverrides(
                    source = "share", sourcePackage = "org.telegram.messenger",
                    backendOverride = "tinyasr",
                    tinyasrPackDir = enDir.absolutePath),
                queuePosition = 1, queueTotal = 1,
                context = context, cacheDir = temporaryFolder.root,
                listener = listener, coroutineScope = s)
            assertTrue("the note must deliver fresh (got ${result.exceptionOrNull()})",
                result.isSuccess)
            assertEquals("the rerun loaded the fallback, never a tinyasr resume " +
                "(ids=$loadedBackendIds)", listOf("tinyasr", "sherpa-onnx"), loadedBackendIds)
            assertEquals("the frozen session is closed",
                null, sessionDao.getSession("resume-load"))
            coVerify { logDao.setEngineFallbackFrom("resume-load", "tinyasr") }
        } finally {
            s.cancel()
        }
    }
}
