package com.antivocale.app.transcription

import android.content.Context
import android.content.SharedPreferences
import com.antivocale.app.R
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
    /** The tinyasr saved-path holder the persistence assertions read. */
    private lateinit var savedPathFlow: kotlinx.coroutines.flow.MutableStateFlow<String>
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
        savedPathFlow = stubTinyAsrSavedPathStore()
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
        // TASK-1409 close: the funnel is OFF in production until TASK-1418;
        // pin that default on the freshly built orchestrator, then opt this
        // file's arms ON so they keep proving the fallback contract itself.
        assertTrue("engineFallbackEnabled must default to OFF in production",
            !orchestrator.engineFallbackEnabled)
        orchestrator.engineFallbackEnabled = true
    }

    /** Stages the app-default engine's declared default variant as an
     *  installed dir (the shared staging convention). */
    private fun stageFallbackEngine(): File {
        val dir = stageCatalogVariant(filesDir, "sherpa-onnx")
        every { preferencesManager.sherpaModelPath("sherpa-onnx") } returns flowOf(dir.absolutePath)
        return dir
    }

    /**
     * TASK-1409 B2-fix2: the emulator-case fixture layer. The gate hears
     * the AUDIO (its answer is the caller's, never a fixed "en"), the
     * active backend follows the LAST successful load per id, and every
     * candidate engine is a DISTINCT stub answering its own text. The
     * recording listener sees the order the funnel stamps vs delivers.
     */
    private class RecordingListener : com.antivocale.app.service.TranscriptionListener {
        val events = mutableListOf<String>()
        var reassignedTo: String? = null
        /** TASK-1409 close (review point 4): the error-surface flags and
         * message the set-aside mapping must drive (the notification's
         * Models action keys on isSetAsideError). */
        var lastSetAsideError: Boolean? = null
        var lastErrorMessage: String? = null
        override fun onStatusUpdate(message: String) {}
        override fun onInterimResult(
            contentText: String, bigText: String, subText: String,
            chunkIndex: Int, chunkText: String?, totalChunks: Int,
        ) {}
        override fun onSuccess(
            taskId: String, resultText: String, isShareRequest: Boolean,
            sourcePackage: String?, durationMs: Long, confidence: Float?,
            detectedLanguage: String?, isPartial: Boolean, failedChunkCount: Int,
            streamedWithoutVad: Boolean, segments: List<TimedSegment>,
            refinementOutcome: String?, repetitionSuspected: Boolean,
        ) { events += "success:$taskId" }
        override fun onError(
            taskId: String, errorCode: String, errorMessage: String,
            isShareRequest: Boolean, isNoModelError: Boolean, durationMs: Long,
            isMemoryFailure: Boolean, isDecodeError: Boolean, noSpeech: Boolean,
            isDownloadOfferError: Boolean, isSetAsideError: Boolean,
        ) {
            events += "error:$taskId:$errorCode"
            lastSetAsideError = isSetAsideError
            lastErrorMessage = errorMessage
        }
        override fun onProgress(
            contentText: String, progressPercent: Int, etaText: String,
            durationSeconds: Int, startTimeMillis: Long, queuedCount: Int,
        ) {}
        override fun onIndeterminateProgress(message: String) {}
        override fun onTaskIdReassigned(fromTaskId: String, toTaskId: String) {
            reassignedTo = toTaskId
            events += "reassigned:$fromTaskId->$toTaskId"
        }
    }

    /** The per-id backend map + follower stubs; returns the event list the
     * engine-fallback stamp writes append to (order vs the listener's).
     * The per-call decode stubs answer the text ONCE (the FIRST call) and
     * blank afterwards, so a multi-chunk run assembles exactly one copy
     * of the candidate's text; [tinyasrFailure] (when set) makes the
     * tinyasr stub's FIRST decode answer the failure instead, the whole-
     * file arm's RETURNED-decode shape. */
    private fun wirePerIdBackends(
        texts: Map<String, String> = emptyMap(),
        tinyasrFailure: Throwable? = null,
    ): MutableList<String> {
        val events = mutableListOf<String>()
        val current = java.util.concurrent.atomic.AtomicReference(BuiltInBackendIds.TINYASR)
        val byId = mutableMapOf<String, TranscriptionBackend>()
        // The warm-resident dance the base fixture documents: the tinyasr
        // stub answers a STALE path so the residency rule enters the load
        // dispatch, and the path FOLLOWS every successful load.
        val lastTinyasrDir = java.util.concurrent.atomic.AtomicReference("/models/tinyasr-stale-resident")
        fun register(id: String, text: String?) {
            val stub = stubStreamingBackend(id, id)
            if (id == BuiltInBackendIds.TINYASR) {
                every { stub.fileLanguageGate } returns gate
                every { stub.getModelPath() } answers { lastTinyasrDir.get() }
            }
            if (text != null) {
                val served = java.util.concurrent.atomic.AtomicBoolean(false)
                fun answer(): Result<TranscriptionResult> {
                    val first = !served.getAndSet(true)
                    return when {
                        first && id == BuiltInBackendIds.TINYASR && tinyasrFailure != null ->
                            Result.failure(tinyasrFailure!!)
                        first -> Result.success(TranscriptionResult(text = text))
                        else -> Result.success(TranscriptionResult(text = ""))
                    }
                }
                coEvery { stub.transcribeAudio(any(), any(), any()) } answers { answer() }
                coEvery { stub.transcribeAudioStreaming(any(), any(), any(), any()) } answers { answer() }
            }
            byId[id] = stub
        }
        register(BuiltInBackendIds.TINYASR, texts[BuiltInBackendIds.TINYASR])
        texts.forEach { (id, text) ->
            if (id != BuiltInBackendIds.TINYASR) register(id, text)
        }
        every { backendManager.hasActiveBackend() } returns true
        every { backendManager.getActiveBackend() } answers { byId[current.get()] }
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } answers {
            val id = firstArg<String>()
            loadedBackendIds += id
            when (val cfg = thirdArg<BackendConfig>()) {
                is BackendConfig.TinyAsrConfig -> {
                    loadedDirs += File(File(cfg.asrPath).parent).name
                    lastTinyasrDir.set(File(File(cfg.asrPath).parent).absolutePath)
                }
                else -> Unit
            }
            current.set(id)
            Result.success(Unit)
        }
        coEvery { logDao.setEngineFallbackFrom(any(), any()) } coAnswers {
            events += "stamp:${firstArg<String>()}:${secondArg<String>()}"
            Unit
        }
        return events
    }

    private suspend fun CoroutineScope.runAudio(
        taskId: String = "fallback-run",
        listenerOverride: com.antivocale.app.service.TranscriptionListener = listener,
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
            context = context,
            cacheDir = temporaryFolder.root,
            listener = listenerOverride,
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
        savedPathFlow.value = enDir.absolutePath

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
    fun `with the fallback switch at its OFF default the set-aside run fails honestly and never restarts`() = runTest {
        // TASK-1409 close: the production default. The same fixture as the
        // covering twin above, but the switch keeps its OFF default: the run
        // must end on the set-aside failure (the Models action, the
        // localized row copy) and the covering engine must stay untouched.
        orchestrator.engineFallbackEnabled = false
        val frDeDir = stageTinyasrPack(filesDir, "fr-de")
        TinyAsrPackQuarantine.quarantine(context, frDeDir.absolutePath)
        stageFallbackEngine()
        every { preferencesManager.transcriptionLanguage } returns flowOf("de")
        val rowErrors = mutableListOf<String>()
        coEvery { logDao.closeAsError(any(), any(), any()) } coAnswers {
            rowErrors += secondArg<String>()
            1
        }

        val s = scope()
        try {
            val recording = RecordingListener()
            val result = s.runAudio("aside-off", recording)
            val error = result.exceptionOrNull()
            assertTrue("the set-aside verdict surfaces (got $error)",
                error is TranscriptionException.TinyAsrCrashUnrecoverable)
            assertEquals(frDeDir.absolutePath,
                (error as TranscriptionException.TinyAsrCrashUnrecoverable).packDir)
            assertEquals("de", error.language)
            assertEquals("the notification carries the set-aside action",
                true, recording.lastSetAsideError)
            assertTrue("the row carries the localized copy (rows=$rowErrors)",
                rowErrors.any { it.contains("str:${R.string.tinyasr_pack_set_aside}") })
            assertTrue("no engine may load: the covering engine stays untouched " +
                "(ids=$loadedBackendIds)", loadedBackendIds.isEmpty())
            coVerify(exactly = 0) { logDao.setEngineFallbackFrom(any(), any()) }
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

    // ---- TASK-1409 close (review point 1): the saved-path repair never
    // hands a set-aside pack back the load the deletion created ----

    /** The setActiveBackend shape the close-round heal tests share: every
     *  dir loads except [failDir], which fails with [error] (the
     *  TinyAsrPackTest failLoadOn convention, this file's recorders). */
    private fun failLoadOn(failDir: File, error: TranscriptionException) {
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } coAnswers {
            loadedBackendIds += firstArg<String>()
            val dir = File(File((thirdArg<BackendConfig>() as BackendConfig.TinyAsrConfig)
                .asrPath).parent).absolutePath
            if (dir == failDir.absolutePath) {
                Result.failure(error)
            } else {
                loadedDirs += File(dir).name
                Result.success(Unit)
            }
        }
    }

    @Test
    fun `the saved-path repair never loads a set-aside pack when nothing else remains`() = runTest {
        // The emulator two-pack case: en-es-it-pt set aside, zh the corrupt
        // substitute the saved slot names. The heal deletes zh and the ONLY
        // remaining installed pack is the quarantined one: the load must
        // refuse it, never decode on it.
        val enDir = stageTinyasrPack(filesDir, "en-es-it-pt")
        TinyAsrPackQuarantine.quarantine(context, enDir.absolutePath)
        val zhDir = stageTinyasrPack(filesDir, "zh")
        savedPathFlow.value = zhDir.absolutePath
        failLoadOn(zhDir, TranscriptionException.CorruptModelFiles("corrupt substitute (test)"))

        val s = scope()
        try {
            val result = s.runAudio("heal-aside-only")
            val error = result.exceptionOrNull()
            assertTrue("the honest set-aside verdict, got $error",
                error is TranscriptionException.TinyAsrCrashUnrecoverable)
            assertEquals("the quarantined pack's dir",
                enDir.absolutePath,
                (error as TranscriptionException.TinyAsrCrashUnrecoverable).packDir)
            assertTrue("no load may reach the set-aside pack (dirs=$loadedDirs)",
                loadedDirs.isEmpty())
            assertTrue("the corrupt substitute was removed for the re-download",
                !zhDir.isDirectory)
        } finally {
            s.cancel()
        }
    }

    @Test
    fun `the heal's sibling skips a set-aside pack and lands on a healthy one`() = runTest {
        // fr-de (saved) corrupt, en-es-it-pt installed but set aside, zh
        // healthy: the sibling the heal saves and retries must be zh, never
        // the quarantined catalog-first pack the unfiltered walk returns.
        val enDir = stageTinyasrPack(filesDir, "en-es-it-pt")
        TinyAsrPackQuarantine.quarantine(context, enDir.absolutePath)
        val zhDir = stageTinyasrPack(filesDir, "zh")
        val frDir = stageTinyasrPack(filesDir, "fr-de")
        savedPathFlow.value = frDir.absolutePath
        failLoadOn(frDir, TranscriptionException.CorruptModelFiles("corrupt saved pack (test)"))

        val s = scope()
        try {
            val result = s.runAudio("heal-sibling")
            assertTrue("the note must deliver on the healthy sibling (got ${result.exceptionOrNull()})",
                result.isSuccess)
            assertEquals("the heal retried on zh, never the set-aside pack (dirs=$loadedDirs)",
                listOf("tinyasr-zh"), loadedDirs)
            assertEquals("the saved slot moved onto the healthy sibling",
                zhDir.absolutePath, savedPathFlow.value)
            assertTrue("the set-aside pack stays on disk", enDir.isDirectory)
        } finally {
            s.cancel()
        }
    }

    // ---- 1b: the quarantined resume converts to a fresh fallback run ----

    @Test
    fun `a parked session on a set-aside pack reruns fresh on a working engine`() = runTest {
        val enDir = stageTinyasrPack(filesDir, "en-es-it-pt")
        TinyAsrPackQuarantine.quarantine(context, enDir.absolutePath)
        savedPathFlow.value = enDir.absolutePath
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
            // B2-fix2: the frozen pack's set-aside guard refuses BEFORE any
            // activation (no tinyasr load attempt reaches the manager) and
            // the FUNNEL reruns on the fallback.
            assertEquals("only the rerun's fallback load is on the record " +
                "(ids=$loadedBackendIds)", listOf("sherpa-onnx"), loadedBackendIds)
            assertEquals("the unusable session is gone",
                null, sessionDao.getSession("resume-aside"))
            coVerify { logDao.setEngineFallbackFrom(match { it.startsWith(TranscriptionOrchestrator.FALLBACK_RERUN_ID_PREFIX) }, "tinyasr") }
        } finally {
            s.cancel()
        }
    }

    @Test
    fun `a parked session with no working engine keeps the text and answers no-model`() = runTest {
        val enDir = stageTinyasrPack(filesDir, "en-es-it-pt")
        TinyAsrPackQuarantine.quarantine(context, enDir.absolutePath)
        savedPathFlow.value = enDir.absolutePath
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
        } finally {
            s.cancel()
        }
    }

    // ---- TASK-1409 B2-fix2: the funnel owns every fallback decision ----

    @Test
    fun `a set-aside covering pack reruns the heard-language note on a distinct engine through the funnel`() = runTest {
        // The emulator case, verbatim: the en-es-it-pt pack set aside, the
        // el pack installed and loaded, the gate hearing ITALIAN off the
        // audio (never a fixed answer), two healthy engines with DISTINCT
        // backends answering distinct texts.
        val itDir = stageTinyasrPack(filesDir, "en-es-it-pt")
        TinyAsrPackQuarantine.quarantine(context, itDir.absolutePath)
        savedPathFlow.value = itDir.absolutePath
        stageTinyasrPack(filesDir, "el")
        val whisperDir = stageCatalogVariant(filesDir, "whisper", "small")
        every { preferencesManager.sherpaModelPath("whisper") } returns flowOf(whisperDir.absolutePath)
        val parakeetDir = stageCatalogVariant(filesDir, "sherpa-onnx")
        every { preferencesManager.sherpaModelPath("sherpa-onnx") } returns flowOf(parakeetDir.absolutePath)
        // Pad whisper past 3 MB so the walk's size order puts parakeet
        // first deterministically (the staged dirs are far below the
        // megabyte floor otherwise, and the registry tie would own it).
        File(whisperDir, whisperDir.listFiles()!!.first().name)
            .appendBytes(ByteArray(3 * 1024 * 1024))
        val events = wirePerIdBackends(mapOf(
            "whisper" to "testo whisper small",
            "sherpa-onnx" to "testo parakeet"))
        gate.decideAnswer = Result.failure(
            TranscriptionException.LanguageNotAvailable("it", listOf("el")))
        every { preferencesManager.progressiveTranscription } returns flowOf(true)
        stubPreprocessing(
            chunks = listOf(FloatArray(1000) { 1f }, FloatArray(1000) { 1f }),
            totalDurationSeconds = 90.0,
            isVadSegmented = true,
        )

        val s = scope()
        try {
            val recording = RecordingListener()
            val result = s.runAudio("funnel-run", recording)
            assertTrue("the note must deliver on the fallback (got ${result.exceptionOrNull()})",
                result.isSuccess)
            assertEquals("the candidate's own text delivers", "testo parakeet", result.getOrThrow())
            assertEquals("tinyasr loaded el, then the rerun loaded parakeet (ids=$loadedBackendIds)",
                listOf("tinyasr", "sherpa-onnx"), loadedBackendIds)
            assertEquals("auto resolved onto el while the saved pack is set aside (dirs=$loadedDirs)",
                listOf("tinyasr-el"), loadedDirs)
            assertEquals(
                "the stamp lands BEFORE the listener hears success (events=${recording.events + events})",
                listOf("stamp:funnel-run:tinyasr", "success:funnel-run"),
                events + recording.events)
            assertEquals("the saved choice stays on the set-aside pack",
                itDir.absolutePath, savedPathFlow.value)
        } finally {
            s.cancel()
        }
    }

    @Test
    fun `a native error RETURNED by the decode reaches the funnel and reruns the note`() = runTest {
        val itDir = stageTinyasrPack(filesDir, "en-es-it-pt")
        TinyAsrPackQuarantine.quarantine(context, itDir.absolutePath)
        savedPathFlow.value = itDir.absolutePath
        stageTinyasrPack(filesDir, "el")
        val whisperDir = stageCatalogVariant(filesDir, "whisper", "small")
        every { preferencesManager.sherpaModelPath("whisper") } returns flowOf(whisperDir.absolutePath)
        val events = wirePerIdBackends(
            texts = mapOf(
                BuiltInBackendIds.TINYASR to "testo el",
                "whisper" to "testo whisper small"),
            tinyasrFailure = TranscriptionException.NativeError("TinyASR push failed"))
        // The whole-file arm: the decode RETURNS the native refusal (no
        // throw, no gate), exactly the unreachable arm the old decode
        // catch waited on.
        stubPreprocessing(
            chunks = listOf(FloatArray(1000) { 1f }),
            totalDurationSeconds = 90.0,
            isVadSegmented = true,
        )

        val s = scope()
        try {
            val recording = RecordingListener()
            val result = s.runAudio("native-returned", recording)
            assertTrue("the note must deliver (got ${result.exceptionOrNull()})", result.isSuccess)
            assertEquals("the whisper text delivers (ids=$loadedBackendIds)",
                "testo whisper small", result.getOrThrow())
            assertEquals(listOf("stamp:native-returned:tinyasr", "success:native-returned"),
                events + recording.events)
        } finally {
            s.cancel()
        }
    }

    @Test
    fun `the queue advances when the first candidate's load fails for memory`() = runTest {
        val itDir = stageTinyasrPack(filesDir, "en-es-it-pt")
        TinyAsrPackQuarantine.quarantine(context, itDir.absolutePath)
        savedPathFlow.value = itDir.absolutePath
        stageTinyasrPack(filesDir, "el")
        val whisperDir = stageCatalogVariant(filesDir, "whisper", "small")
        every { preferencesManager.sherpaModelPath("whisper") } returns flowOf(whisperDir.absolutePath)
        val parakeetDir = stageCatalogVariant(filesDir, "sherpa-onnx")
        every { preferencesManager.sherpaModelPath("sherpa-onnx") } returns flowOf(parakeetDir.absolutePath)
        wirePerIdBackends(mapOf(
            "whisper" to "testo whisper small",
            "sherpa-onnx" to "testo parakeet"))
        // parakeet is the first candidate (the registry tie owns the
        // staged dirs' sub-megabyte sizes); its load is refused by the
        // memory pre-flight class: ANY load failure advances the queue.
        coEvery { backendManager.setActiveBackend(eq("sherpa-onnx"), any(), any()) } answers {
            loadedBackendIds += "sherpa-onnx"
            Result.failure(TranscriptionException.InsufficientMemory(
                "not enough RAM", MemoryRefusalGate.LOAD_PREFLIGHT))
        }
        gate.decideAnswer = Result.failure(
            TranscriptionException.LanguageNotAvailable("it", listOf("el")))
        every { preferencesManager.progressiveTranscription } returns flowOf(true)
        stubPreprocessing(
            chunks = listOf(FloatArray(1000) { 1f }, FloatArray(1000) { 1f }),
            totalDurationSeconds = 90.0,
            isVadSegmented = true,
        )

        val s = scope()
        try {
            val result = s.runAudio("memory-advance")
            assertTrue("the second candidate serves (got ${result.exceptionOrNull()})", result.isSuccess)
            assertEquals("testo whisper small", result.getOrThrow())
            assertEquals("tinyasr, the refused parakeet, then whisper (ids=$loadedBackendIds)",
                listOf("tinyasr", "sherpa-onnx", "whisper"), loadedBackendIds)
        } finally {
            s.cancel()
        }
    }

    @Test
    fun `a below-threshold verdict whose only covering pack is set aside never decodes the default language`() = runTest {
        val itDir = stageTinyasrPack(filesDir, "en-es-it-pt")
        TinyAsrPackQuarantine.quarantine(context, itDir.absolutePath)
        savedPathFlow.value = itDir.absolutePath
        stageTinyasrPack(filesDir, "el")
        val whisperDir = stageCatalogVariant(filesDir, "whisper", "small")
        every { preferencesManager.sherpaModelPath("whisper") } returns flowOf(whisperDir.absolutePath)
        wirePerIdBackends(mapOf("whisper" to "testo whisper small"))
        gate.decideAnswer = Result.failure(
            TranscriptionException.LanguageNotAvailable("it", listOf("el"),
                belowThresholdVerdict = true))
        every { preferencesManager.progressiveTranscription } returns flowOf(true)
        stubPreprocessing(
            chunks = listOf(FloatArray(1000) { 1f }, FloatArray(1000) { 1f }),
            totalDurationSeconds = 90.0,
            isVadSegmented = true,
        )

        val s = scope()
        try {
            val result = s.runAudio("below-threshold")
            assertTrue("the funnel reruns instead of decoding Greek (got ${result.exceptionOrNull()})",
                result.isSuccess)
            assertEquals("testo whisper small", result.getOrThrow())
            assertTrue("no group may decode under the loaded pack's default (groups=${gate.groups})",
                gate.groups.isEmpty())
        } finally {
            s.cancel()
        }
    }

    @Test
    fun `a decode-phase set-aside refusal surfaces with the Models action and a clean row`() = runTest {
        // TASK-1409 close (review point 4): the two-pack emulator case with
        // NO covering engine: the el substitute decodes, the gate hears
        // Italian, the only covering pack is set aside. The refusal reaches
        // the FINAL funnel as PackQuarantined and must surface exactly like
        // handleLoadFailure's verdict: isSetAsideError true (the Models-tab
        // action) and the row carrying the localized copy, never the raw
        // English "Model load failed: ... <path>".
        val enDir = stageTinyasrPack(filesDir, "en-es-it-pt")
        TinyAsrPackQuarantine.quarantine(context, enDir.absolutePath)
        savedPathFlow.value = enDir.absolutePath
        stageTinyasrPack(filesDir, "el")
        wirePerIdBackends(texts = mapOf(BuiltInBackendIds.TINYASR to "testo el"))
        gate.decideAnswer = Result.failure(
            TranscriptionException.LanguageNotAvailable("it", listOf("el"),
                belowThresholdVerdict = true))
        every { preferencesManager.progressiveTranscription } returns flowOf(true)
        stubPreprocessing(
            chunks = listOf(FloatArray(1000) { 1f }, FloatArray(1000) { 1f }),
            totalDurationSeconds = 90.0,
            isVadSegmented = true,
        )
        val rowErrors = mutableListOf<String>()
        coEvery { logDao.closeAsError(any(), any(), any()) } coAnswers {
            rowErrors += secondArg<String>()
            1
        }

        val s = scope()
        try {
            val recording = RecordingListener()
            s.runAudio("aside-decode", recording)
            assertTrue("the listener heard the error (events=${recording.events})",
                recording.events.any { it.startsWith("error:aside-decode") })
            assertEquals("the notification carries the set-aside action",
                true, recording.lastSetAsideError)
            assertTrue("no raw English load-failure prefix on the row (rows=$rowErrors)",
                rowErrors.none { it.contains("Model load failed") })
            assertTrue("no pack path on the row (rows=$rowErrors)",
                rowErrors.none { it.contains(enDir.absolutePath) })
        } finally {
            s.cancel()
        }
    }

    @Test
    fun `a pin no pack covers answers the honest offer, never a SUCCESS`() = runTest {
        // Persian pin, only TinyASR installed, the fa pack NOT installed:
        // the honest typed refusal with its own surface; the funnel's
        // predicate does not fire (no set-aside covers fa).
        stageTinyasrPack(filesDir, "en-es-it-pt")
        every { preferencesManager.transcriptionLanguage } returns flowOf("fa")

        val s = scope()
        try {
            val result = s.runAudio("pin-fa")
            val error = result.exceptionOrNull()
            assertTrue("the honest offer, got $error",
                error is TranscriptionException.LanguagePackNotInstalled)
            assertEquals("fa", (error as TranscriptionException.LanguagePackNotInstalled).language)
            assertTrue("no engine may load (ids=$loadedBackendIds)", loadedBackendIds.isEmpty())
        } finally {
            s.cancel()
        }
    }

    @Test
    fun `the substitute pack of an auto run is not persisted while the saved pack is set aside`() = runTest {
        val enDir = stageTinyasrPack(filesDir, "en-es-it-pt")
        TinyAsrPackQuarantine.quarantine(context, enDir.absolutePath)
        savedPathFlow.value = enDir.absolutePath
        stageTinyasrPack(filesDir, "zh")
        val events = wirePerIdBackends(mapOf("tinyasr" to "testo el"))
        stubPreprocessing(
            chunks = listOf(FloatArray(1000) { 1f }),
            totalDurationSeconds = 90.0,
            isVadSegmented = true,
        )

        val s = scope()
        try {
            val result = s.runAudio("auto-substitute")
            assertTrue("the note delivers on the substitute pack (got ${result.exceptionOrNull()})",
                result.isSuccess)
            assertEquals("auto resolved onto zh (dirs=$loadedDirs)", listOf("tinyasr-zh"), loadedDirs)
            assertEquals("the saved slot still names the set-aside pack",
                enDir.absolutePath, savedPathFlow.value)
            assertEquals("no fallback stamp: tinyasr served the note itself",
                emptyList<String>(), events)
        } finally {
            s.cancel()
        }
    }

    @Test
    fun `an unresumable set-aside session parks its row PAUSED with the true error`() = runTest {
        val enDir = stageTinyasrPack(filesDir, "en-es-it-pt")
        TinyAsrPackQuarantine.quarantine(context, enDir.absolutePath)
        savedPathFlow.value = enDir.absolutePath
        val audioFile = File(temporaryFolder.root, "resume-paused.wav")
        audioFile.writeBytes(byteArrayOf(1, 2, 3, 4))
        coEvery { logDao.getByTaskId("resume-paused") } returns
            com.antivocale.app.data.local.LogEntity(
                id = "1", timestamp = 0L, taskId = "resume-paused",
                type = "AUDIO", status = "PAUSED", prompt = "",
                filePath = audioFile.absolutePath, result = "testo parcheggiato")
        sessionDao.upsertSession(TranscriptionSessionEntity(
            taskId = "resume-paused",
            filePath = audioFile.absolutePath,
            fileSizeBytes = audioFile.length(), fileMtimeMs = audioFile.lastModified(),
            backendId = "tinyasr", modelPath = enDir.absolutePath,
            source = "share", state = TranscriptionSessionEntity.STATE_PAUSED_USER,
            createdAtMs = 1L, updatedAtMs = 1L,
        ))

        val s = scope()
        try {
            val recording = RecordingListener()
            val result = orchestrator.processRequest(
                taskId = "resume-paused",
                requestType = "audio",
                filePath = audioFile.absolutePath,
                overrides = RequestOverrides(
                    source = "share", sourcePackage = "org.telegram.messenger",
                    backendOverride = "tinyasr",
                    tinyasrPackDir = enDir.absolutePath),
                queuePosition = 1, queueTotal = 1,
                context = context, cacheDir = temporaryFolder.root,
                listener = recording, coroutineScope = s)
            val error = result.exceptionOrNull()
            assertTrue("the honest set-aside error, got $error",
                error is TranscriptionException.TinyAsrCrashUnrecoverable)
            coVerify { logDao.parkProcessingAsPaused(eq("resume-paused"), any()) }
            assertEquals("the row parks with the true error, exactly one terminal",
                1, recording.events.count { it.startsWith("error:resume-paused") })
            assertEquals("the session stays restorable",
                "resume-paused", sessionDao.getSession("resume-paused")?.taskId)
        } finally {
            s.cancel()
        }
    }

    @Test
    fun `the rerun after a partial landing is born on a NEW task id`() = runTest {
        val enDir = stageTinyasrPack(filesDir, "en-es-it-pt")
        TinyAsrPackQuarantine.quarantine(context, enDir.absolutePath)
        savedPathFlow.value = enDir.absolutePath
        stageFallbackEngine()
        val audioFile = File(temporaryFolder.root, "resume-newid.wav")
        audioFile.writeBytes(byteArrayOf(1, 2, 3, 4))
        coEvery { logDao.getByTaskId("resume-newid") } returns
            com.antivocale.app.data.local.LogEntity(
                id = "1", timestamp = 0L, taskId = "resume-newid",
                type = "AUDIO", status = "PAUSED", prompt = "",
                filePath = audioFile.absolutePath, result = "testo parziale atterrato")
        sessionDao.upsertSession(TranscriptionSessionEntity(
            taskId = "resume-newid",
            filePath = audioFile.absolutePath,
            fileSizeBytes = audioFile.length(), fileMtimeMs = audioFile.lastModified(),
            backendId = "tinyasr", modelPath = enDir.absolutePath,
            source = "share", state = TranscriptionSessionEntity.STATE_PAUSED_USER,
            createdAtMs = 1L, updatedAtMs = 1L,
            languagePin = "en",
        ))
        val inserted = mutableListOf<com.antivocale.app.data.local.LogEntity>()
        coEvery { logDao.insert(any()) } coAnswers {
            inserted += firstArg<com.antivocale.app.data.local.LogEntity>(); Unit
        }
        val events = mutableListOf<String>()
        coEvery { logDao.setEngineFallbackFrom(any(), any()) } coAnswers {
            events += "stamp:${firstArg<String>()}"; Unit
        }
        coEvery { logDao.failNonTerminal(any(), any(), any()) } coAnswers {
            events += "closed:${firstArg<String>()}"; Unit
        }
        gate.decideAnswer = Result.success("en")

        val s = scope()
        try {
            val recording = RecordingListener()
            val result = orchestrator.processRequest(
                taskId = "resume-newid",
                requestType = "audio",
                filePath = audioFile.absolutePath,
                overrides = RequestOverrides(
                    source = "share", sourcePackage = "org.telegram.messenger",
                    backendOverride = "tinyasr",
                    tinyasrPackDir = enDir.absolutePath),
                queuePosition = 1, queueTotal = 1,
                context = context, cacheDir = temporaryFolder.root,
                listener = recording, coroutineScope = s)
            assertTrue("the rerun delivers (got ${result.exceptionOrNull()})", result.isSuccess)
            val newRow = inserted.singleOrNull { it.taskId != "resume-newid" }
            assertTrue("a NEW row is born for the rerun (inserted=${inserted.map { it.taskId }})",
                newRow != null)
            val rerunId = newRow!!.taskId
            assertTrue("the rerun id is a fresh fallback id ($rerunId)",
                rerunId.startsWith(TranscriptionOrchestrator.FALLBACK_RERUN_ID_PREFIX))
            assertEquals("the old row closes with the restart note",
                listOf("closed:resume-newid"), events.filter { it.startsWith("closed") })
            assertEquals("the fallback stamp lands on the RERUN row",
                listOf("stamp:$rerunId"), events.filter { it.startsWith("stamp") })
            assertEquals("the listener follows the rename",
                rerunId, recording.reassignedTo)
            assertEquals("the frozen session is gone once the landing held",
                null, sessionDao.getSession("resume-newid"))
        } finally {
            s.cancel()
        }
    }

    @Test
    fun `a failed partial landing keeps the session restorable`() = runTest {
        val enDir = stageTinyasrPack(filesDir, "en-es-it-pt")
        TinyAsrPackQuarantine.quarantine(context, enDir.absolutePath)
        savedPathFlow.value = enDir.absolutePath
        stageFallbackEngine()
        val audioFile = File(temporaryFolder.root, "resume-landing.wav")
        audioFile.writeBytes(byteArrayOf(1, 2, 3, 4))
        coEvery { logDao.getByTaskId("resume-landing") } returns
            com.antivocale.app.data.local.LogEntity(
                id = "1", timestamp = 0L, taskId = "resume-landing",
                type = "AUDIO", status = "PAUSED", prompt = "",
                filePath = audioFile.absolutePath, result = "testo parziale")
        sessionDao.upsertSession(TranscriptionSessionEntity(
            taskId = "resume-landing",
            filePath = audioFile.absolutePath,
            fileSizeBytes = audioFile.length(), fileMtimeMs = audioFile.lastModified(),
            backendId = "tinyasr", modelPath = enDir.absolutePath,
            source = "share", state = TranscriptionSessionEntity.STATE_PAUSED_USER,
            createdAtMs = 1L, updatedAtMs = 1L,
            languagePin = "en",
        ))
        // The assembled partial must be non-empty for the LANDING to be
        // the thing that fails: park one checkpointed chunk.
        (sessionDao as RecordingSessionDao).chunks["resume-landing"] = mutableListOf(
            com.antivocale.app.data.local.SessionChunkEntity(
                taskId = "resume-landing", startSample = 0L, endSample = 16000L,
                text = "testo parziale",
            ))
        // The landing store refuses: the saved text could not be written,
        // so the session must survive for a later manual Resume.
        coEvery { transcriptTextStore.landFullInterim(any(), any()) } throws
            java.io.IOException("disk full")
        gate.decideAnswer = Result.success("en")

        val s = scope()
        try {
            val result = orchestrator.processRequest(
                taskId = "resume-landing",
                requestType = "audio",
                filePath = audioFile.absolutePath,
                overrides = RequestOverrides(
                    source = "share", sourcePackage = "org.telegram.messenger",
                    backendOverride = "tinyasr",
                    tinyasrPackDir = enDir.absolutePath),
                queuePosition = 1, queueTotal = 1,
                context = context, cacheDir = temporaryFolder.root,
                listener = listener, coroutineScope = s)
            assertTrue("the rerun still delivers (got ${result.exceptionOrNull()})", result.isSuccess)
            assertEquals("a failed landing keeps the session restorable",
                "resume-landing", sessionDao.getSession("resume-landing")?.taskId)
        } finally {
            s.cancel()
        }
    }

    @Test
    fun `an unknown language walks only genuinely multilingual engines`() = runTest {
        val gigaamDir = stageCatalogVariant(filesDir, "gigaam")
        every { preferencesManager.sherpaModelPath("gigaam") } returns flowOf(gigaamDir.absolutePath)
        val parakeetDir = stageCatalogVariant(filesDir, "sherpa-onnx")
        every { preferencesManager.sherpaModelPath("sherpa-onnx") } returns flowOf(parakeetDir.absolutePath)

        val candidates = orchestrator.pickTinyAsrFallbackCandidates(context, null)
        assertEquals("only the multilingual engine qualifies (got $candidates)",
            listOf("sherpa-onnx"), candidates)
    }

    @Test
    fun `the candidate order follows the real dir size and flips when the data changes`() = runTest {
        val whisperDir = stageCatalogVariant(filesDir, "whisper", "small")
        every { preferencesManager.sherpaModelPath("whisper") } returns flowOf(whisperDir.absolutePath)
        val parakeetDir = stageCatalogVariant(filesDir, "sherpa-onnx")
        every { preferencesManager.sherpaModelPath("sherpa-onnx") } returns flowOf(parakeetDir.absolutePath)

        val before = orchestrator.pickTinyAsrFallbackCandidates(context, "it")
        // The staged dirs sit far below the walk's megabyte floor, so the
        // registry's stable tie owns the order; the REAL byte walk flips
        // it once one footprint crosses the floor.
        assertEquals(listOf("sherpa-onnx", "whisper"), before)

        File(parakeetDir, parakeetDir.listFiles()!!.first().name)
            .appendBytes(ByteArray(3 * 1024 * 1024))
        val after = orchestrator.pickTinyAsrFallbackCandidates(context, "it")
        assertEquals("the size flip reorders the walk", listOf("whisper", "sherpa-onnx"), after)
    }

    @Test
    fun `the candidate order follows the measured wer when the accuracy data names the variant`() = runTest {
        val whisperDir = stageCatalogVariant(filesDir, "whisper", "small")
        every { preferencesManager.sherpaModelPath("whisper") } returns flowOf(whisperDir.absolutePath)
        val parakeetDir = stageCatalogVariant(filesDir, "sherpa-onnx")
        every { preferencesManager.sherpaModelPath("sherpa-onnx") } returns flowOf(parakeetDir.absolutePath)
        fun stubAccuracy(whisperWer: Double, parakeetWer: Double) {
            // The asset's real shape: an object carrying the measurements
            // array (the rows key on the model id and the VARIANT dirName,
            // exactly the two reads the walk fixed).
            val json = """
                {"measurements": [
                  {"modelId":"whisper","variant":"sherpa-onnx-whisper-small","language":"it","metric":"WER","value":$whisperWer},
                  {"modelId":"sherpa-onnx","variant":"parakeet-tdt-0.6b-v3-int8","language":"it","metric":"WER","value":$parakeetWer}
                ]}
            """.trimIndent()
            val assets = io.mockk.mockk<android.content.res.AssetManager>(relaxed = true)
            every { assets.open(any<String>()) } returns java.io.ByteArrayInputStream(json.toByteArray())
            every { context.assets } returns assets
            val field = com.antivocale.app.data.ModelAccuracy::class.java
                .getDeclaredField("cached")
            field.isAccessible = true
            field.set(null, null)
        }

        try {
            stubAccuracy(whisperWer = 9.0, parakeetWer = 4.0)
            assertEquals("parakeet measures better for it",
                listOf("sherpa-onnx", "whisper"),
                orchestrator.pickTinyAsrFallbackCandidates(context, "it"))
            stubAccuracy(whisperWer = 2.0, parakeetWer = 8.0)
            assertEquals("the accuracy flip reorders the walk",
                listOf("whisper", "sherpa-onnx"),
                orchestrator.pickTinyAsrFallbackCandidates(context, "it"))
        } finally {
            val field = com.antivocale.app.data.ModelAccuracy::class.java
                .getDeclaredField("cached")
            field.isAccessible = true
            field.set(null, null)
        }
    }
}
