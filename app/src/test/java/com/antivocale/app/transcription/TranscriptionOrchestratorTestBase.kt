package com.antivocale.app.transcription

import java.io.File
import com.antivocale.app.testing.RepoFiles
import com.antivocale.app.audio.AudioPreprocessor
import com.antivocale.app.data.ExternalModelRecord
import com.antivocale.app.data.ExternalModelSource
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.data.FilePin
import com.antivocale.app.data.ModelFamily
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.TranscriptionCalibrator
import com.antivocale.app.data.local.LogDao
import com.antivocale.app.service.TranscriptionListener
import android.app.ActivityManager
import android.content.Context
import com.antivocale.app.data.catalog.BundledCatalog
import io.mockk.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Before
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

abstract class TranscriptionOrchestratorTestBase {

    /**
     * Fixture temp dirs created by the base helpers; swept by [baseTearDown].
     * Separate from each subclass's own `tempDirs` list (JUnit runs subclass
     * @After first, then [baseTearDown]); NEW BASE HELPERS must register
     * their dirs here or [baseTearDown] never deletes them.
     */
    protected val baseTempDirs = mutableListOf<File>()

    protected lateinit var preferencesManager: PreferencesManager
    protected lateinit var logDao: LogDao
    protected lateinit var transcriptionCalibrator: TranscriptionCalibrator
    protected lateinit var backendManager: TranscriptionBackendManager
    protected lateinit var audioPreprocessor: AudioPreprocessor
    protected lateinit var listener: TranscriptionListener
    protected lateinit var llmManager: com.antivocale.app.manager.LlmManager
    protected lateinit var orchestrator: TranscriptionOrchestrator
    /** TASK-1122: the parts-seam stand-in (inline arm only; see baseSetUp). */
    protected lateinit var transcriptTextStore: com.antivocale.app.data.local.TranscriptTextStore

    /** Fake store backed by FakePreferencesManager so add()/byId() work in tests. */
    protected val fakeStore: ExternalModelStore = ExternalModelStore(
        FakePreferencesManager(),
        dirExists = { true },
    )

    /**
     * TASK-675: a REAL demoter over its own fake preferences, so tests drive
     * the actual threshold/persist logic and assert through the same API the
     * app uses (a relaxed-mock Flow would explode on first()).
     */
    protected val silentModelDemoter: SilentModelDemoter =
        SilentModelDemoter(FakePreferencesManager())

    /** Builds a minimal TRANSDUCER record with a nemo_transducer modelType. */
    protected fun externalRecord(id: String, dir: String): ExternalModelRecord = ExternalModelRecord(
        id = id,
        displayName = "Test external $id",
        dir = dir,
        family = ModelFamily.TRANSDUCER,
        modelType = "nemo_transducer",
        languages = listOf("en"),
        source = ExternalModelSource.LOCAL,
        sourceUrl = null,
        files = mapOf("encoder.onnx" to FilePin("a".repeat(64), verified = true)),
        sizeBytes = 1L,
        importedAt = System.currentTimeMillis(),
    )


    @Before
    open fun baseSetUp() {
        // Managers/downloaders resolve model metadata through BundledCatalog; seed it
        // from the real asset (read from disk, same probing as BundledModelCatalogTest)
        // so no Android assets are needed in these non-Robolectric tests.
        val asset = RepoFiles.resolve("src/main/assets/models_catalog.json")
        com.antivocale.app.data.catalog.BundledCatalog.seed(
            com.antivocale.app.data.catalog.ModelCatalogJson.parseCatalog(asset.readText()))

        preferencesManager = mockk(relaxed = true)
        logDao = mockk(relaxed = true) {
            coEvery { getByTaskId(any()) } returns null
        }
        // TASK-1122: the parts seam's shared inline stand-in (see
        // TranscriptPartsTestStands: a bare relaxed mock would swallow the
        // terminal write).
        transcriptTextStore = inlinePartsStoreStandIn()
        transcriptionCalibrator = mockk(relaxed = true)
        backendManager = mockk(relaxed = true)
        audioPreprocessor = mockk(relaxed = true)
        // TASK-1105: the speech-presence probe answers "speech present" by
        // default, so no suite sees a no-speech verdict it did not stub.
        every { audioPreprocessor.containsSpeech(any(), any(), any(), any()) } returns true
        listener = mockk(relaxed = true)
        llmManager = mockk(relaxed = true)

        orchestrator = TranscriptionOrchestrator(
            preferencesManager, logDao, transcriptionCalibrator, backendManager, audioPreprocessor,
            staticRegistry(),
            llmManager,
            // TASK-660 review F2: the heal's share-surface retirement hooks.
            mockk(relaxed = true),
            mockk(relaxed = true),
            fakeStore,
            silentModelDemoter,
            // TASK-679: the real recorder over the same mocks, so the
            // breadcrumb tests drive the shipped capture path.
            OomBreadcrumbRecorder(preferencesManager, backendManager, llmManager, staticRegistry()),
            // TASK-670 (GH #83): the real voiceprint store over a throwaway
            // dir; the naming pass never runs in these tests (the flag stays
            // off on the relaxed mock), an empty store is the floor.
            com.antivocale.app.transcription.diarization.SpeakerIdentityStore(
                java.io.File.createTempFile("speaker-ids", null).let { file ->
                    file.delete(); file.mkdirs(); file
                }),
            // TASK-1037: the session store. getSession must answer null:
            // a relaxed mock would fabricate a non-null child mock and every
            // run would read as a resume.
            io.mockk.mockk<com.antivocale.app.data.local.SessionDao>(relaxed = true) {
                io.mockk.coEvery { getSession(any()) } returns null
            },
            transcriptTextStore,
        )
        // Default the opt-in memory protection to off in tests so it does not interfere with
        // orchestrator behaviour assertions. (The check itself is fail-open on a mock Context
        // anyway, but stubbing the preference keeps the intent explicit.)
        every { preferencesManager.memoryProtection } returns flowOf(false)
        // GH #45: the model-name write reads the LLM model path before deriving the
        // display name; a relaxed mock Flow explodes on first().
        every { preferencesManager.modelPath } returns flowOf("/models/gemma")
        // TASK-121.4: the summary toggle off at the BASE (unlike punctuationMode,
        // which is only stubbed in stubDefaultWhisperPreferences): the pass runs
        // after the punctuation pass for every audio test, so every one of them
        // needs the explicit off, not just the whisper-shaped ones.
        every { preferencesManager.summarizeEnabled } returns flowOf(false)
        // TASK-546: the success fold resolves the language pin for EVERY request
        // (text paths included), so this read is as unavoidable as modelPath above;
        // unstubbed it is a relaxed-mock Flow and first() explodes (NoSuchElementException),
        // which the generic catch turns into Result.failure. "" = the untouched
        // preference, which resolvedLanguagePin reports as "auto". Tests that pin
        // a language re-stub this after baseSetUp and win.
        every { preferencesManager.transcriptionLanguage } returns flowOf("")
        // TASK-186: the early-preview read sits on the audio path next to
        // progressiveTranscription; default OFF keeps every existing test on
        // the identity behavior (an unstubbed relaxed-mock Flow explodes on
        // first(), the modelPath trap above).
        every { preferencesManager.earlyPreviewEnabled } returns flowOf(false)
        // TASK-1320/740: the heal arms read the refinement pin to scrub a
        // dangling one, so the read is as unavoidable as modelPath above;
        // unstubbed it is a relaxed-mock Flow and first() explodes (the
        // modelPath trap). "" = inherit-active, the same value the unstubbed
        // relaxed-mock path degraded to inside runCatching (the orchestrator's
        // wrapped read; the UNWRAPPED readers in DanglingBackendCleaner and
        // ExternalImportRepairer would previously THROW here and now see "",
        // none of the current subclasses reach them). Tests that pin a
        // refinement model re-stub this after baseSetUp and win.
        every { preferencesManager.refinementModelBackendId } returns flowOf("")
        // TASK-1358: the drift-flag consumer reads the flow on EVERY request
        // after the load (the modelPath trap's newest member: an unstubbed
        // relaxed-mock Flow explodes on first()). Empty = nothing armed, the
        // untouched-preference behavior; tests that arm the flag re-stub this
        // with a round-tripping holder and win.
        every { preferencesManager.healedPathDrift } returns flowOf(emptySet())
    }

    /** Sweeps the fixture dirs the base helpers created (TASK-1324). */
    @After
    fun baseTearDown() {
        baseTempDirs.forEach { it.deleteRecursively() }
        baseTempDirs.clear()
    }

    /**
     * A mock Context whose OOM pre-flight fails open: getSystemService
     * (ActivityManager) answers null so configureSherpaBackend treats the
     * memory read as unavailable instead of throwing on a relaxed mock, and
     * filesDir points at a real empty temp dir so resolveActiveModelPath
     * scans real paths instead of NPE-ing on a mock File. Consolidated from
     * the heal-family copies (TASK-1324); the temp-dir name prefix is the one
     * difference the copies carried.
     */
    protected fun createMockContext(filesDirPrefix: String = "ctx-"): Context =
        mockk<Context>(relaxed = true) {
            every { getSystemService(ActivityManager::class.java) } returns null
            every { filesDir } returns File(System.getProperty("java.io.tmpdir"), "$filesDirPrefix${System.nanoTime()}").apply {
                mkdirs()
                baseTempDirs.add(this)
            }
        }

    /**
     * The streaming-pipeline fixture (the simplify round hoisted the
     * per-file private copies): a header claiming [durationSeconds] plus
     * [chunkCount] identical 0.5f chunks on
     * [AudioPreprocessor.prepareAudioStream]. Returns the chunks so a
     * test can assert on the decoded input.
     */
    protected fun stubPipelineStream(
        chunkCount: Int,
        durationSeconds: Double = 120.0
    ): List<FloatArray> {
        val chunks = (1..chunkCount).map { FloatArray(1000) { 0.5f } }
        val streamEvents = buildList {
            add(AudioPreprocessor.StreamEvent.Header(
                AudioPreprocessor.StreamHeader(16000, durationSeconds, chunkCount)
            ))
            chunks.forEachIndexed { index, samples ->
                add(AudioPreprocessor.StreamEvent.Chunk(
                    AudioPreprocessor.StreamChunk(samples, 16000, index, index == chunks.lastIndex)
                ))
            }
        }
        every {
            audioPreprocessor.prepareAudioStream(
                inputPath = any(), maxChunkDurationSeconds = any(), context = any(), enableVad = any(),
                availableRamBytes = any(),
                maxHeapBytes = any())
        } returns flow { streamEvents.forEach { emit(it) } }
        return chunks
    }

    /**
     * A real whisper turbo variant dir (the 1.13.1 Play-crash variant) whose
     * ENCODER is corrupted on disk: over the size floor but garbage bytes,
     * the exact shape the header check must reject. The other files stay
     * healthy so the failure isolates the corrupt file. The dir sits OUTSIDE
     * the manager's storage root, so the heal's sibling resolution finds
     * nothing: the no-sibling arm. Consolidated from the corrupt/heal-pin
     * pair (TASK-1324); the temp-dir prefix is the one difference they
     * carried.
     */
    protected fun createCorruptTurboDir(tmpDirPrefix: String = "whisper-corrupt-"): File {
        val entry = BundledCatalog.byId(BuiltInBackendIds.WHISPER)!!
        val variant = entry.variant("turbo")!!
        val parent = File(System.getProperty("java.io.tmpdir"), "$tmpDirPrefix${System.nanoTime()}")
        parent.mkdirs()
        baseTempDirs.add(parent)
        val variantDir = File(parent, variant.dirName)
        variantDir.mkdirs()
        variant.files.forEach { f ->
            val file = File(variantDir, f.name)
            when {
                f.name.endsWith(".onnx") && f.name.contains("encoder") ->
                    // 2KB of zeros: past the 1KB floor, first byte is not the
                    // ONNX protobuf tag 0x08.
                    file.writeBytes(ByteArray(2048))
                f.name.endsWith(".onnx") ->
                    file.writeBytes(ByteArray(2048).also { it[0] = 0x08 })
                else -> file.writeText((1..100).joinToString("\n") { "tok$it $it" })
            }
        }
        return variantDir
    }

    /**
     * The whisper-load preference stub shared by the heal-family harnesses:
     * whisper active with [savedDir] as the saved path, engine knobs set,
     * NO live backend in the manager (the load gate runs). Exact copy of the
     * pre-consolidation stubs (TASK-1324): every edit here moves all eleven
     * call sites (CorruptModel x5, MissingModel x4, HealPin x2).
     */
    protected fun stubWhisperLoad(savedDir: File) {
        every { preferencesManager.transcriptionBackend } returns flowOf(BuiltInBackendIds.WHISPER)
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.WHISPER) } returns flowOf(savedDir.absolutePath)
        every { preferencesManager.threadCount } returns flowOf(4)
        every { preferencesManager.keepAliveTimeout } returns flowOf(5)
        every { backendManager.hasActiveBackend() } returns false
    }

    /**
     * Delegates the one mocked hop to a real SherpaBackend so the validation
     * actually runs on EVERY path (TASK-904). [healthyDir] is the ONE
     * exemption: a sibling whose load must succeed for a retry test; its
     * real catalog SHA pins cannot be faked in-process, so an instant
     * success stands in for the healthy sibling the device trial proves.
     */
    protected fun delegateSetActiveBackendToRealBackend(healthyDir: File? = null) {
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } coAnswers {
            val config = thirdArg<BackendConfig>()
            val modelDir = (config as? BackendConfig.SherpaOnnxConfig)?.modelDir
            if (healthyDir != null && modelDir == healthyDir.absolutePath) {
                Result.success(Unit)
            } else {
                SherpaBackend(BuiltInBackendIds.WHISPER, io.mockk.mockk(relaxed = true))
                    .initialize(context = secondArg(), config = config)
            }
        }
    }

    protected fun stubWhisperBackend(): TranscriptionBackend = stubStreamingBackend("whisper", "Whisper")

    /**
     * TASK-1230: [stubWhisperBackend]'s mock shape under any backend id (the
     * language fixtures drive the same streaming decode under GigaAM).
     */
    protected fun stubStreamingBackend(id: String, name: String): TranscriptionBackend =
        mockk<TranscriptionBackend>(relaxed = true) {
                // TASK-1409 A2: a relaxed mockk fabricates a child mock for the nullable
                // gate; the interface default (no per-file gate) must hold.
                every { fileLanguageGate } returns null
            every { this@mockk.id } returns id
            every { isReady() } returns true
            every { isAudioSupported() } returns true
            every { supportsAudio } returns true
            every { maxChunkDurationSeconds } returns 30
            every { displayName } returns name
        }.also { backend ->
            every { backendManager.hasActiveBackend() } returns true
            every { backendManager.getActiveBackend() } returns backend
        }

    /**
     * TASK-682: the shared gigaam whole-file funnel fixture (extracted from
     * the near-verbatim pair in RepetitionCollapseTest + PunctuationPassTest:
     * the stub-BOTH-transcribe-methods gotcha now lives in ONE place).
     */
    protected fun setUpGigaamWholeFileFixture(gigaamBackend: TranscriptionBackend) {
        every { backendManager.hasActiveBackend() } returns true
        every { backendManager.getActiveBackend() } returns gigaamBackend
        every { preferencesManager.transcriptionBackend } returns flowOf("gigaam")
        every { preferencesManager.vadEnabled } returns flowOf(false)
        every { preferencesManager.sherpaModelPath("gigaam") } returns flowOf("/models/gigaam")
    }

    /**
     * The whole-file single-chunk stub: the path calls
     * transcribeAudioStreaming (the interface default forwards to
     * transcribeAudio, but on a mock the relaxed stub would fabricate
     * Result<Object>: stub BOTH).
     */
    protected fun stubWholeFileDecode(
        backend: TranscriptionBackend,
        text: String,
        segments: List<TimedSegment> = emptyList(),
    ) {
        stubPreprocessing(listOf(FloatArray(3) { it.toFloat() }), totalDurationSeconds = 5.0)
        coEvery { backend.transcribeAudio(any(), any(), any()) } returns
            Result.success(TranscriptionResult(text = text, segments = segments))
        coEvery { backend.transcribeAudioStreaming(any(), any(), any(), any()) } returns
            Result.success(TranscriptionResult(text = text, segments = segments))
    }

    /**
     * TASK-1358: the drift flag's mock round-trip (the modelPath trap's
     * set-shaped member): a holder the arm/clear answers mutate and the flow
     * reads, so a test's later requests genuinely see earlier writes. Wires
     * over the base's benign empty default; returns the holder to assert on.
     */
    protected fun stubHealedPathDriftRoundTrip(): AtomicReference<Set<String>> {
        val flag = AtomicReference<Set<String>>(emptySet())
        every { preferencesManager.healedPathDrift } answers { flowOf(flag.get()) }
        coEvery { preferencesManager.armHealedPathDrift(any()) } coAnswers {
            flag.updateAndGet { it + firstArg<String>() }
        }
        coEvery { preferencesManager.clearHealedPathDrift(any()) } coAnswers {
            flag.updateAndGet { it - firstArg<String>() }
        }
        return flag
    }

    /**
     * TASK-1358: a catalog variant dir under its entry's real storage root,
     * with the valid file shapes the CorruptModelTest fixtures use (an
     * .onnx gets the 2048-byte 0x08 header; everything else gets token
     * lines). [corrupt] writes placeholder bytes instead: structural
     * validation still passes; the corrupt VERDICT is the caller's mocked
     * load gate. Registers the swept root with [baseTempDirs].
     */
    protected fun stageCatalogVariantDir(
        context: Context,
        entryId: String,
        variantName: String,
        corrupt: Boolean = false,
    ): File {
        val entry = com.antivocale.app.data.catalog.BundledCatalog.byId(entryId)!!
        val storageRoot = File(context.filesDir, entry.storageDir ?: entryId)
        storageRoot.mkdirs()
        baseTempDirs.add(storageRoot.parentFile!!)
        val variant = entry.variant(variantName)!!
        val dir = File(storageRoot, variant.dirName).apply { mkdirs() }
        variant.files.forEach { f ->
            val file = File(dir, f.name)
            when {
                corrupt -> file.writeBytes("corrupt".toByteArray())
                f.name.endsWith(".onnx") -> file.writeBytes(ByteArray(2048).also { it[0] = 0x08 })
                else -> file.writeText((1..100).joinToString("\n") { "tok$it $it" })
            }
        }
        return dir
    }

    /** The backend swap flips which backend getActiveBackend answers with. */
    protected fun stubBackendSwapToLlm(
        gigaamBackend: TranscriptionBackend,
        llmBackend: TranscriptionBackend,
    ) {
        val swapped = AtomicBoolean(false)
        every { backendManager.getActiveBackend() } answers {
            if (swapped.get()) llmBackend else gigaamBackend
        }
        coEvery {
            backendManager.setActiveBackend(eq(LlmTranscriptionBackend.BACKEND_ID), any(), any())
        } coAnswers {
            swapped.set(true)
            Result.success(Unit)
        }
    }

    protected fun stubDefaultWhisperPreferences() {
        every { preferencesManager.transcriptionBackend } returns flowOf("whisper")
        // TASK-740: the refinement-model pin; the default is the empty
        // (inherit-active) value.
        every { preferencesManager.refinementModelBackendId } returns flowOf("")
        every { preferencesManager.vadEnabled } returns flowOf(false)
        every { preferencesManager.threadCount } returns flowOf(4)
        every { preferencesManager.inferenceProvider } returns flowOf("auto")
        every { preferencesManager.defaultPrompt } returns flowOf("")
        every { preferencesManager.keepAliveTimeout } returns flowOf(5)
        every { preferencesManager.progressiveTranscription } returns flowOf(false)
        // TASK-276: OFF by default in the fixture so existing tests never take
        // the punctuation pass; the dedicated pass test overrides these.
        every { preferencesManager.punctuationMode } returns flowOf("off")
        every { preferencesManager.punctuationPrompt } returns flowOf("")
        // TASK-994: the personal dictionary rides the Gemma passes; empty
        // by default so existing fixtures never see the vocabulary line.
        every { preferencesManager.keywordBiasing } returns flowOf("")
        every { preferencesManager.sherpaModelPath("whisper") } returns flowOf("/models/whisper")
    }

    /**
     * TASK-1409 B1-fix2 (/simplify round): the ONE in-memory SessionDao the
     * session-shaped suites share (hoisted from TranscriptionSessionResumeTest's
     * private copy; the recording maps ride along, the interface's walk
     * helpers run over the maps, and every operation checks cancellation
     * like a real Room suspend DAO).
     */
    protected open class RecordingSessionDao : com.antivocale.app.data.local.SessionDao {
        val sessions = mutableMapOf<String, com.antivocale.app.data.local.TranscriptionSessionEntity>()
        val upserts = mutableListOf<com.antivocale.app.data.local.TranscriptionSessionEntity>()
        val chunks = mutableMapOf<String, MutableList<com.antivocale.app.data.local.SessionChunkEntity>>()

        protected suspend fun room() = currentCoroutineContext().ensureActive()

        override suspend fun upsertSession(session: com.antivocale.app.data.local.TranscriptionSessionEntity) {
            room()
            upserts.add(session)
            sessions[session.taskId] = session
            // TASK-1111: the engaged/frozen cap is observable even after the
            // row's terminal delete.
            session.chunkCapSeconds?.let { chunkCaps[session.taskId] = it }
        }

        override suspend fun getSession(taskId: String): com.antivocale.app.data.local.TranscriptionSessionEntity? {
            room(); return sessions[taskId]
        }

        override suspend fun getActiveSessions(): List<com.antivocale.app.data.local.TranscriptionSessionEntity> {
            room(); return sessions.values.filter { it.state in setOf("ACTIVE", "COMPLETING") }
        }

        override suspend fun getPausedSessions(): List<com.antivocale.app.data.local.TranscriptionSessionEntity> {
            room(); return sessions.values.filter { it.state.startsWith("PAUSED") }
        }

        override suspend fun getLiveSourcePaths(): List<String> {
            room(); return sessions.values.map { it.filePath }
        }

        /** TASK-1111: the ratchet's persisted caps, keyed by task id. */
        val chunkCaps = mutableMapOf<String, Int>()

        override suspend fun updateChunkCapSeconds(taskId: String, cap: Int) {
            room()
            chunkCaps[taskId] = cap
            sessions[taskId]?.let { sessions[taskId] = it.copy(chunkCapSeconds = cap) }
        }

        /** TASK-1409 B1-fix2: the mid-run pack switch's session re-freeze. */
        override suspend fun updateModelPath(taskId: String, modelPath: String, updatedAtMs: Long) {
            room()
            sessions[taskId]?.let {
                sessions[taskId] = it.copy(modelPath = modelPath, updatedAtMs = updatedAtMs) }
        }

        override suspend fun deleteSessionRow(taskId: String) {
            room(); sessions.remove(taskId)
        }

        override suspend fun deleteChunksOf(taskId: String) {
            room(); chunks.remove(taskId)
        }

        override suspend fun insertChunk(chunk: com.antivocale.app.data.local.SessionChunkEntity) {
            room(); chunks.getOrPut(chunk.taskId) { mutableListOf() }.add(chunk)
        }

        override suspend fun getChunks(taskId: String): List<com.antivocale.app.data.local.SessionChunkEntity> {
            room(); return chunks[taskId]?.sortedBy { it.startSample } ?: emptyList()
        }
    }

    /**
     * TASK-1422 hoist (EngineFallbackTest carried it private): the
     * in-memory [android.content.SharedPreferences] layer suites that drive
     * a prefs-backed store (the TinyASR quarantine) ride over
     * [com.antivocale.app.testing.mockStrContext], whose relaxed mock
     * swallows prefs writes.
     */
    protected class MapBackedSharedPreferences : android.content.SharedPreferences {
        val values = mutableMapOf<String, Any?>()
        private val listeners = mutableListOf<android.content.SharedPreferences.OnSharedPreferenceChangeListener>()

        private inner class Editor : android.content.SharedPreferences.Editor {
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
        override fun edit(): android.content.SharedPreferences.Editor = Editor()
        override fun registerOnSharedPreferenceChangeListener(
            listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) { listeners += listener }
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) { listeners -= listener }
    }

    /** The prefs layer over a relaxed context mock: one in-memory store per
     *  prefs name, so a suite's quarantine writes land and read back. */
    protected fun stubContextPrefs(context: android.content.Context) {
        val prefsStore = mutableMapOf<String, MapBackedSharedPreferences>()
        every { context.getSharedPreferences(any<String>(), any<Int>()) } answers {
            prefsStore.computeIfAbsent(firstArg()) { MapBackedSharedPreferences() }
        }
    }

    /**
     * TASK-1409 B1-fix2 (/simplify round): the tinyasr saved-path store
     * seam, ONE helper for the suites that need a save to LAND in the flow
     * (the read-back sites must see persists; a constant flowOf hides them).
     */
    protected fun stubTinyAsrSavedPathStore(): kotlinx.coroutines.flow.MutableStateFlow<String> {
        val saved = kotlinx.coroutines.flow.MutableStateFlow("/models/tinyasr-saved")
        every { preferencesManager.sherpaModelPath("tinyasr") } returns saved
        coEvery { preferencesManager.saveSherpaModelPath("tinyasr", any()) } coAnswers {
            saved.value = secondArg()
        }
        return saved
    }

    /**
     * TASK-1409 B1-fix3 (/simplify round): the shared 2400s TinyASR stint
     * fixture the session-shaped suites ride (hoisted from the near-verbatim
     * pair in TranscriptionOrchestratorTinyAsrSessionTest and
     * TranscriptionOrchestratorTinyAsrResumeFrozenPackTest): the preference
     * stubs, the two-chunk session-length stream, the gated backend, the
     * load-recording setActiveBackend and the orchestrator rebuild with the
     * caller's session store. Answers the backend; [TinyAsrStintFixture]
     * carries the saved-path store the caller drives.
     */
    protected fun setUpTinyAsrSessionStint(
        filesDir: File,
        sessionDao: com.antivocale.app.data.local.SessionDao,
        gate: TranscriptionBackend.FileLanguageGate,
        recordLoad: (BackendConfig.TinyAsrConfig) -> Unit = {},
    ): TinyAsrStintFixture {
        every { preferencesManager.transcriptionBackend } returns flowOf("tinyasr")
        every { preferencesManager.threadCount } returns flowOf(4)
        every { preferencesManager.keepAliveTimeout } returns flowOf(5)
        every { preferencesManager.vadEnabled } returns flowOf(false)
        every { preferencesManager.inferenceProvider } returns flowOf("auto")
        every { preferencesManager.defaultPrompt } returns flowOf("")
        every { preferencesManager.progressiveTranscription } returns flowOf(false)
        every { preferencesManager.speakerLabelsEnabled } returns flowOf(false)
        orchestrator.emptyChunkRecoveryEnabled = false
        val savedPath = stubTinyAsrSavedPathStore()
        // The eligibility probe: far above the 30-minute engage floor.
        every { audioPreprocessor.getAudioDuration(any()) } returns 2400.0
        coEvery { transcriptionCalibrator.getEstimate(any(), any()) } returns null
        // The pipeline stream: one honest 2400s header, then two chunks.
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
        // TASK-1409 B2 (review residual 1): the resident engine mock answers
        // getModelPath like the REAL backend: the path exists exactly while
        // the pack is loaded, and a NotInitialized group decode means the
        // packDir went null. The fake that kept answering lastLoadedDir past
        // a NotInitialized described a state the real backend cannot reach,
        // and the B1-fix4 heal test passed on that fiction.
        val lastLoadedDir = java.util.concurrent.atomic.AtomicReference<String?>("/models/tinyasr-stale-resident")
        val realismGate = object : TranscriptionBackend.FileLanguageGate by gate {
            override suspend fun transcribeGroup(
                samples: FloatArray,
                sampleRate: Int,
                prompt: String,
                decidedLanguage: String,
            ): Result<TranscriptionResult> = gate.transcribeGroup(samples, sampleRate, prompt, decidedLanguage)
                .also { answer ->
                    if (answer.exceptionOrNull() is TranscriptionException.NotInitialized) {
                        lastLoadedDir.set(null)
                    }
                }
        }
        val backend = stubStreamingBackend("tinyasr", "TinyASR")
        every { backend.fileLanguageGate } returns realismGate
        every { backend.getModelPath() } answers { lastLoadedDir.get() }
        every { backend.isReady() } answers { lastLoadedDir.get() != null }
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } coAnswers {
            (thirdArg<BackendConfig>() as? BackendConfig.TinyAsrConfig)?.let {
                lastLoadedDir.set(File(File(it.asrPath).parent).absolutePath)
                recordLoad(it)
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
        return TinyAsrStintFixture(backend, savedPath, lastLoadedDir)
    }

    /** [setUpTinyAsrSessionStint]'s answer: the gated backend, the
     *  saved-path store the test drives, and the resident engine's pack-dir
     *  holder (null exactly while the fake engine is "unloaded"). */
    protected class TinyAsrStintFixture(
        val backend: TranscriptionBackend,
        val savedPath: kotlinx.coroutines.flow.MutableStateFlow<String>,
        val lastLoadedDir: java.util.concurrent.atomic.AtomicReference<String?>,
    )

    protected fun stubPreprocessing(
        chunks: List<FloatArray>,
        totalDurationSeconds: Double = 30.0,
        isVadSegmented: Boolean = false,
        chunkRangesMs: List<Pair<Long, Long>> = emptyList(),
        vadFoundNoSpeech: Boolean = false,

    ) {
        every {
            audioPreprocessor.prepareAudioForMediaPipe(
                inputPath = any(),
                cacheDir = any(),
                maxChunkDurationSeconds = any(),
                context = any(),
                enableVad = any(),
                vadNumThreads = any(),
                vadProvider = any(),
                availableRamBytes = any(),
                maxHeapBytes = any())
        } returns AudioPreprocessor.PreprocessingResult(
            chunks = chunks,
            sampleRate = 16000,
            totalDurationSeconds = totalDurationSeconds,
            chunkCount = chunks.size,
            isVadSegmented = isVadSegmented,
            chunkRangesMs = chunkRangesMs,
            vadFoundNoSpeech = vadFoundNoSpeech,

        )
    }

    /**
     * TASK-664: the content-keyed decode stub. The answer is keyed on the
     * FEED's size and first sample (the chunk's content), never on call
     * order, because the empty-chunk ladder adds re-feed calls whose feeds
     * are never chunk-shaped; an order-keyed stub misroutes once it runs.
     * Covers the streaming variant too (the single-chunk whole-file arm).
     */
    protected fun TranscriptionBackend.stubContentKeyedDecodes(
        answer: (feedSize: Int, firstSample: Float) -> Result<TranscriptionResult>,
    ) {
        coEvery { transcribeAudio(any(), any(), any()) } answers {
            val feed = firstArg<FloatArray>()
            answer(feed.size, feed[0])
        }
        coEvery { transcribeAudioStreaming(any(), any(), any(), any()) } answers {
            val feed = firstArg<FloatArray>()
            answer(feed.size, feed[0])
        }
    }
}

/**
 * TASK-1409 B1-fix3 (/simplify round): the recording gate the tinyasr
 * suites share (hoisted top-level from TranscriptionOrchestratorTinyAsrPackTest:
 * its third cross-file consumer made the nested private shape the wrong
 * home). OPEN so a test can override the group decode (the blank-decode
 * fixture) while keeping the decide recording.
 */
open class RecordingGate : TranscriptionBackend.FileLanguageGate {
    var decideCalls = 0
    var decideAnswer: Result<String> = Result.success("it")

    /** A FIFO of answers, polled before [decideAnswer] (a switch's
     *  re-decide must be able to succeed). */
    var decideAnswers: ArrayDeque<Result<String>>? = null

    /** TASK-1409 B1-fix4: the GROUP decode's twin of [decideAnswers],
     *  polled before the honest success (a mid-stint NotInitialized on the
     *  first group, then clean decodes). */
    var groupAnswers: ArrayDeque<Result<TranscriptionResult>>? = null
    val groups = mutableListOf<String>()

    override suspend fun decide(samples: FloatArray, sampleRate: Int): Result<String> {
        decideCalls++
        return decideAnswers?.removeFirstOrNull() ?: decideAnswer
    }

    override suspend fun transcribeGroup(
        samples: FloatArray,
        sampleRate: Int,
        prompt: String,
        decidedLanguage: String,
    ): Result<TranscriptionResult> {
        groups += decidedLanguage
        return groupAnswers?.removeFirstOrNull()
            ?: Result.success(TranscriptionResult(text = "ciao", detectedLanguage = decidedLanguage))
    }
}
