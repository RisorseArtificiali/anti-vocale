package com.antivocale.app.transcription

import com.antivocale.app.audio.AudioPreprocessor
import com.antivocale.app.data.local.SessionChunkEntity
import com.antivocale.app.data.local.SessionDao
import com.antivocale.app.data.local.TranscriptionSessionEntity
import com.antivocale.app.service.TranscriptionListener
import com.antivocale.app.ui.viewmodel.LogEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk

/**
 * TASK-1037 (GH #190) phase 3: the checkpoint-and-kill-recovery floor. The
 * plan's end-state test: with a fake backend and a fake session store, a
 * stint interrupted mid-stream (chunks checkpointed, session parked) resumed
 * must deliver text and cues IDENTICAL to an uninterrupted run of the same
 * audio, with the decode actually restarting at the store's contiguous
 * prefix end.
 *
 * The kill is simulated through the plan's own surfaces: the cooperative
 * pause sentinel parks the stint at a chunk boundary (the real pause path),
 * and the park state is rewritten to PAUSED_SYSTEM, exactly what the
 * cold-start recovery leaves behind after a process death. The resume path
 * keys on the session row's existence, not the pause flavor, so this is the
 * kill floor end to end without needing a real process death. The recovery
 * pass's park side has its own Robolectric pin (SuspendedRunRecoveryTest);
 * the device proof (am kill mid-run, resume, compare) rides the SPI ops.
 *
 * The fake session dao is hand-written (the interface's walk helpers run
 * over the maps); the fake audioPreprocessor stream honors startOffsetSamples
 * exactly like phase 1's decode-and-discard (whole chunks before the offset
 * are dropped), the contract the real decoder satisfies by construction.
 */
class TranscriptionSessionResumeTest : TranscriptionOrchestratorTestBase() {

    /**
     * In-memory SessionDao: the interface's walk helpers run over the maps.
     * Every operation checks cancellation first, as a real Room suspend DAO
     * does at its dispatcher switch: a write from a cancelled coroutine
     * throws CancellationException instead of landing (TASK-1071).
     */
    private class FakeSessionDao : SessionDao {
        val sessions = mutableMapOf<String, TranscriptionSessionEntity>()
        val upserts = mutableListOf<TranscriptionSessionEntity>()
        val chunks = mutableMapOf<String, MutableList<SessionChunkEntity>>()

        private suspend fun room() = currentCoroutineContext().ensureActive()

        override suspend fun upsertSession(session: TranscriptionSessionEntity) {
            room()
            // TASK-1230: every payload in order. The sessions map is the LIVE
            // state (a completed session deletes its row), so the engaged
            // identity is only observable through this record.
            upserts.add(session)
            sessions[session.taskId] = session
            // TASK-1111: the engaged/frozen cap is observable even after the
            // row's terminal delete (a completed session removes its row).
            session.chunkCapSeconds?.let { chunkCaps[session.taskId] = it }
        }

        override suspend fun getSession(taskId: String): TranscriptionSessionEntity? {
            room()
            return sessions[taskId]
        }

        override suspend fun getActiveSessions(): List<TranscriptionSessionEntity> {
            room()
            return sessions.values.filter { it.state in setOf("ACTIVE", "COMPLETING") }
        }

        override suspend fun getPausedSessions(): List<TranscriptionSessionEntity> {
            room()
            return sessions.values.filter { it.state.startsWith("PAUSED") }
        }

        override suspend fun getLiveSourcePaths(): List<String> {
            room()
            return sessions.values.map { it.filePath }
        }

        /** TASK-1111: the ratchet's persisted caps, keyed by task id. */
        val chunkCaps = mutableMapOf<String, Int>()

        override suspend fun updateChunkCapSeconds(taskId: String, cap: Int) {
            room()
            chunkCaps[taskId] = cap
            sessions[taskId]?.let { sessions[taskId] = it.copy(chunkCapSeconds = cap) }
        }

        override suspend fun deleteSessionRow(taskId: String) {
            room()
            sessions.remove(taskId)
        }

        override suspend fun deleteChunksOf(taskId: String) {
            room()
            chunks.remove(taskId)
        }

        override suspend fun insertChunk(chunk: SessionChunkEntity) {
            room()
            chunks.getOrPut(chunk.taskId) { mutableListOf() }.add(chunk)
        }

        override suspend fun getChunks(taskId: String): List<SessionChunkEntity> {
            room()
            return chunks[taskId]?.sortedBy { it.startSample } ?: emptyList()
        }
    }

    private val sessionDao = FakeSessionDao()
    private lateinit var backend: TranscriptionBackend

    // Phase 6 device-leg finding: the fixture must be HONEST (header
    // total == decoded amount). The old 1s chunks under a 2400s header
    // encoded exactly the silent-truncation class the 3h device proof
    // caught (a 79% shortfall completing SUCCESS); the early-EOS guard
    // now parks such a run. Sixty 40s chunks cover the 2400s header
    // exactly; ONE shared FloatArray keeps the fixture at ~2.5 MB.
    private val chunkSeconds = 40L
    private val chunkSamples = 16000L * chunkSeconds
    private val chunkCount = 60
    private val sharedChunkSamples: FloatArray = FloatArray(chunkSamples.toInt())
    private val taskId = "kill-run"

    /** Phase 4 review: the eligibility probe is floor-gated on file size
     *  (1 MB), so the fixture must be a REAL file above it or the session
     *  never engages at dispatch and the header arm cannot run either. */
    private val sessionFile: java.io.File = java.io.File.createTempFile("session40", ".wav").apply {
        java.io.RandomAccessFile(this, "rw").setLength(1_200_000)
        deleteOnExit()
    }

    /** The start offset the fake stream was LAST asked to decode from. */
    private var lastStreamOffset = -1L

    private fun chunkAt(index: Int): FloatArray {
        // Only element 0 is ever read (stubDecode keys on samples[0]); a
        // full fill would be a 2.5 MB memset per emitted chunk.
        sharedChunkSamples[0] = index.toFloat()
        return sharedChunkSamples
    }

    private fun stubStream(
        /** The header's metadata duration: 2400.0 (honest, the default) or
         *  the under-reporting lie a GH #91-class container tells. */
        headerDurationSeconds: Double = 2400.0,
        samplesOf: (Int) -> FloatArray = ::chunkAt,
    ) {
        // One fake stream, two entry points: the fresh-run arm calls
        // prepareAudioStream directly, the resumed arm (TASK-1041) calls
        // prepareSessionResumedStream. Both honor the offset exactly like
        // phase 1's decode-and-discard.
        fun fakeFlow(offset: Long) = flow {
            lastStreamOffset = offset
            emit(AudioPreprocessor.StreamEvent.Header(AudioPreprocessor.StreamHeader(
                sampleRate = 16000,
                // The metadata duration is the engagement authority the
                // decoded samples then confirm or refute; the count derives
                // from it the way the real header derives its estimate.
                totalDurationSeconds = headerDurationSeconds,
                expectedChunkCount = ((headerDurationSeconds / chunkSeconds).toInt() -
                    (offset / chunkSamples).toInt()).coerceAtLeast(0),
                startOffsetSamples = offset,
            )))
            val firstKept = (offset / chunkSamples).toInt()
            for (i in firstKept until chunkCount) {
                emit(AudioPreprocessor.StreamEvent.Chunk(AudioPreprocessor.StreamChunk(
                    samples = samplesOf(i),
                    sampleRate = 16000,
                    chunkIndex = i - firstKept,
                    isLast = i == chunkCount - 1,
                )))
            }
        }
        every {
            audioPreprocessor.prepareAudioStream(
                any(), any(), any(), any(), any(), any(), any(), any(), any())
        } answers {
            val offset = arg<Long>(8)
            fakeFlow(offset)
        }
        every {
            audioPreprocessor.prepareSessionResumedStream(
                any(), any(), any(), any(), any(), any())
        } answers {
            val offset = arg<Long>(2)
            fakeFlow(offset)
        }
    }

    private fun stubBackend() {
        backend = mockk(relaxed = true) {
            every { id } returns "whisper"
            every { isReady() } returns true
            every { isAudioSupported() } returns true
            every { supportsAudio } returns true
            every { maxChunkDurationSeconds } returns 30
            every { displayName } returns "Whisper"
            // TASK-1409 B1: the pipeline consults the gate now; a relaxed
            // mockk fabricates a non-null child mock for the nullable
            // property (the A2 trap), which would route every decode
            // through a fabricated gate.
            every { fileLanguageGate } returns null
        }
        every { backendManager.hasActiveBackend() } returns true
        every { backendManager.getActiveBackend() } returns backend
        every { backendManager.activeBackendId } returns kotlinx.coroutines.flow.MutableStateFlow("whisper")
        stubDecode { index -> Result.success(TranscriptionResult(text = "w$index")) }
    }

    private fun stubDecode(answer: (Int) -> Result<TranscriptionResult>) =
        stubDecodeFeed { samples -> answer(samples[0].toInt()) }

    /** [stubDecode] seeing the whole fed array (ladder feeds shift a chunk's marker off index 0). */
    private fun stubDecodeFeed(answer: suspend (FloatArray) -> Result<TranscriptionResult>) {
        // coAnswers so a gating answer may suspend inside (the teardown pin).
        io.mockk.coEvery { backend.transcribeAudio(any(), any(), any()) } coAnswers { answer(firstArg()) }
    }

    /** The cues a token-less chunk of word i contributes (the positional cue). */
    private fun expectedCue(index: Int) =
        TimedSegment(startMs = index * chunkSeconds * 1000L, endMs = (index + 1) * chunkSeconds * 1000L, text = "w$index")

    /** The delivered transcript for the fixture: every chunk's token
     *  space-joined, with a paragraph break at each failed-gap index in
     *  [gaps] (the TASK-910 contract: a failed chunk leaves a cue time-gap
     *  that ParagraphBreaks renders as \n\n). */
    private fun expectedText(gaps: Set<Int> = emptySet()): String = buildString {
        for (i in 0 until chunkCount) {
            if (i in gaps) continue
            if (isNotEmpty()) append(if (i - 1 in gaps) "\n\n" else " ")
            append("w$i")
        }
    }

    /** The poisoned-engine decode: every chunk from [index] fails and
     *  stays failed through the retry (the 3h05 shape). The two tests
     *  sharing this must fail the SAME chunks (the second one's premise
     *  is the first one's parked state). */
    private fun stubPoisonedFrom(index: Int) {
        stubDecode { i ->
            if (i >= index) Result.failure(IllegalStateException("engine poisoned"))
            else Result.success(TranscriptionResult(text = "w$i"))
        }
    }

    @Before
    override fun baseSetUp() {
        super.baseSetUp()
        stubDefaultWhisperPreferences()
        stubBackend()
        every { preferencesManager.vadEnabled } returns flowOf(false)
        every { preferencesManager.progressiveTranscription } returns flowOf(false)
        every { preferencesManager.speakerLabelsEnabled } returns flowOf(false)
        every { audioPreprocessor.getAudioDuration(sessionFile.absolutePath) } returns
            (chunkCount * 10_000).toDouble() // far above the 30-minute threshold
        // Rebuild the orchestrator with the REAL fake session store (the base
        // uses a relaxed mock for the shared suites).
        orchestrator = TranscriptionOrchestrator(
            preferencesManager, logDao, transcriptionCalibrator, backendManager, audioPreprocessor,
            staticRegistry(), llmManager, mockk(relaxed = true), mockk(relaxed = true), fakeStore,
            silentModelDemoter,
            OomBreadcrumbRecorder(preferencesManager, backendManager, llmManager, staticRegistry()),
            com.antivocale.app.transcription.diarization.SpeakerIdentityStore(
                java.io.File.createTempFile("speaker-ids", null).let { f -> f.delete(); f.mkdirs(); f }),
            sessionDao,
            transcriptTextStore,
        )
        // Capture the segments the success funnel delivers (arg 10 of onSuccess)
        // and the partial flags (args 7/8: isPartial, failedChunkCount).
        every { listener.onSuccess(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            @Suppress("UNCHECKED_CAST")
            lastSegments = args[10] as? List<TimedSegment> ?: emptyList()
            lastIsPartial = args[7] as Boolean
            lastFailedChunkCount = args[8] as Int
        }
    }

    private var lastSegments: List<TimedSegment> = emptyList()
    private var lastIsPartial: Boolean = false
    private var lastFailedChunkCount: Int = 0
    /** TASK-1088: what the windowed arm's seam received as the speaker count. */
    private val windowedHints = mutableListOf<Int>()

    /** prepareSessionResume requires the History row to exist (the base's
     *  logDao stub answers null, which reads as a deleted row). */
    private fun stubRow(taskId: String, status: String = "PAUSED", result: String = "") {
        io.mockk.coEvery { logDao.getByTaskId(taskId) } returns com.antivocale.app.data.local.LogEntity(
            id = "id-$taskId", timestamp = 1L, taskId = taskId,
            type = "AUDIO", status = status, filePath = sessionFile.absolutePath, result = result)
    }

    private suspend fun request(id: String = taskId) = orchestrator.processRequest(
        taskId = id, requestType = "audio",
        filePath = sessionFile.absolutePath,
        overrides = RequestOverrides(
            source = "share",
            sourcePackage = "org.telegram.messenger",
        ),
        queuePosition = 1, queueTotal = 1,
        context = mockk(relaxed = true), cacheDir = java.io.File("/tmp"),
        listener = listener, coroutineScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
    )

    /**
     * TASK-1111: the session-sticky chunk cap ratchet. The fixture's
     * chunks cover a 2400s header at 40s per chunk, so a fresh session
     * engages with chunkCapSeconds = 40 (the cap this run actually served,
     * frozen at engage by the pipeline). A resumed stint whose fresh
     * derivation is LARGER must keep the frozen (never widen); one whose
     * fresh derivation is smaller must ratchet DOWN and persist it (the
     * OOM guard keeps authority), and the persisted value must always
     * equal what actually ran.
     */
    @Test
    fun `the chunk-cap ratchet never widens and persists the min`() = runTest {
        // The relaxed mock answers 0 for the cap, and a 0 cap never takes
        // the streaming path (no session engage); the fixture pins the caps
        // per phase. A completed session's row is terminally deleted, so
        // each phase's persisted cap is read from chunkCaps (the fake
        // records both the engaged freeze and the ratchet updates).
        every { backend.maxChunkDurationSeconds } returns 40
        stubStream()
        stubDecode { index -> Result.success(TranscriptionResult(text = "w$index")) }
        request() // fresh run engages and freezes cap 40 (row deleted at completion)
        assertEquals(40, sessionDao.chunkCaps[taskId])

        // Session B: engage at 30 (phone pressed), park it, then resume with
        // the phone RECOVERED (fresh 60): never widen, 30 stays.
        val b = "kill-run-b"
        every { backend.maxChunkDurationSeconds } returns 30
        stubStream()
        stubDecode { index ->
            if (index == 2) {
                assertTrue(orchestrator.requestSessionPause(b))
            }
            Result.success(TranscriptionResult(text = "b$index"))
        }
        request(b)
        assertEquals(30, sessionDao.chunkCaps[b])
        val parkedB = sessionDao.sessions[b]
        assertNotNull(parkedB)
        sessionDao.upsertSession(
            parkedB!!.copy(state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM))
        stubStream()
        every { backend.maxChunkDurationSeconds } returns 60
        stubDecode { index -> Result.success(TranscriptionResult(text = "b$index")) }
        request(b)
        assertEquals("never widen mid-session", 30, sessionDao.chunkCaps[b])

        // Session A again: pause it, then resume with the phone MORE pressed
        // (fresh 30 < frozen 40): the fresh smaller cap wins and persists.
        every { backend.maxChunkDurationSeconds } returns 40
        stubStream()
        stubDecode { index ->
            if (index == 2) {
                assertTrue(orchestrator.requestSessionPause(taskId))
            }
            Result.success(TranscriptionResult(text = "w$index"))
        }
        request()
        val parked = sessionDao.sessions[taskId]
        assertNotNull(parked)
        sessionDao.upsertSession(
            parked!!.copy(state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM))
        stubStream()
        every { backend.maxChunkDurationSeconds } returns 30
        stubDecode { index -> Result.success(TranscriptionResult(text = "w$index")) }
        val resumed = request()
        assertEquals("the fresh smaller cap must win and persist",
            30, sessionDao.chunkCaps[taskId])
    }

    // ---- TASK-1230: the engaged session's language pin honesty ----

    /**
     * TASK-1230: the session identity records only a pin the backend
     * conditioned on. The probe resolves the pin BEFORE the phase-2 backend
     * exists, so the identity conditions on the REQUESTED backend id: with
     * the preference pinned "ru" and GigaAM requested (a catalog entry with
     * neither language flag), the engaged session must say "auto", never the
     * pin the decode ignored.
     */
    @Test
    fun `a non conditioning backend engages its session with auto despite the pinned preference`() = runTest {
        val gigaam = mockk<TranscriptionBackend>(relaxed = true) {
                // TASK-1409 A2: a relaxed mockk fabricates a child mock for the nullable
                // gate; the interface default (no per-file gate) must hold.
                every { fileLanguageGate } returns null

            every { id } returns BuiltInBackendIds.GIGAAM
            every { isReady() } returns true
            every { isAudioSupported() } returns true
            every { supportsAudio } returns true
            every { maxChunkDurationSeconds } returns 40
            every { displayName } returns "GigaAM"
        }
        every { backendManager.getActiveBackend() } returns gigaam
        every { backendManager.activeBackendId } returns
            kotlinx.coroutines.flow.MutableStateFlow(BuiltInBackendIds.GIGAAM)
        every { preferencesManager.transcriptionBackend } returns flowOf(BuiltInBackendIds.GIGAAM)
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.GIGAAM) } returns
            flowOf("/models/gigaam")
        every { preferencesManager.transcriptionLanguage } returns flowOf("ru")
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } returns
            Result.success(Unit)
        stubStream()
        coEvery { gigaam.transcribeAudio(any(), any(), any()) } coAnswers {
            Result.success(TranscriptionResult(text = "g${firstArg<FloatArray>()[0].toInt()}"))
        }

        request("pin-gigaam-session")

        val engaged = sessionDao.upserts.firstOrNull { it.taskId == "pin-gigaam-session" }
        assertNotNull("the fixture must engage a session", engaged)
        assertEquals(TranscriptionLanguagePolicy.PREF_AUTO, engaged!!.languagePin)
    }

    /**
     * The conditioning control: the same pinned preference under Whisper
     * (passLanguage) engages with the pin itself.
     */
    @Test
    fun `whisper engages its session with the pinned language`() = runTest {
        every { preferencesManager.transcriptionLanguage } returns flowOf("ru")
        stubStream()
        stubDecode { index -> Result.success(TranscriptionResult(text = "w$index")) }

        request("pin-whisper-session")

        val engaged = sessionDao.upserts.firstOrNull { it.taskId == "pin-whisper-session" }
        assertNotNull("the fixture must engage a session", engaged)
        assertEquals("ru", engaged!!.languagePin)
    }

    @Test
    fun `a mid-stint NotInitialized reloads the backend and the retried chunk lands`() = runTest {
        // TASK-1108 (the 2026-12-03 device regression): the idle timer can
        // unload the engine during the resumed stint's bracket-free
        // pre-transcript phase, and the first chunk then met NotInitialized
        // forever. The bounded self-heal: one NotInitialized triggers the
        // re-ensure closure and the chunk's retry rides the reloaded
        // engine. Without the seam the chunk stays failed (a text gap and
        // a paragraph break where the baseline has none).
        stubStream()
        stubDecode { index ->
            if (index == 2) {
                assertTrue("a mid-stint pause must arm", orchestrator.requestSessionPause(taskId))
            }
            Result.success(TranscriptionResult(text = "w$index"))
        }
        request()
        val parked = sessionDao.sessions[taskId]
        assertNotNull(parked)
        sessionDao.upsertSession(parked!!.copy(state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM))

        stubStream()
        // The re-ensure closure reads the same preference flows the entry
        // load does; stub them exactly like the canonical resume test or a
        // relaxed-mock flow's first() unwinds the collect as stream-end.
        val reloadDir = java.nio.file.Files.createTempDirectory("whisper-reload")
        reloadDir.toFile().deleteOnExit()
        every { preferencesManager.transcriptionBackend } returns flowOf("whisper")
        every { preferencesManager.sherpaModelPath("whisper") } returns flowOf(reloadDir.toString())
        every { preferencesManager.threadCount } returns flowOf(4)
        every { preferencesManager.inferenceProvider } returns flowOf("cpu")
        every { preferencesManager.keepAliveTimeout } returns flowOf(5)
        // The real engine's shape: dead until a reload runs. The first
        // chunk's NotInitialized marks the unload; only setActiveBackend
        // (the reload the re-ensure performs) revives it, so the plain
        // retry path cannot self-heal this class (both its attempts meet
        // the dead engine) while the seam's re-ensure can.
        var engineAlive = true
        var unloadArmed = true
        every { backend.isReady() } answers { engineAlive }
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } answers {
            // The reload the re-ensure performs: revives the engine and
            // disarms the idle timer's pending unload.
            engineAlive = true
            unloadArmed = false
            Result.success(Unit)
        }
        // The idle timer's one mid-phase unload fires right after the first
        // post-resume decode: that chunk lands, every later decode meets the
        // dead engine until the re-ensure's reload revives it (a plain retry
        // without a reload stays dead, so the test discriminates).
        stubDecodeFeed { samples ->
            if (!engineAlive) {
                Result.failure(TranscriptionException.NotInitialized())
            } else {
                if (unloadArmed) {
                    unloadArmed = false
                    engineAlive = false
                }
                Result.success(TranscriptionResult(text = "w${samples[0].toInt()}"))
            }
        }
        val resumed = request()
        // Every remaining chunk lands: the NotInitialized chunk recovered
        // through the re-ensure retry, so the text equals the baseline.
        assertEquals((0 until chunkCount).joinToString(" ") { "w$it" }, resumed.getOrNull())
    }

    @Test
    fun `resumed output equals uninterrupted output in text and cues`() = runTest {
        // Baseline: one uninterrupted run of the whole file.
        stubStream()
        val baseline = request("uninterrupted")
        val fullText = (0 until chunkCount).joinToString(" ") { "w$it" }
        assertEquals(fullText, baseline.getOrNull())
        val baselineText = baseline.getOrNull()
        val baselineCues = lastSegments
        assertEquals((0 until chunkCount).map { expectedCue(it) }, baselineCues)
        // The baseline run engaged and then TERMINALLY deleted its session.
        assertNull(sessionDao.sessions["uninterrupted"])

        // Kill stint: chunks 0-2 checkpointed, then the pause sentinel parks
        // the stint; the state rewrite below is exactly what the cold-start
        // recovery writes after a process death (PAUSED_SYSTEM).
        stubStream()
        stubDecode { index ->
            if (index == 2) {
                // Phase 4: the gate must arm for the live stint.
                assertTrue("a mid-stint pause must arm", orchestrator.requestSessionPause(taskId))
            }
            Result.success(TranscriptionResult(text = "w$index"))
        }
        val stint1 = request()
        assertTrue(stint1.isFailure)
        val parked = sessionDao.sessions[taskId]
        assertNotNull("the stint must have parked a session", parked)
        assertEquals(TranscriptionSessionEntity.STATE_PAUSED_USER, parked!!.state)
        // Phase 4: the pipeline's finally cleared the stint tracker with the
        // park; a Pause tap on the parked row is refused (nothing live), so
        // the resume cannot be ambushed at its first boundary.
        assertFalse("a parked stint must not be pausable", orchestrator.requestSessionPause(taskId))
        assertEquals(3, sessionDao.getChunks(taskId).size)
        assertEquals(3 * chunkSamples, sessionDao.contiguousPrefixEnd(taskId))
        sessionDao.upsertSession(parked.copy(state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM))

        // Resume: the store drives everything; output must equal baseline.
        stubStream()
        stubDecode { index -> Result.success(TranscriptionResult(text = "w$index")) }
        val resumed = request()
        assertEquals(baselineText, resumed.getOrNull())
        assertEquals(baselineCues, lastSegments)
        assertEquals("the resumed decode must start at the store's prefix end",
            3 * chunkSamples, lastStreamOffset)
        // The terminal transition deleted the session rows.
        assertNull(sessionDao.sessions[taskId])
        // Phase 4: completion clears the tracker too; a late Pause tap on
        // the finished run arms nothing.
        assertFalse("a completed session must not be pausable",
            orchestrator.requestSessionPause(taskId))
        // The no-seed rule: no stint of a session run (fresh-engage or
        // resumed) may arm the recovery seed that feeds the
        // interrupted-run dialog (the plan's correction 1; the simplify
        // round caught the fresh-engage path missing it).
        io.mockk.coVerify(exactly = 0) { transcriptTextStore.saveSeed(any()) }
        io.mockk.coVerify(exactly = 0) { preferencesManager.refreshPartialTranscriptionTimestamp() }
    }

    @Test
    fun `a caller-side cancel deletes the session, a torn-down run leaves it active`() = runTest {
        // TASK-1074: the settle is the CALLER's entry point; the cancelled
        // run itself does no Room work any more. The session delete lives
        // ONLY in settleUserCancel, so a scope teardown (which performs no
        // settle at all) leaves the session ACTIVE for recovery.
        stubStream()
        stubRow("user-cancel")
        sessionDao.upsertSession(TranscriptionSessionEntity(
            taskId = "user-cancel",
            filePath = sessionFile.absolutePath, fileSizeBytes = 10L, fileMtimeMs = 42L,
            backendId = "whisper", modelPath = "/models/whisper",
            source = "share", state = TranscriptionSessionEntity.STATE_ACTIVE,
            createdAtMs = 1L, updatedAtMs = 1L,
        ))
        orchestrator.settleUserCancel("user-cancel", errorMessage = "Transcription cancelled", durationMs = 0)
        assertNull("the caller-side cancel must delete the session",
            sessionDao.sessions["user-cancel"])

        // The teardown half is pinned against the REAL cancelled run: the
        // orchestrator's CancellationException catch must perform no Room
        // work, so a run cancelled mid-decode leaves the session and the
        // row exactly as the cold-start recovery expects them.
        val landed = recordLandedRowCloses()
        val decodeGate = CompletableDeferred<Unit>()
        var decodeReached = false
        stubDecodeFeed { samples ->
            decodeReached = true
            decodeGate.await()
            Result.success(TranscriptionResult(text = "w${samples[0].toInt()}"))
        }
        sessionDao.upsertSession(sessionIn("torn-down", TranscriptionSessionEntity.STATE_ACTIVE))
        val run = launch { runCatching { request("torn-down") } }
        testScheduler.runCurrent() // the run parks inside the first decode
        assertTrue("the run must have reached the first decode before the cancel", decodeReached)
        run.cancel()
        run.join()

        assertEquals("a torn-down run must leave the session ACTIVE for recovery",
            TranscriptionSessionEntity.STATE_ACTIVE,
            sessionDao.sessions["torn-down"]?.state)
        assertEquals("a torn-down run must close no row", emptyList<String>(), landed)
    }

    /**
     * TASK-1074: the settle runs from the CALLER's live scope in
     * production, but it must survive a caller whose own scope dies
     * MID-settle (onDestroy racing the join, the TASK-1138 abort class):
     * the NonCancellable inside must let the row close complete. The gate
     * parks the settle inside its Room write; the caller is cancelled
     * there; the write then lands anyway.
     */
    private suspend fun kotlinx.coroutines.test.TestScope.settleFromCancelledCaller(
        taskId: String,
        landed: MutableList<String>,
    ) {
        val gate = CompletableDeferred<Unit>()
        coEvery { logDao.failNonTerminal(any(), any(), any()) } coAnswers {
            gate.await()
            currentCoroutineContext().ensureActive()
            landed += firstArg<String>()
        }
        val caller = launch {
            try {
                orchestrator.settleUserCancel(taskId, errorMessage = "Transcription cancelled", durationMs = 0)
            } catch (t: Throwable) {
                // A cancellation escaping the settle would surface here.
                landed += "ESCAPED:${t.javaClass.simpleName}"
            }
        }
        testScheduler.runCurrent() // the settle is parked inside the row close
        caller.cancel()
        testScheduler.runCurrent()
        gate.complete(Unit)
        testScheduler.runCurrent()
    }

    /** Row closes that survive a Room-like cancellation check. */
    private fun recordLandedRowCloses(): MutableList<String> {
        val landed = mutableListOf<String>()
        coEvery { logDao.failNonTerminal(any(), any(), any()) } coAnswers {
            currentCoroutineContext().ensureActive()
            landed += firstArg<String>()
        }
        return landed
    }

    private fun sessionIn(taskId: String, state: String) = TranscriptionSessionEntity(
        taskId = taskId,
        filePath = sessionFile.absolutePath, fileSizeBytes = 10L, fileMtimeMs = 42L,
        backendId = "whisper", modelPath = "/models/whisper",
        source = "share", state = state,
        createdAtMs = 1L, updatedAtMs = 1L,
    )

    @Test
    fun `the settle survives a caller cancelled mid-settle`() = runTest {        // TASK-1074: the settle's NonCancellable must hold through an
        // onDestroy racing the caller's join (the TASK-1138 abort class):
        // the row close lands even though the caller died inside it.
        stubRow("cancelled-run")
        val landed = recordLandedRowCloses()
        sessionDao.upsertSession(sessionIn("cancelled-run", TranscriptionSessionEntity.STATE_COMPLETING))

        settleFromCancelledCaller("cancelled-run", landed)

        assertNull("the user cancel must delete the session", sessionDao.sessions["cancelled-run"])
        assertEquals(listOf("cancelled-run"), landed)
    }

    @Test
    fun `a client-cancel settle closes a PROCESSING row instead of the TASK-1073 zombie`() = runTest {
        // The Open Transcribe client cancel (TASK-1073): the pre-TASK-1074
        // shape had no caller-side settle, so the cancelled coroutine's
        // swallowed Room write left the row PROCESSING beside a deleted
        // spool and the cold-start sweep mislabelled it an interrupted run.
        // The settle is the one writer now: the row closes, the session
        // arm is a no-op (the origin is session-ineligible), and a row
        // text nothing extends is left untouched by the landing.
        stubRow("opent", status = "PROCESSING", result = "partial words")
        orchestrator.settleUserCancel("opent", errorMessage = "Cancelled by the client", durationMs = 0)
        io.mockk.coVerify(exactly = 1) { logDao.failNonTerminal("opent", "Cancelled by the client", 0) }
        io.mockk.coVerify(exactly = 0) { transcriptTextStore.landFullInterim("opent", any()) }
        assertNull(sessionDao.sessions["opent"])
    }

    private suspend fun chunks(taskId: String, vararg texts: String) {
        texts.forEachIndexed { i, text ->
            sessionDao.insertChunk(SessionChunkEntity(
                taskId = taskId, startSample = i * 100L, endSample = (i + 1) * 100L, text = text))
        }
    }

    @Test
    fun `a user cancel after the decode keeps the whole transcript the chunks hold`() = runTest {
        // Post-pass cancel: the chunks hold the full decode, the row lags a throttle window.
        stubRow("post-pass", status = "PROCESSING", result = "alpha")
        sessionDao.upsertSession(sessionIn("post-pass", TranscriptionSessionEntity.STATE_COMPLETING))
        chunks("post-pass", "alpha", "beta", "gamma")
        // TASK-1074: the caller settles directly, from a live scope.
        orchestrator.settleUserCancel("post-pass", errorMessage = "Transcription cancelled", durationMs = 0)

        io.mockk.coVerify { transcriptTextStore.landFullInterim("post-pass", "alpha beta gamma") }
        assertNull(sessionDao.sessions["post-pass"])
    }

    @Test
    fun `a user cancel upgrades a thinned preview row to the FULL over-cap session text`() = runTest {
        // TASK-1122 increment 3: the PROCESSING row holds only the preview
        // head during a session run. The guard compares the row text against
        // the session text with length> and startsWith: the preview IS the
        // head, so the thinned row still upgrades, and the over-cap text
        // reaches the full spill landing (one of the one-shot close arms;
        // the spill itself is proven by the store suite).
        val full = "w".repeat(
            com.antivocale.app.data.local.TranscriptTextStore.PREVIEW_CHARS + 5_000)
        stubRow("thinned", status = "PROCESSING",
            result = full.take(com.antivocale.app.data.local.TranscriptTextStore.PREVIEW_CHARS))
        sessionDao.upsertSession(sessionIn("thinned", TranscriptionSessionEntity.STATE_COMPLETING))
        chunks("thinned", full)
        // TASK-1074: the caller settles directly, from a live scope.
        orchestrator.settleUserCancel("thinned", errorMessage = "Transcription cancelled", durationMs = 0)

        io.mockk.coVerify { transcriptTextStore.landFullInterim("thinned", full) }
        assertNull(sessionDao.sessions["thinned"])
    }

    @Test
    fun `a user cancel never shortens the row text to a shorter chunk prefix`() = runTest {
        // A gap cuts the prefix short; all rows joined would extend the row, the prefix does not.
        stubRow("gapped", status = "PROCESSING", result = "alpha beta")
        sessionDao.upsertSession(sessionIn("gapped", TranscriptionSessionEntity.STATE_COMPLETING))
        sessionDao.insertChunk(SessionChunkEntity(
            taskId = "gapped", startSample = 0L, endSample = 100L, text = "alpha"))
        sessionDao.insertChunk(SessionChunkEntity(
            taskId = "gapped", startSample = 200L, endSample = 300L, text = "beta gamma delta"))
        // TASK-1074: the caller settles directly, from a live scope.
        orchestrator.settleUserCancel("gapped", errorMessage = "Transcription cancelled", durationMs = 0)

        io.mockk.coVerify(exactly = 0) { transcriptTextStore.landFullInterim("gapped", any()) }
        assertNull(sessionDao.sessions["gapped"])
    }

    @Test
    fun `a user cancel keeps row text the chunks do not extend`() = runTest {
        // Text of another provenance (a two-pass first pass) is not replaced on length alone.
        stubRow("other-text", status = "PROCESSING", result = "first pass words")
        sessionDao.upsertSession(sessionIn("other-text", TranscriptionSessionEntity.STATE_COMPLETING))
        chunks("other-text", "second", "pass", "words", "and", "more")
        // TASK-1074: the caller settles directly, from a live scope.
        orchestrator.settleUserCancel("other-text", errorMessage = "Transcription cancelled", durationMs = 0)

        io.mockk.coVerify(exactly = 0) { transcriptTextStore.landFullInterim("other-text", any()) }
    }

    @Test
    fun `a user cancel deletes the session before the row closes and clears the recovery seed`() = runTest {
        // A death between the writes must never leave a resumable cancelled run or a stale seed.
        stubRow("ordered", status = "PROCESSING")
        var sessionAtRowClose: TranscriptionSessionEntity? = null
        coEvery { logDao.failNonTerminal("ordered", any(), any()) } coAnswers {
            sessionAtRowClose = sessionDao.sessions["ordered"]
        }
        sessionDao.upsertSession(sessionIn("ordered", TranscriptionSessionEntity.STATE_ACTIVE))
        // TASK-1074: the caller settles directly, from a live scope.
        orchestrator.settleUserCancel("ordered", errorMessage = "Transcription cancelled", durationMs = 0)

        io.mockk.coVerify { logDao.failNonTerminal("ordered", any(), any()) }
        assertNull("the session must be gone when the row closes", sessionAtRowClose)
        io.mockk.coVerify { preferencesManager.clearPartialTranscriptionState() }
    }

    @Test
    fun `a user cancel never rewrites a paused row`() = runTest {
        // The provenance guard: a PAUSED row is not in CANCEL_TEXT_STATUSES,
        // so its text and partial flag stay as the pause left them.
        stubRow("parked", status = "PAUSED", result = "alpha")
        sessionDao.upsertSession(sessionIn("parked", TranscriptionSessionEntity.STATE_ACTIVE))
        chunks("parked", "alpha", "beta")
        // TASK-1074: the caller settles directly, from a live scope.
        orchestrator.settleUserCancel("parked", errorMessage = "Transcription cancelled", durationMs = 0)

        io.mockk.coVerify(exactly = 0) { transcriptTextStore.landFullInterim("parked", any()) }
    }

    @Test
    fun `a failing row write on a user cancel neither escapes nor keeps the session`() = runTest {
        // An escaping Room failure would replace the CancellationException and fail the queue.
        stubRow("db-full")
        coEvery { logDao.failNonTerminal("db-full", any(), any()) } throws IllegalStateException("disk full")
        sessionDao.upsertSession(sessionIn("db-full", TranscriptionSessionEntity.STATE_ACTIVE))
        // TASK-1074: the caller settles directly, from a live scope.
        val escaped = runCatching { orchestrator.settleUserCancel("db-full", errorMessage = "Transcription cancelled", durationMs = 0) }.exceptionOrNull()

        assertNull("a row-write failure must not escape the settle", escaped)
        assertNull(sessionDao.sessions["db-full"])
    }

    /**
     * TASK-1132: the ask-5 hole. TASK-1122 increment 3 thinned the
     * PROCESSING row to the preview, and the cancel close's only upgrade
     * source is the SESSION text: a sessionless run has none, and a
     * measured-engage session's ledger starts at the engage boundary so
     * [SessionDao.contiguousPrefixRows] refuses it (empty assembly). Both
     * shapes used to keep everything (the row carried the full text
     * pre-increment-3); the pipeline's in-memory accumulator is the only
     * full copy left, and it must land under NonCancellable before the
     * seed clear drops the other one.
     */
    @Test
    fun `a user cancel on a sessionless run lands the accumulated text, not just the preview`() = runTest {
        val full = "w".repeat(
            com.antivocale.app.data.local.TranscriptTextStore.PREVIEW_CHARS + 120_000)
        stubRow("sessionless", status = "PROCESSING",
            result = full.take(com.antivocale.app.data.local.TranscriptTextStore.PREVIEW_CHARS))
        orchestrator.publishRunAccumulatedText("sessionless") { full }
        // TASK-1074: the caller settles directly, from a live scope.
        orchestrator.settleUserCancel("sessionless", errorMessage = "Transcription cancelled", durationMs = 0)

        io.mockk.coVerify { transcriptTextStore.landFullInterim("sessionless", full) }
        io.mockk.coVerify { preferencesManager.clearPartialTranscriptionState() }
    }

    @Test
    fun `a user cancel on a measured-engage run lands the accumulated text`() = runTest {
        // The measured-engage ledger: chunk rows exist but anchor PAST
        // sample 0, so the contiguous-prefix walk (correctly) refuses them
        // and the assembled session text is empty.
        val full = "w".repeat(
            com.antivocale.app.data.local.TranscriptTextStore.PREVIEW_CHARS + 120_000)
        stubRow("measured", status = "PROCESSING",
            result = full.take(com.antivocale.app.data.local.TranscriptTextStore.PREVIEW_CHARS))
        sessionDao.upsertSession(sessionIn("measured", TranscriptionSessionEntity.STATE_ACTIVE))
        sessionDao.insertChunk(SessionChunkEntity(
            taskId = "measured",
            startSample = 30L * 16000L, endSample = 30L * 16000L + 100L,
            text = "tail words past the engage boundary"))
        orchestrator.publishRunAccumulatedText("measured") { full }
        // TASK-1074: the caller settles directly, from a live scope.
        orchestrator.settleUserCancel("measured", errorMessage = "Transcription cancelled", durationMs = 0)

        io.mockk.coVerify { transcriptTextStore.landFullInterim("measured", full) }
        assertNull("the session still goes on cancel", sessionDao.sessions["measured"])
    }

    @Test
    fun `an honest-session cancel keeps the session text as the landing source`() = runTest {
        // The existing guard must stay primary: the ledger's assembly wins
        // over the accumulator even when both extend the row.
        stubRow("honest", status = "PROCESSING", result = "alpha")
        sessionDao.upsertSession(sessionIn("honest", TranscriptionSessionEntity.STATE_COMPLETING))
        chunks("honest", "alpha", "beta", "gamma")
        orchestrator.publishRunAccumulatedText("honest") { "zeta eta theta iota" }
        // TASK-1074: the caller settles directly, from a live scope.
        orchestrator.settleUserCancel("honest", errorMessage = "Transcription cancelled", durationMs = 0)

        io.mockk.coVerify { transcriptTextStore.landFullInterim("honest", "alpha beta gamma") }
        io.mockk.coVerify(exactly = 0) { transcriptTextStore.landFullInterim("honest", "zeta eta theta iota") }
    }

    @Test
    fun `a user cancel keeps row text the accumulated text does not extend`() = runTest {
        // The same provenance discipline the session-text guard carries: a
        // shorter or divergent in-memory text never replaces the row's.
        stubRow("no-ext", status = "PROCESSING", result = "first pass words")
        orchestrator.publishRunAccumulatedText("no-ext") { "shorter" }
        // TASK-1074: the caller settles directly, from a live scope.
        orchestrator.settleUserCancel("no-ext", errorMessage = "Transcription cancelled", durationMs = 0)

        io.mockk.coVerify(exactly = 0) { transcriptTextStore.landFullInterim("no-ext", any()) }

        stubRow("divergent", status = "PROCESSING", result = "first pass words")
        orchestrator.publishRunAccumulatedText("divergent") { "totally different and much longer text" }
        // TASK-1074: the caller settles directly, from a live scope.
        orchestrator.settleUserCancel("divergent", errorMessage = "Transcription cancelled", durationMs = 0)

        io.mockk.coVerify(exactly = 0) { transcriptTextStore.landFullInterim("divergent", any()) }
    }

    /**
     * The id half of the same discipline: the publication is keyed by the
     * owning task id, and the read DISCARDS a foreign run's text. On an
     * empty or preview row the extendsRow guard is vacuous
     * (startsWith("")), so without the id key a stale publication consumed
     * by a later cancel would land the WRONG run's text on this row.
     */
    @Test
    fun `a stale accumulated text from another task never lands on this row`() = runTest {
        val foreign = "w".repeat(
            com.antivocale.app.data.local.TranscriptTextStore.PREVIEW_CHARS + 120_000)
        stubRow("task-b", status = "PROCESSING", result = "")
        // Task A's publication is still live (its run unwound without the
        // finally clear, or a direct processRequest re-published since);
        // task B's cancel must not consume it.
        orchestrator.publishRunAccumulatedText("task-a") { foreign }
        // TASK-1074: the caller settles directly, from a live scope.
        orchestrator.settleUserCancel("task-b", errorMessage = "Transcription cancelled", durationMs = 0)

        io.mockk.coVerify(exactly = 0) { transcriptTextStore.landFullInterim("task-b", any()) }
    }

    @Test
    fun `a decode that ends far short of the header parks instead of reporting success`() = runTest {
        // The 3h device-leg class: the header promises 2400s, the stream
        // delivers 3 of 6 chunks then EOS. The early-EOS guard must park
        // (text kept, resumable), never complete SUCCESS at 50%.
        stubStream()
        every { audioPreprocessor.prepareAudioStream(
            any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            val offset = arg<Long>(8)
            flow {
                lastStreamOffset = offset
                emit(AudioPreprocessor.StreamEvent.Header(AudioPreprocessor.StreamHeader(
                    sampleRate = 16000,
                    totalDurationSeconds = 2400.0,
                    expectedChunkCount = 6,
                    startOffsetSamples = offset,
                )))
                val firstKept = (offset / chunkSamples).toInt()
                // TRUNCATION: deliver only 3 chunks from the offset
                for (i in firstKept until firstKept + 3) {
                    emit(AudioPreprocessor.StreamEvent.Chunk(AudioPreprocessor.StreamChunk(
                        samples = chunkAt(i),
                        sampleRate = 16000,
                        chunkIndex = i - firstKept,
                        isLast = i == firstKept + 2,
                    )))
                }
            }
        }
        stubDecode { index -> Result.success(TranscriptionResult(text = "w$index")) }
        stubRow(taskId)
        val result = request()
        assertTrue("the truncated run parks, not succeeds", result.isFailure)
        val parked = sessionDao.sessions[taskId]
        assertNotNull(parked)
        assertEquals(TranscriptionSessionEntity.STATE_PAUSED_USER, parked!!.state)
        assertEquals("3 chunks checkpointed", 3, sessionDao.getChunks(taskId).size)
        io.mockk.coVerify(atLeast = 1) { logDao.parkProcessingAsPaused(taskId, any()) }
    }

    @Test
    fun `a decode shortfall within the drift tolerance completes success`() = runTest {
        // A 60s shortfall (tag drift / resampler fuzz) must not park: the
        // guard's tolerance band. Header 2400s, delivered 2340s.
        stubStream()
        every { audioPreprocessor.prepareAudioStream(
            any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            flow {
                emit(AudioPreprocessor.StreamEvent.Header(AudioPreprocessor.StreamHeader(
                    sampleRate = 16000,
                    totalDurationSeconds = 2400.0,
                    expectedChunkCount = 6,
                    startOffsetSamples = 0L,
                )))
                // 59 of the 60 full chunks = 2360s of 2400s: 40s short,
                // inside the 60s tolerance (the tag-drift class).
                for (i in 0 until chunkCount - 1) {
                    emit(AudioPreprocessor.StreamEvent.Chunk(AudioPreprocessor.StreamChunk(
                        samples = chunkAt(i),
                        sampleRate = 16000,
                        chunkIndex = i,
                        isLast = i == chunkCount - 2,
                    )))
                }
            }
        }
        stubDecode { index -> Result.success(TranscriptionResult(text = "w$index")) }
        val result = request("tolerated-drift")
        assertEquals((0 until chunkCount - 1).joinToString(" ") { "w$it" }, result.getOrNull())
        assertNull("no session survives the completed run", sessionDao.sessions["tolerated-drift"])
    }

    @Test
    fun `a stint whose majority of chunks fail at inference parks instead of partial success`() = runTest {
        // The 3h05 pause-leg class: the decode is COMPLETE (the early-EOS
        // guard's domain never fires) but the engine fails every call past
        // an offset, each failure retried and failing again. The run must
        // park (text kept, resumable), never complete a partial SUCCESS at
        // half the content. Chunks 29..59 fail: 31 of 60 sits strictly over
        // the majority threshold (exactly half must NOT park).
        stubStream()
        stubPoisonedFrom(29)
        stubRow(taskId)
        val result = request()
        assertTrue("the majority-failed run parks, not succeeds", result.isFailure)
        val parked = sessionDao.sessions[taskId]
        assertNotNull(parked)
        assertEquals(TranscriptionSessionEntity.STATE_PAUSED_USER, parked!!.state)
        assertEquals("successful chunks checkpointed", 29, sessionDao.getChunks(taskId).size)
        assertEquals(29 * chunkSamples, sessionDao.contiguousPrefixEnd(taskId))
        io.mockk.coVerify(atLeast = 1) { logDao.parkProcessingAsPaused(taskId, any()) }
    }

    /**
     * Parks the stint after chunk [parkAt] with chunk [blank] decoding blank.
     * Fresh arrays per chunk: the shared fixture array is overwritten by the
     * next emission, so a held chunk's ladder would decode the NEXT chunk's
     * marker. Any feed containing [blank]'s marker (the chunk itself or a
     * ladder feed around it) decodes blank.
     */
    private suspend fun parkWithBlankChunk(blank: Int, parkAt: Int): TranscriptionSessionEntity {
        stubStream { i -> FloatArray(chunkSamples.toInt()).also { it[0] = i.toFloat() } }
        stubDecodeFeed { samples ->
            val index = samples[0].toInt()
            if (index == parkAt) {
                assertTrue("a mid-stint pause must arm", orchestrator.requestSessionPause(taskId))
            }
            if (samples.any { it == blank.toFloat() }) Result.success(TranscriptionResult(text = ""))
            else Result.success(TranscriptionResult(text = "w$index"))
        }
        assertTrue(request().isFailure)
        return sessionDao.sessions[taskId]!!
    }

    @Test
    fun `a blank chunk keeps the checkpoint prefix walking past it`() = runTest {
        // TASK-1065: a blank chunk wrote no row, so the prefix stopped there
        // and a resume re-decoded everything after it (58 of 60 min on device).
        orchestrator.emptyChunkRecoveryEnabled = false
        val parked = parkWithBlankChunk(blank = 1, parkAt = 4)
        assertEquals(5 * chunkSamples, sessionDao.contiguousPrefixEnd(taskId))
        assertEquals("", sessionDao.getChunks(taskId).single { it.startSample == chunkSamples }.text)
        assertEquals(1, parked.blankChunkCount)
        sessionDao.upsertSession(parked.copy(state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM))

        stubStream()
        stubDecode { index -> Result.success(TranscriptionResult(text = "w$index")) }
        stubRow(taskId, status = "PROCESSING")
        val written = io.mockk.slot<com.antivocale.app.data.local.RunTerminalColumns>()
        io.mockk.coEvery { logDao.updateRunTerminal(any(), capture(written)) } returns 0
        val resumed = request()
        assertEquals("the resume starts past the blank chunk", 5 * chunkSamples, lastStreamOffset)
        assertEquals(expectedText(setOf(1)), resumed.getOrNull())
        assertEquals("the prefix blank still counts in the delivered run", 1,
            com.antivocale.app.data.local.ProcessingContextConverter
                .fromJson(written.captured.processingContext)?.blankChunks)
    }

    @Test
    fun `a chunk the empty-chunk ladder leaves blank keeps the prefix walking too`() = runTest {
        // The held arm: the ladder resolves the blank when the next chunk
        // arrives, before that chunk decodes; its empty row must land.
        val parked = parkWithBlankChunk(blank = 1, parkAt = 4)
        assertEquals(5 * chunkSamples, sessionDao.contiguousPrefixEnd(taskId))
        assertEquals("", sessionDao.getChunks(taskId).single { it.startSample == chunkSamples }.text)
        assertEquals(1, parked.blankChunkCount)
    }

    @Test
    fun `a minority-failed stint still completes partial success`() = runTest {
        // The tolerance arm: two failed chunks of 60 (3%) stay the per-chunk
        // non-fatal behavior (SUCCESS, isPartial, counted failures), exactly
        // as before the guard.
        stubStream()
        stubDecode { index ->
            if (index == 7 || index == 21) Result.failure(IllegalStateException("transient"))
            else Result.success(TranscriptionResult(text = "w$index"))
        }
        val result = request("minority-fail")
        assertEquals(expectedText(setOf(7, 21)), result.getOrNull())
        assertTrue("a minority-failed run is still marked partial", lastIsPartial)
        assertEquals(2, lastFailedChunkCount)
        assertNull("no session survives the completed run", sessionDao.sessions["minority-fail"])
    }

    @Test
    fun `a resumed stint with inherited majority failures completes and reports only its own`() = runTest {
        // Two pins on the stint-local choice, shaped so BOTH discriminate.
        // Stint 1: chunks 0..28 succeed, 29..57 FAIL (29), 58 succeeds and
        // requests the pause; the park row therefore carries
        // failedChunkCount=29 (written by 58's checkpoint, past the
        // failures) while the contiguous prefix stays at 29 chunks.
        // RATIO: the resume re-runs 29..59; cumulative counting (29
        // inherited + 2 new = 31 failed of 60 processed, a majority) would
        // park the healing stint forever, stint-local counting (2/31)
        // completes it. REPORTING: the completed run owes only its OWN two
        // unresolved failures (failedChunkCount 2, never the 31 cumulative
        // ghost count).
        stubStream()
        stubDecode { index ->
            if (index == 58) {
                assertTrue("a mid-stint pause must arm", orchestrator.requestSessionPause(taskId))
            }
            if (index in 29..57) Result.failure(IllegalStateException("engine poisoned"))
            else Result.success(TranscriptionResult(text = "w$index"))
        }
        stubRow(taskId)
        assertTrue(request().isFailure)
        val parked = sessionDao.sessions[taskId]!!
        assertEquals(TranscriptionSessionEntity.STATE_PAUSED_USER, parked.state)
        assertEquals("the park row carries the inherited failures (29, checkpointed past them)",
            29, parked.failedChunkCount)
        assertEquals("the contiguous prefix stops at the first failure",
            29 * chunkSamples, sessionDao.contiguousPrefixEnd(taskId))

        // What the cold-start recovery writes after a process death.
        sessionDao.upsertSession(parked.copy(state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM))
        stubStream()
        stubDecode { index ->
            if (index == 40 || index == 50) Result.failure(IllegalStateException("transient"))
            else Result.success(TranscriptionResult(text = "w$index"))
        }
        val resumed = request()
        assertEquals(expectedText(setOf(40, 50)), resumed.getOrNull())
        assertEquals("the resumed decode starts at the store's prefix end",
            29 * chunkSamples, lastStreamOffset)
        assertTrue("the two still-missing chunks mark the run partial", lastIsPartial)
        assertEquals("only the stint's own failures report (never the 31 cumulative)",
            2, lastFailedChunkCount)
        assertNull("the terminal transition deleted the session rows", sessionDao.sessions[taskId])
    }

    /** TASK-1077: stint 1 that fails chunk [failAt] (rowless) and parks at
     *  chunk [parkAt]'s decode arm (honored at [parkAt]+1's arrival),
     *  leaving the prefix 0..failAt-1 and a banked tail behind. */
    private suspend fun parkAroundGap(failAt: Int, parkAt: Int): TranscriptionSessionEntity {
        stubStream()
        stubDecode { index ->
            if (index == parkAt) {
                assertTrue("a mid-stint pause must arm", orchestrator.requestSessionPause(taskId))
            }
            if (index == failAt) Result.failure(IllegalStateException("transient"))
            else Result.success(TranscriptionResult(text = "w$index"))
        }
        stubRow(taskId)
        assertTrue(request().isFailure)
        return sessionDao.sessions[taskId]!!
    }

    @Test
    fun `a resumed stint banks the tail past a failed chunk instead of re-decoding it`() = runTest {
        // TASK-1077: stint 1 fails chunk 3 and parks at chunk 9's arrival;
        // rows 0-2 and the tail 4-8 survive. The resume decodes ONLY the gap
        // (chunk 3, still failing) and banks the stored tail: the backend
        // never sees the tail's markers, and the delivery is the baseline
        // minus the still-missing chunk 3.
        val parked = parkAroundGap(failAt = 3, parkAt = 8)
        assertEquals(1, parked.failedChunkCount)
        assertEquals("rows 0-2 plus the tail 4-8", 8, sessionDao.getChunks(taskId).size)
        sessionDao.upsertSession(parked.copy(state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM))

        // The fed markers are recorded in the decode answer (the shared
        // fixture array is read at call time); mockk must NOT see fresh
        // per-chunk arrays here, it retains recorded arguments and 50+ of
        // them at 2.5MB each OOM the test JVM.
        stubStream()
        val fedMarkers = mutableListOf<Int>()
        stubDecodeFeed { samples ->
            val index = samples[0].toInt()
            fedMarkers += index
            if (index == 3) Result.failure(IllegalStateException("transient"))
            else Result.success(TranscriptionResult(text = "w$index"))
        }
        val resumed = request()
        assertEquals("the resumed decode still starts at the store's prefix end",
            3 * chunkSamples, lastStreamOffset)
        assertEquals(expectedText(setOf(3)), resumed.getOrNull())
        // The feed count the bank buys: chunk 3 twice (attempt + retry) plus
        // chunks 9..59 once. Unbanked, the tail 4-8 would add 5 more.
        assertEquals(53, fedMarkers.size)
        assertFalse("the backend was never fed the banked tail markers",
            fedMarkers.any { it in 4..8 })
    }

    @Test
    fun `the checkpoint prefix walks through banked rows after the gap heals`() = runTest {
        // TASK-1077: the same gap shape; the resumed stint heals chunk 3,
        // banks the stored tail 4-8 (never re-decoded), and decodes chunk 9
        // fresh before the pause lands at chunk 10's arrival. The NEXT
        // resume's prefix walk must chain THROUGH the banked stint-1 rows:
        // 0-2 (stint 1), 3 (healed), 4-8 (banked stint-1 rows), 9 (fresh).
        parkAroundGap(failAt = 3, parkAt = 8).let { parked ->
            sessionDao.upsertSession(parked.copy(state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM))
        }
        stubStream()
        stubDecode { index ->
            if (index == 9) {
                assertTrue("a mid-stint pause must arm", orchestrator.requestSessionPause(taskId))
            }
            Result.success(TranscriptionResult(text = "w$index"))
        }
        stubRow(taskId, status = "PROCESSING")
        assertTrue(request().isFailure)
        assertEquals("the prefix walk chains through the healed gap and the banked tail",
            10 * chunkSamples, sessionDao.contiguousPrefixEnd(taskId))
    }

    @Test
    fun `healing the inherited gap drops the stored failed count`() = runTest {
        // TASK-1077 counter law: stint 1's failedChunkCount is 1 (the gap at
        // chunk 3). The resumed stint's chunk 3 lands exactly on the seed
        // gap's bounds (a HEAL), so unresolvedFailures drops to 0 and every
        // later checkpoint stores 0 on the parked row.
        parkAroundGap(failAt = 3, parkAt = 8).let { parked ->
            sessionDao.upsertSession(parked.copy(state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM))
        }
        stubStream()
        stubDecode { index ->
            // The arm sits on chunk 9, a chunk the resume DECODES (4-8 are
            // banked, their decode answer never runs); the park lands at
            // chunk 10's arrival and leaves the counters observable.
            if (index == 9) {
                assertTrue("a mid-stint pause must arm", orchestrator.requestSessionPause(taskId))
            }
            Result.success(TranscriptionResult(text = "w$index"))
        }
        stubRow(taskId, status = "PROCESSING")
        assertTrue(request().isFailure)
        val parked2 = sessionDao.sessions[taskId]!!
        assertEquals("the healed gap must not stay counted",
            0, parked2.failedChunkCount)
    }

    @Test
    fun `a resume that parks before the tail persists the stored blank count`() = runTest {
        // TASK-1077 blank law (simplify round): stint 1 fails chunk 3 (the
        // gap caps the prefix at rows 0-2) and writes one BLANK tail row
        // (chunk 4); stored blankChunkCount is 1. The resume decodes only the
        // gap (chunk 3) and parks on its arrival, BEFORE consuming the blank
        // tail row: the seed subtracted it, nothing re-counted it, and the
        // checkpoint must add it back or every such resume compounds +1 (the
        // pre-fix shape read the pending list before filling it and persisted
        // stored+1 here).
        // Ladder OFF (the sibling blank tests' own switch): the blank then
        // lands through recordBlankChunk on the chunk's own feed, which the
        // SHARED fixture array serves correctly, and the stint allocates no
        // fresh 2.5MB arrays per chunk (the ladder-required fresh arrays
        // OOM the shared test fork when this class runs late in the suite;
        // the ladder-path blank tail is pinned by the banked-blank test).
        orchestrator.emptyChunkRecoveryEnabled = false
        stubStream()
        stubDecodeFeed { samples ->
            val index = samples[0].toInt()
            if (index == 8) {
                assertTrue("a mid-stint pause must arm", orchestrator.requestSessionPause(taskId))
            }
            if (index == 3) Result.failure(IllegalStateException("transient"))
            else if (samples.any { it == 4f }) Result.success(TranscriptionResult(text = ""))
            else Result.success(TranscriptionResult(text = "w$index"))
        }
        stubRow(taskId)
        assertTrue(request().isFailure)
        val parked = sessionDao.sessions[taskId]!!
        assertEquals(1, parked.blankChunkCount)
        sessionDao.upsertSession(parked.copy(state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM))

        stubStream()
        stubDecode { index ->
            if (index == 3) {
                assertTrue("a mid-stint pause must arm", orchestrator.requestSessionPause(taskId))
            }
            Result.success(TranscriptionResult(text = "w$index"))
        }
        stubRow(taskId, status = "PROCESSING")
        assertTrue(request().isFailure)
        val parked2 = sessionDao.sessions[taskId]!!
        assertEquals("an unconsumed tail blank must not compound the stored count",
            1, parked2.blankChunkCount)
    }

    @Test
    fun `healing a two-chunk gap drops both stored failures`() = runTest {
        // TASK-1077 code review (2026-12-07): a gap left by TWO adjacent
        // failed chunks carries failedChunkCount 2; the resume heals both
        // (the closing chunk lands on the gap's end under the aligned
        // grid), so the gap's whole share resolves at once. A once-only
        // decrement would park with a ghost 1 and nothing missing.
        stubStream()
        stubDecode { index ->
            if (index == 8) {
                assertTrue("a mid-stint pause must arm", orchestrator.requestSessionPause(taskId))
            }
            if (index == 3 || index == 4) Result.failure(IllegalStateException("transient"))
            else Result.success(TranscriptionResult(text = "w$index"))
        }
        stubRow(taskId)
        assertTrue(request().isFailure)
        val parked = sessionDao.sessions[taskId]!!
        assertEquals("two adjacent failures count twice", 2, parked.failedChunkCount)
        sessionDao.upsertSession(parked.copy(state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM))

        stubStream()
        stubDecode { index ->
            if (index == 9) {
                assertTrue("a mid-stint pause must arm", orchestrator.requestSessionPause(taskId))
            }
            Result.success(TranscriptionResult(text = "w$index"))
        }
        stubRow(taskId, status = "PROCESSING")
        assertTrue(request().isFailure)
        val parked2 = sessionDao.sessions[taskId]!!
        assertEquals("the healed two-chunk gap must clear both failures",
            0, parked2.failedChunkCount)
    }

    @Test
    fun `re-failing the inherited gap counts once`() = runTest {
        // TASK-1077 counter law: stint 1 parks with failedChunkCount 1 (the
        // gap at chunk 3, rows 0-2 and 4 behind it). The resume re-fails
        // chunk 3: a RE-FAIL inside the seed gap increments nothing, and the
        // later fresh chunks (5-7) checkpoint the still-1 count. A double
        // count would read 2.
        stubStream()
        stubDecode { index ->
            if (index == 4) {
                assertTrue("a mid-stint pause must arm", orchestrator.requestSessionPause(taskId))
            }
            if (index == 3) Result.failure(IllegalStateException("transient"))
            else Result.success(TranscriptionResult(text = "w$index"))
        }
        stubRow(taskId)
        assertTrue(request().isFailure)
        val parked = sessionDao.sessions[taskId]!!
        assertEquals(1, parked.failedChunkCount)
        sessionDao.upsertSession(parked.copy(state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM))

        stubStream()
        stubDecode { index ->
            if (index == 7) {
                assertTrue("a mid-stint pause must arm", orchestrator.requestSessionPause(taskId))
            }
            if (index == 3) Result.failure(IllegalStateException("still poisoned"))
            else Result.success(TranscriptionResult(text = "w$index"))
        }
        stubRow(taskId, status = "PROCESSING")
        assertTrue(request().isFailure)
        val parked2 = sessionDao.sessions[taskId]!!
        assertEquals("a re-fail must count once, never twice",
            1, parked2.failedChunkCount)
    }

    @Test
    fun `a completing resume reports the stored unresolved count`() = runTest {
        // TASK-1077: a hand-planted store with TWO open gaps (chunks 3 and 5
        // rowless, rows 4 and 6..59 present) and failedChunkCount 2. The
        // resume re-fails both gaps (inherited, no increment), banks the
        // stored tail, and completes: the delivery reports exactly the
        // stored unresolved 2, never the cumulative re-fail count.
        stubStream()
        lastStreamOffset = -1L
        var cursor = 0L
        for (i in 0 until chunkCount) {
            if (i != 3 && i != 5) {
                sessionDao.insertChunk(SessionChunkEntity(
                    taskId = taskId, startSample = cursor,
                    endSample = cursor + chunkSamples, text = "w$i",
                    // The real checkpoint carries the chunk's cues; the
                    // TASK-910 paragraph-break rendering reads them, so the
                    // planted rows must carry them for the gap breaks.
                    cuesJson = com.antivocale.app.data.local.TimedSegmentsConverter.toJson(
                        listOf(expectedCue(i)))))
            }
            cursor += chunkSamples
        }
        sessionDao.upsertSession(TranscriptionSessionEntity(
            taskId = taskId,
            filePath = sessionFile.absolutePath,
            fileSizeBytes = sessionFile.length(), fileMtimeMs = sessionFile.lastModified(),
            backendId = "whisper", modelPath = "/models/whisper",
            source = "share", state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM,
            totalOutputSamples = cursor,
            failedChunkCount = 2,
            createdAtMs = 1L, updatedAtMs = 1L,
        ))
        stubRow(taskId)
        stubStream()
        stubDecode { index ->
            if (index == 3 || index == 5) Result.failure(IllegalStateException("engine poisoned"))
            else Result.success(TranscriptionResult(text = "w$index"))
        }
        val resumed = request()
        assertEquals(expectedText(setOf(3, 5)), resumed.getOrNull())
        assertTrue("the two unresolved gaps mark the run partial", lastIsPartial)
        assertEquals("the stored unresolved count rides through, not the cumulative 4",
            2, lastFailedChunkCount)
        assertNull("the completed resume deletes the session rows", sessionDao.sessions[taskId])
    }

    @Test
    fun `a stale orphan row from an older grid never banks`() = runTest {
        // TASK-1077 trust rule: the orphan's boundaries are off-grid, so the
        // exact-match bank refuses it: chunk 4's range is FED and lands
        // exactly once, and the orphan's text never reaches the transcript.
        stubStream()
        lastStreamOffset = -1L
        for (i in 0 until 3) {
            sessionDao.insertChunk(SessionChunkEntity(
                taskId = taskId, startSample = i * chunkSamples,
                endSample = (i + 1) * chunkSamples, text = "w$i"))
        }
        sessionDao.insertChunk(SessionChunkEntity(
            taskId = taskId,
            startSample = 4 * chunkSamples + 1_000L,
            endSample = 4 * chunkSamples + 2_000L,
            text = "stale-orphan"))
        sessionDao.upsertSession(TranscriptionSessionEntity(
            taskId = taskId,
            filePath = sessionFile.absolutePath,
            fileSizeBytes = sessionFile.length(), fileMtimeMs = sessionFile.lastModified(),
            backendId = "whisper", modelPath = "/models/whisper",
            source = "share", state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM,
            totalOutputSamples = chunkCount * chunkSamples,
            createdAtMs = 1L, updatedAtMs = 1L,
        ))
        stubRow(taskId)
        // Fed markers recorded in the answer (mockk retains recorded
        // arguments; fresh per-chunk arrays would OOM the test JVM).
        stubStream()
        val fedMarkers = mutableListOf<Int>()
        stubDecodeFeed { samples ->
            val index = samples[0].toInt()
            fedMarkers += index
            Result.success(TranscriptionResult(text = "w$index"))
        }
        val resumed = request()
        assertEquals(expectedText(), resumed.getOrNull())
        assertFalse("the orphan's text must never surface",
            resumed.getOrNull()!!.contains("stale-orphan"))
        // The off-grid range IS fed and appears exactly once (chunks 3..59,
        // all fed; the orphan banked nothing).
        assertEquals(57, fedMarkers.size)
        assertEquals(listOf(4), fedMarkers.filter { it == 4 })
    }

    @Test
    fun `a banked blank tail row is neither re-inferred nor double-counted`() = runTest {
        // TASK-1077: stint 1 fails chunk 3 and blanks chunk 4 (TASK-1065's
        // empty row), then parks. The resume heals 3, BANKS the blank row 4
        // (never re-inferred, counted exactly once as a blank), and
        // completes with the blank riding the delivered stint counts.
        orchestrator.emptyChunkRecoveryEnabled = false
        stubStream()
        stubDecodeFeed { samples ->
            val index = samples[0].toInt()
            if (index == 6) {
                assertTrue("a mid-stint pause must arm", orchestrator.requestSessionPause(taskId))
            }
            when {
                index == 3 -> Result.failure(IllegalStateException("transient"))
                index == 4 -> Result.success(TranscriptionResult(text = ""))
                else -> Result.success(TranscriptionResult(text = "w$index"))
            }
        }
        stubRow(taskId)
        assertTrue(request().isFailure)
        val parked = sessionDao.sessions[taskId]!!
        assertEquals(1, parked.failedChunkCount)
        assertEquals(1, parked.blankChunkCount)
        assertEquals("the blank tail row survived",
            "", sessionDao.getChunks(taskId).single { it.startSample == 4 * chunkSamples }.text)
        sessionDao.upsertSession(parked.copy(state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM))

        stubRow(taskId, status = "PROCESSING")
        val written = io.mockk.slot<com.antivocale.app.data.local.RunTerminalColumns>()
        io.mockk.coEvery { logDao.updateRunTerminal(any(), capture(written)) } returns 0
        // Fed markers recorded in the answer (mockk retains recorded
        // arguments; fresh per-chunk arrays would OOM the test JVM).
        stubStream()
        val fedMarkers = mutableListOf<Int>()
        stubDecodeFeed { samples ->
            val index = samples[0].toInt()
            fedMarkers += index
            Result.success(TranscriptionResult(text = "w$index"))
        }
        val resumed = request()
        assertEquals(expectedText(setOf(4)), resumed.getOrNull())
        // chunk 3 once (healed) plus chunks 7..59; the blank 4-6 tail is
        // banked, never re-inferred.
        assertEquals(54, fedMarkers.size)
        assertFalse("the blank tail row is never re-inferred",
            fedMarkers.contains(4))
        assertEquals("the banked blank counts exactly once in the delivered run",
            1, com.antivocale.app.data.local.ProcessingContextConverter
                .fromJson(written.captured.processingContext)?.blankChunks)
    }

    @Test
    fun `a short run engages no session`() = runTest {
        every { audioPreprocessor.getAudioDuration(sessionFile.absolutePath) } returns 12.0
        stubStream()
        val result = request("short-run")
        assertEquals((0 until chunkCount).joinToString(" ") { "w$it" }, result.getOrNull())
        assertTrue(sessionDao.sessions.isEmpty())
    }

    @Test
    fun `a non-session origin engages no session even on long audio`() = runTest {
        // Tasker requests carry NO source and are excluded by the gate.
        stubStream()
        val result = orchestrator.processRequest(
            taskId = "tasker-run", requestType = "audio",
            filePath = sessionFile.absolutePath,
            overrides = RequestOverrides(source = null, sourcePackage = null),
            queuePosition = 1, queueTotal = 1,
            context = mockk(relaxed = true), cacheDir = java.io.File("/tmp"),
            listener = listener, coroutineScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
        )
        assertTrue(result.isSuccess)
        assertTrue(sessionDao.sessions.isEmpty())
    }

    @Test
    fun `a lying short claim engages the session at the measured threshold and the resume redecodes from the start`() = runTest {
        // TASK-1128 (GH #91 class): the probe READ the tag (1200s, under
        // the 30-minute engage floor), so the dispatch built no sessionRun
        // and the header arm cannot engage; the decode then runs 2400s of
        // chunks anyway. The decoded sample counter is the one authority
        // the lie cannot reach: the session engages at the first chunk
        // boundary past the threshold, the run becomes pausable, and the
        // parked resume re-decodes from sample 0 (the checkpoint ledger
        // starts at the engage boundary, so the contiguous-prefix walk
        // finds the head gap and restarts the decode at zero).
        every { audioPreprocessor.getAudioDuration(sessionFile.absolutePath) } returns 1200.0
        stubStream(headerDurationSeconds = 1200.0)
        var pauseAsked = false
        stubDecode { index ->
            if (index == 46 && !pauseAsked) {
                pauseAsked = true
                assertTrue("the measured engage made the run pausable",
                    orchestrator.requestSessionPause(taskId))
            }
            Result.success(TranscriptionResult(text = "w$index"))
        }
        assertTrue(request().isFailure) // the park sentinel
        val parked = sessionDao.sessions[taskId]
        assertNotNull("the session engaged at the measured threshold", parked)
        assertEquals(TranscriptionSessionEntity.STATE_PAUSED_USER, parked!!.state)
        // Chunk 44's arrival takes the running total to exactly 1800s, so
        // the ledger holds chunks 44-46 (the pause is honored at 47); its
        // first row starts at the engage boundary, not sample 0, so the
        // contiguous-prefix walk finds the head gap and anchors nothing.
        assertEquals(3, sessionDao.getChunks(taskId).size)
        assertEquals(0L, sessionDao.contiguousPrefixEnd(taskId))
        sessionDao.upsertSession(parked.copy(state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM))
        // Resume: the ledger's first row starts at the engage boundary, not
        // 0, so the prefix walk is empty and the stint re-decodes the file.
        val resumed = request()
        assertEquals(expectedText(), resumed.getOrNull())
        assertEquals("the head gap restarts the decode at sample 0", 0L, lastStreamOffset)
        assertNull("the completed resume deletes the session rows", sessionDao.sessions[taskId])
    }

    @Test
    fun `a probe over the floor with a header under it still engages at the measured crossing`() = runTest {
        // TASK-1128 review F9: the probe and the header read the container
        // through DIFFERENT code paths and can disagree on the same lying
        // tag (probe 2000s, header 900s). The dispatch builds sessionRun
        // (the probe read long) but the header arm declines on its own
        // under-read; the measured context must still be built so the
        // fallback engages at the decoded crossing - the header arm firing
        // first is what leaves the measured arm inert, not sessionRun's
        // existence.
        every { audioPreprocessor.getAudioDuration(sessionFile.absolutePath) } returns 2000.0
        stubStream(headerDurationSeconds = 900.0)
        var pauseAsked = false
        stubDecode { index ->
            if (index == 46 && !pauseAsked) {
                pauseAsked = true
                assertTrue("the measured fallback must keep the run pausable",
                    orchestrator.requestSessionPause(taskId))
            }
            Result.success(TranscriptionResult(text = "w$index"))
        }
        assertTrue(request().isFailure) // the park sentinel
        val parked = sessionDao.sessions[taskId]
        assertNotNull("the session engaged at the measured crossing despite the header's under-read", parked)
        assertEquals(TranscriptionSessionEntity.STATE_PAUSED_USER, parked!!.state)
    }

    @Test
    fun `an unreadable probe keeps the run sessionless even when the decode runs long`() = runTest {
        // The documented boundary of the measured engage (TASK-1128): it
        // covers a READABLE tag that lies, not a container with no duration
        // at all. Unreadable metadata keeps the header arm's documented
        // no-session behavior; only the recovery seed covers a kill.
        every { audioPreprocessor.getAudioDuration(sessionFile.absolutePath) } throws
            IllegalStateException("no duration metadata")
        stubStream()
        stubDecode { index ->
            if (index == 50) {
                assertFalse("no measured engage without a readable claim",
                    orchestrator.requestSessionPause(taskId))
            }
            Result.success(TranscriptionResult(text = "w$index"))
        }
        val result = request("unreadable")
        assertEquals(expectedText(), result.getOrNull())
        assertTrue(sessionDao.sessions.isEmpty())
    }

    @Test
    fun `a resume past an under-reporting tag decodes the remainder instead of completing`() = runTest {
        // TASK-1128 (GH #91 class): the tag claimed 20 minutes, the session
        // engaged on that claim, and the kill landed past it with 15 chunks
        // of real audio still on disk. A prefix that merely REACHES the
        // claimed total proves nothing about the audio remaining: only the
        // total the COMPLETING transition rewrote to the actual decode end
        // identifies finished work, and only equality finds it.
        stubStream()
        lastStreamOffset = -1L
        var cursor = 0L
        for (i in 0 until 45) {
            sessionDao.insertChunk(SessionChunkEntity(
                taskId = "underclaimed", startSample = cursor,
                endSample = cursor + chunkSamples, text = "w$i"))
            cursor += chunkSamples
        }
        sessionDao.upsertSession(TranscriptionSessionEntity(
            taskId = "underclaimed",
            filePath = sessionFile.absolutePath,
            fileSizeBytes = sessionFile.length(), fileMtimeMs = sessionFile.lastModified(),
            backendId = "whisper", modelPath = "/models/whisper",
            source = "share", state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM,
            totalOutputSamples = 1200L * 16000, // the lying claim: 20 min
            createdAtMs = 1L, updatedAtMs = 1L,
        ))
        val result = request("underclaimed")
        assertEquals("the resume decodes the 15 chunks the claim said did not exist",
            expectedText(), result.getOrNull())
        assertEquals("the resumed decode starts at the store's prefix end",
            45 * chunkSamples, lastStreamOffset)
        assertNull("the completed resume deletes the session rows", sessionDao.sessions["underclaimed"])
    }

    @Test
    fun `resume refuses on a missing file and closes partial with the reason`() = runTest {
        stubStream()
        stubRow("refused")
        sessionDao.upsertSession(TranscriptionSessionEntity(
            taskId = "refused",
            filePath = sessionFile.absolutePath, fileSizeBytes = 10L, fileMtimeMs = 42L,
            backendId = "whisper", modelPath = "/models/whisper",
            source = "share", state = TranscriptionSessionEntity.STATE_PAUSED_USER,
            createdAtMs = 1L, updatedAtMs = 1L,
        ))
        val plan = orchestrator.prepareSessionResume("refused", mockk(relaxed = true))
        assertTrue(plan is TranscriptionOrchestrator.SessionResumePlan.Closed)
        assertTrue(plan.toString().contains("file"))
        assertNull(sessionDao.sessions["refused"])
    }

    @Test
    fun `resume refuses when the frozen model path changed and closes partial`() = runTest {
        // A real file with a matching fingerprint, so the model check is the
        // gate that fires: the frozen /elsewhere path differs from the
        // active preference's /models/whisper (a variant switch between stints).
        val file = java.io.File.createTempFile("session-src", ".wav")
        file.writeText("audio")
        stubStream()
        stubRow("model-moved")
        sessionDao.upsertSession(TranscriptionSessionEntity(
            taskId = "model-moved",
            filePath = file.absolutePath, fileSizeBytes = file.length(),
            fileMtimeMs = file.lastModified(),
            backendId = "whisper", modelPath = "/elsewhere/whisper-v1",
            source = "share", state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM,
            createdAtMs = 1L, updatedAtMs = 1L,
        ))
        val plan = orchestrator.prepareSessionResume("model-moved", mockk(relaxed = true))
        assertTrue(plan is TranscriptionOrchestrator.SessionResumePlan.Closed)
        assertTrue(plan.toString().contains("model"))
        assertNull(sessionDao.sessions["model-moved"])
    }

    @Test
    fun `a completing-session resume skips the decode and rebuilds from the store`() = runTest {
        stubStream()
        lastStreamOffset = -1L
        // Plant the post-stream state: all six chunks checkpointed, the
        // total recorded at the COMPLETING transition, then parked by the
        // recovery (PAUSED_SYSTEM). The plan's "resume skips decode and
        // reruns post-passes" row.
        var cursor = 0L
        for (i in 0 until chunkCount) {
            sessionDao.insertChunk(SessionChunkEntity(
                taskId = "completing",
                startSample = cursor,
                endSample = cursor + chunkSamples,
                text = "w$i",
                cuesJson = com.antivocale.app.data.local.TimedSegmentsConverter.toJson(
                    listOf(expectedCue(i))),
            ))
            cursor += chunkSamples
        }
        sessionDao.upsertSession(TranscriptionSessionEntity(
            taskId = "completing",
            filePath = sessionFile.absolutePath,
            fileSizeBytes = sessionFile.length(), fileMtimeMs = sessionFile.lastModified(),
            backendId = "whisper", modelPath = "/models/whisper",
            source = "share", state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM,
            totalOutputSamples = cursor,
            createdAtMs = 1L, updatedAtMs = 1L,
        ))
        val result = request("completing")
        assertEquals((0 until chunkCount).joinToString(" ") { "w$it" }, result.getOrNull())
        assertEquals((0 until chunkCount).map { expectedCue(it) }, lastSegments)
        assertEquals("no decode may run for a completing resume", -1L, lastStreamOffset)
        assertNull(sessionDao.sessions["completing"])
    }

    @Test
    fun `a completing resume of an all-blank store fails like the live all-blank run`() = runTest {
        // TASK-1065 review: blank chunks now checkpoint, so a silent file
        // killed before its terminal handling reaches the completing resume
        // with only empty rows; it must not deliver an empty success.
        stubStream()
        for (i in 0 until chunkCount) {
            sessionDao.insertChunk(SessionChunkEntity(
                taskId = "silent", startSample = i * chunkSamples, endSample = (i + 1) * chunkSamples, text = ""))
        }
        sessionDao.upsertSession(TranscriptionSessionEntity(
            taskId = "silent",
            filePath = sessionFile.absolutePath,
            fileSizeBytes = sessionFile.length(), fileMtimeMs = sessionFile.lastModified(),
            backendId = "whisper", modelPath = "/models/whisper",
            source = "share", state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM,
            totalOutputSamples = chunkCount * chunkSamples, blankChunkCount = chunkCount,
            createdAtMs = 1L, updatedAtMs = 1L,
        ))
        val result = request("silent")
        assertTrue(result.exceptionOrNull() is TranscriptionException.NoTranscriptionProduced)
        assertNull("the failed resume closes its session", sessionDao.sessions["silent"])
        assertTrue(sessionDao.getChunks("silent").isEmpty())
    }

    @Test
    fun `a blank after a failed decode keeps no row so a resume retries it fresh`() = runTest {
        // A failure then a blank retry is a degraded engine, not proven
        // silence: the range stays out of the prefix like a failure.
        orchestrator.emptyChunkRecoveryEnabled = false
        stubStream()
        val failedOnce = mutableSetOf<Int>()
        stubDecode { index ->
            if (index == 4) assertTrue(orchestrator.requestSessionPause(taskId))
            when {
                index == 1 && failedOnce.add(1) -> Result.failure(IllegalStateException("transient"))
                index == 1 -> Result.success(TranscriptionResult(text = ""))
                else -> Result.success(TranscriptionResult(text = "w$index"))
            }
        }
        assertTrue(request().isFailure)
        assertEquals("the prefix stops at the degraded chunk", chunkSamples, sessionDao.contiguousPrefixEnd(taskId))
    }

    @Test
    fun `a completing resume with a switched active backend loads the session's frozen one`() = runTest {
        // TASK-1048: the completing arm must resolve the FROZEN backend, not
        // the ambient active one. The pin: a DIFFERENT backend is active when
        // the resume runs; the only way the run completes with the store's
        // chunks is the fix loading the frozen id (observed as the
        // setActiveBackend("whisper") request flipping the active mock).
        stubStream()
        lastStreamOffset = -1L
        val parakeet = mockk<TranscriptionBackend>(relaxed = true) {
                // TASK-1409 A2: a relaxed mockk fabricates a child mock for the nullable
                // gate; the interface default (no per-file gate) must hold.
                every { fileLanguageGate } returns null

            every { id } returns "parakeet"
            every { isReady() } returns true
            every { isAudioSupported() } returns true
            every { supportsAudio } returns true
            every { maxChunkDurationSeconds } returns 30
            every { displayName } returns "Parakeet"
        }
        var current: TranscriptionBackend = parakeet
        every { backendManager.getActiveBackend() } answers { current }
        io.mockk.coEvery { backendManager.setActiveBackend(any(), any(), any()) }.coAnswers {
            current = if (firstArg<String>() == "whisper") backend else parakeet
            Result.success(Unit)
        }
        var cursor = 0L
        for (i in 0 until chunkCount) {
            sessionDao.insertChunk(SessionChunkEntity(
                taskId = "switched",
                startSample = cursor,
                endSample = cursor + chunkSamples,
                text = "w$i",
            ))
            cursor += chunkSamples
        }
        sessionDao.upsertSession(TranscriptionSessionEntity(
            taskId = "switched",
            filePath = sessionFile.absolutePath,
            fileSizeBytes = sessionFile.length(), fileMtimeMs = sessionFile.lastModified(),
            backendId = "whisper", modelPath = "/models/whisper",
            source = "share", state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM,
            totalOutputSamples = cursor,
            createdAtMs = 1L, updatedAtMs = 1L,
        ))
        stubRow("switched")
        // A REAL directory for the whisper model path: the load honors the
        // saved path when it exists and skips the catalog auto-resolution
        // walk (which needs a real filesystem).
        val whisperDir = java.io.File.createTempFile("whisper", ".dir").let {
            it.delete(); it.mkdirs(); it }
        every { preferencesManager.sherpaModelPath("whisper") } returns
            kotlinx.coroutines.flow.flowOf(whisperDir.absolutePath)
        val result = request("switched")
        val outcome = result.fold(
            { it },
            { "FAILURE: ${it.message} (cause ${it.cause?.message})" })
        assertEquals("the completing arm rebuilds from the store on the frozen backend",
            (0 until chunkCount).joinToString(" ") { "w$it" }, outcome)
        io.mockk.coVerify(atLeast = 1) {
            backendManager.setActiveBackend("whisper", any(), any())
        }
        // The restore: the base stubs answer the singleton whisper mock.
        every { backendManager.getActiveBackend() } returns backend
    }

    @Test
    fun `a crash-loop tombstone counts as unresolved content but never parks the stint`() = runTest {
        // TASK-1044: two shapes in one pin. The session sits at offset zero
        // with the crash counter past the threshold, so the resume writes a
        // chunk-cap tombstone (80s = 2 fixture chunks) and processes only
        // the third. DELIVERY: the completed run reports the skipped range
        // as missing content (isPartial, failedChunkCount 2) and the +1s
        // survive every later checkpoint ride-along (the final funnel read
        // IS the last sink state). PARK RATIO: without the tombstone
        // exclusion the cumulative math (2 failed of 1 processed this
        // stint) would park the healing stint forever.
        every { backend.maxChunkDurationSeconds } returns 80
        stubStream()
        // A 3-chunk stream (the class stub emits 60; re-stub to the short
        // file so the tombstone's skip dominates the stint's own work).
        // Both arms re-stubbed: the tombstone moves the resume offset past
        // zero, so the stint takes the TASK-1041 resumed entry point.
        fun shortTombstoneFlow(offset: Long) = flow {
            emit(AudioPreprocessor.StreamEvent.Header(AudioPreprocessor.StreamHeader(
                sampleRate = 16000,
                totalDurationSeconds = 3 * chunkSeconds.toDouble(),
                expectedChunkCount = (3 - (offset / chunkSamples).toInt()).coerceAtLeast(0),
                startOffsetSamples = offset,
            )))
            val firstKept = (offset / chunkSamples).toInt()
            for (i in firstKept until 3) {
                emit(AudioPreprocessor.StreamEvent.Chunk(AudioPreprocessor.StreamChunk(
                    samples = chunkAt(i),
                    sampleRate = 16000,
                    chunkIndex = i - firstKept,
                    isLast = i == 2,
                )))
            }
        }
        every { audioPreprocessor.prepareAudioStream(
            any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            shortTombstoneFlow(arg<Long>(8))
        }
        every { audioPreprocessor.prepareSessionResumedStream(
            any(), any(), any(), any(), any(), any()) } answers {
            shortTombstoneFlow(arg<Long>(2))
        }
        stubDecode { index -> Result.success(TranscriptionResult(text = "w$index")) }
        stubRow(taskId)
        sessionDao.upsertSession(TranscriptionSessionEntity(
            taskId = taskId,
            filePath = sessionFile.absolutePath,
            fileSizeBytes = sessionFile.length(), fileMtimeMs = sessionFile.lastModified(),
            backendId = "whisper", modelPath = "/models/whisper",
            source = "share", state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM,
            crashAtOffsetCount = 2,
            totalOutputSamples = 3 * chunkSamples,
            createdAtMs = 1L, updatedAtMs = 1L,
        ))
        val result = request()
        // Only the third chunk reached the engine; the first two are the
        // tombstone's skip.
        assertEquals("w2", result.getOrNull())
        assertTrue("the skipped range marks the run partial", lastIsPartial)
        assertEquals("the cap-sized skip counts as one unresolved chunk at delivery",
            1, lastFailedChunkCount)
        assertNull("the terminal transition deleted the session rows", sessionDao.sessions[taskId])
        // The restore: the cap goes back to the base stub's value.
        every { backend.maxChunkDurationSeconds } returns 30
    }

    @Test
    fun `a crash-loop past the stored claim still writes a full-width tombstone and advances`() = runTest {
        // TASK-1128 review F6: a measured-engage session stores the tag's
        // under-reporting claim as its totalOutputSamples. Parked PAST the
        // claim, the guard's remaining = max(0, claim - offset) collapses
        // to zero and the tombstone was written zero-width, so the decode
        // retried the same engine-poisoned offset forever. The skip floors
        // at one chunk-cap when the stored total offers no room; honest
        // totals (a positive remaining) keep their exact skip.
        every { audioPreprocessor.getAudioDuration(sessionFile.absolutePath) } throws
            IllegalStateException("no duration metadata")
        stubStream()
        stubDecode { index ->
            if (index == 50) {
                assertTrue("a mid-stint pause must arm", orchestrator.requestSessionPause(taskId))
            }
            Result.success(TranscriptionResult(text = "w$index"))
        }
        stubRow(taskId)
        var cursor = 0L
        for (i in 0 until 45) {
            sessionDao.insertChunk(SessionChunkEntity(
                taskId = taskId, startSample = cursor,
                endSample = cursor + chunkSamples, text = "w$i"))
            cursor += chunkSamples
        }
        sessionDao.upsertSession(TranscriptionSessionEntity(
            taskId = taskId,
            filePath = sessionFile.absolutePath,
            fileSizeBytes = sessionFile.length(), fileMtimeMs = sessionFile.lastModified(),
            backendId = "whisper", modelPath = "/models/whisper",
            source = "share", state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM,
            crashAtOffsetCount = 2,
            totalOutputSamples = 1200L * 16000, // the lie: 20 min, below the 30-min prefix
            createdAtMs = 1L, updatedAtMs = 1L,
        ))
        val result = request()
        // The park (not a completion) keeps the ledger rows observable: a
        // completing resume deletes them, tombstone included.
        assertTrue("the stint parks at the requested boundary", result.isFailure)
        val parked = sessionDao.sessions[taskId]
        assertEquals(TranscriptionSessionEntity.STATE_PAUSED_USER, parked?.state)
        val tombstone = sessionDao.getChunks(taskId).single { it.text.isEmpty() }
        assertEquals(45 * chunkSamples, tombstone.startSample)
        assertEquals("the skip floors at one chunk-cap past the claim",
            45 * chunkSamples + 30L * 16_000, tombstone.endSample)
        assertEquals("the decode resumes past the crash offset",
            45 * chunkSamples + 30L * 16_000, lastStreamOffset)
        assertEquals("the tombstone counts as one unresolved chunk",
            1, parked?.failedChunkCount)
    }

    @Test
    fun `a zero-progress stint parks and stamps the no-progress counter`() = runTest {
        // TASK-1046: the recorded total overstates the real content by
        // 80s (> the 60s tolerance). The resume starts at the prefix (all
        // real content checkpointed), decodes NOTHING past it (the stream
        // is exhausted), and still falls short: the early-EOS park fires
        // with zero progress and the session is stamped for the gate.
        stubStream()
        lastStreamOffset = -1L
        stubRow("stall-1")
        // The stream delivers only what the prefix already covers: past
        // the offset it emits the header and nothing else (the real
        // content ends at the prefix). The prefix is six chunks, so the
        // resume offset is past zero and the stint takes the TASK-1041
        // resumed entry point: both arms re-stubbed.
        val exhaustedFlow: (Long) -> kotlinx.coroutines.flow.Flow<AudioPreprocessor.StreamEvent> = { offset ->
            flow {
                emit(AudioPreprocessor.StreamEvent.Header(AudioPreprocessor.StreamHeader(
                    sampleRate = 16000,
                    totalDurationSeconds = (6 + 2) * chunkSeconds.toDouble(),
                    expectedChunkCount = 0,
                    startOffsetSamples = offset,
                )))
            }
        }
        every { audioPreprocessor.prepareAudioStream(
            any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            exhaustedFlow(arg<Long>(8))
        }
        every { audioPreprocessor.prepareSessionResumedStream(
            any(), any(), any(), any(), any(), any()) } answers {
            exhaustedFlow(arg<Long>(2))
        }
        var cursor = 0L
        for (i in 0 until 6) {
            sessionDao.insertChunk(SessionChunkEntity(
                taskId = "stall-1",
                startSample = cursor,
                endSample = cursor + chunkSamples,
                text = "w$i",
            ))
            cursor += chunkSamples
        }
        sessionDao.upsertSession(TranscriptionSessionEntity(
            taskId = "stall-1",
            filePath = sessionFile.absolutePath,
            fileSizeBytes = sessionFile.length(), fileMtimeMs = sessionFile.lastModified(),
            backendId = "whisper", modelPath = "/models/whisper",
            source = "share", state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM,
            // The lie: 80s of content beyond the real end.
            totalOutputSamples = cursor + 2 * chunkSamples,
            createdAtMs = 1L, updatedAtMs = 1L,
        ))
        val result = request("stall-1")
        assertTrue("the zero-progress stint parks", result.isFailure)
        val stamped = sessionDao.sessions["stall-1"]
        assertNotNull(stamped)
        assertEquals("the zero-progress park increments the counter",
            1, stamped!!.noProgressParkCount)
        assertEquals(TranscriptionSessionEntity.STATE_PAUSED_USER, stamped.state)
    }

    @Test
    fun `a resume past a no-progress park closes as kept-text partial`() = runTest {
        // TASK-1046: the gate in the resume arm. The counter is on
        // record; another stint cannot make progress, so instead of
        // decoding (or parking again) the session closes as partial with
        // the text kept and the stated reason, ending the loop without
        // asking the user to Cancel their way out.
        stubStream()
        lastStreamOffset = -1L
        stubRow("stall-2")
        var cursor = 0L
        for (i in 0 until chunkCount) {
            sessionDao.insertChunk(SessionChunkEntity(
                taskId = "stall-2",
                startSample = cursor,
                endSample = cursor + chunkSamples,
                text = "w$i",
            ))
            cursor += chunkSamples
        }
        sessionDao.upsertSession(TranscriptionSessionEntity(
            taskId = "stall-2",
            filePath = sessionFile.absolutePath,
            fileSizeBytes = sessionFile.length(), fileMtimeMs = sessionFile.lastModified(),
            backendId = "whisper", modelPath = "/models/whisper",
            source = "share", state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM,
            noProgressParkCount = 1,
            createdAtMs = 1L, updatedAtMs = 1L,
        ))
        val result = request("stall-2")
        assertTrue("the gated resume closes, not succeeds", result.isFailure)
        assertTrue("the reason names the overstated tag",
            result.exceptionOrNull()!!.message!!.contains("duration tag overstates"))
        assertEquals("the decode never starts (the loop is broken at the resume arm)",
            -1L, lastStreamOffset)
        assertNull("the session rows are deleted on the close", sessionDao.sessions["stall-2"])
        // The text survives on the History row (kept-text partial).
        val kept = io.mockk.slot<String>()
        io.mockk.coVerify(atLeast = 1) { transcriptTextStore.landFullInterim("stall-2", capture(kept)) }
        assertTrue("the kept text spans the whole prefix",
            kept.captured.contains("w0") && kept.captured.contains("w${chunkCount - 1}"))
        // The gate runs AFTER markProcessing promoted the row out of PAUSED
        // (the code-review zombie finding): the row must be parked back
        // BEFORE the close-as-partial arm runs, or the guarded
        // closePausedAsError UPDATE matches nothing and History keeps a
        // zombie in-flight row.
        io.mockk.coVerifyOrder {
            logDao.parkProcessingAsPaused("stall-2", null)
            logDao.closePausedAsError("stall-2", any())
        }
    }

    /** TASK-1060.4: speaker labels on, the windowed arm faked to label every cue speaker 0. */
    private fun armWindowedSpeakerPass(): MutableList<Long?> {
        every { preferencesManager.speakerLabelsEnabled } returns flowOf(true)
        every { preferencesManager.speakerIdEnabled } returns flowOf(false)
        val totals = mutableListOf<Long?>()
        orchestrator.ensureDiarizationModels = { Result.success(Unit) }
        orchestrator.wholeFileDiarization = { _, _, _, _, _ -> error("a session run must not retain its decode") }
        orchestrator.windowedDiarization = { _, filePath, totalSamples, _, hint, _, _ ->
            assertEquals(sessionFile.absolutePath, filePath)
            windowedHints += hint
            totals += totalSamples
            com.antivocale.app.transcription.diarization.WindowedDiarization(
                listOf(com.antivocale.app.transcription.diarization.DiarizedSegment(
                    0f, (chunkCount * chunkSeconds).toFloat(), 0, null)),
                emptyMap(),
                com.antivocale.app.transcription.diarization.WindowedDiarizationStats(0, 0, 0, 0, 0.0, 0, 0.0))
        }
        return totals
    }

    @Test
    fun `a resumed stint with speaker labels takes the windowed pass over the whole file`() = runTest {
        stubStream()
        stubDecode { index ->
            if (index == 2) assertTrue(orchestrator.requestSessionPause(taskId))
            Result.success(TranscriptionResult(text = "w$index"))
        }
        assertTrue(request().isFailure)
        sessionDao.upsertSession(sessionDao.sessions.getValue(taskId)
            .copy(state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM))

        val totals = armWindowedSpeakerPass()
        stubStream()
        stubDecode { index -> Result.success(TranscriptionResult(text = "w$index")) }
        val resumed = request()

        assertTrue(resumed.isSuccess)
        // The exact length of the WHOLE file, the earlier stint's prefix included.
        assertEquals(listOf<Long?>(chunkCount * chunkSamples), totals)
        assertEquals(chunkCount, lastSegments.size)
        assertTrue(lastSegments.all { it.speaker == 0 })
    }

    @Test
    fun `a resumed stint still delivers the frozen speaker-count hint to the windowed pass`() = runTest {
        // TASK-1088: the resume intent holds no hint; the row's frozen
        // count must reach the windowed pass.
        stubStream()
        stubDecode { index ->
            if (index == 2) assertTrue(orchestrator.requestSessionPause(taskId))
            Result.success(TranscriptionResult(text = "w$index"))
        }
        val hinted = orchestrator.processRequest(
            taskId = taskId, requestType = "audio",
            filePath = sessionFile.absolutePath,
            overrides = RequestOverrides(
                source = "share",
                sourcePackage = "org.telegram.messenger",
                speakerCountHint = 2,
            ),
            queuePosition = 1, queueTotal = 1,
            context = mockk(relaxed = true), cacheDir = java.io.File("/tmp"),
            listener = listener, coroutineScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
        )
        assertTrue(hinted.isFailure)
        val parked = sessionDao.sessions.getValue(taskId)
        assertEquals("the engaged row freezes the declared count", 2, parked.speakerCountHint)
        sessionDao.upsertSession(parked.copy(state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM))

        armWindowedSpeakerPass()
        stubStream()
        stubDecode { index -> Result.success(TranscriptionResult(text = "w$index")) }
        val resumed = request()

        assertTrue(resumed.isSuccess)
        assertEquals("the resumed pass still runs under the declared count",
            listOf(2), windowedHints)
    }

    @Test
    fun `a fresh hinted run delivers the declared count to the windowed pass`() = runTest {
        // TASK-1088 review: the single-stint chip re-run is the primary
        // TASK-1084 path; pin the request hint reaching the seam directly,
        // independent of the freeze-and-restore round trip.
        armWindowedSpeakerPass()
        stubStream()
        stubDecode { index -> Result.success(TranscriptionResult(text = "w$index")) }
        val fresh = orchestrator.processRequest(
            taskId = taskId, requestType = "audio",
            filePath = sessionFile.absolutePath,
            overrides = RequestOverrides(
                source = "share",
                sourcePackage = "org.telegram.messenger",
                speakerCountHint = 2,
            ),
            queuePosition = 1, queueTotal = 1,
            context = mockk(relaxed = true), cacheDir = java.io.File("/tmp"),
            listener = listener, coroutineScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
        )
        assertTrue(fresh.isSuccess)
        assertEquals("a fresh run passes the declared count straight through",
            listOf(2), windowedHints)
    }

    @Test
    fun `a completing-session resume with speaker labels takes the windowed pass`() = runTest {
        var cursor = 0L
        for (i in 0 until chunkCount) {
            sessionDao.insertChunk(SessionChunkEntity(
                taskId = "completing-speakers",
                startSample = cursor,
                endSample = cursor + chunkSamples,
                text = "w$i",
                cuesJson = com.antivocale.app.data.local.TimedSegmentsConverter.toJson(
                    listOf(expectedCue(i))),
            ))
            cursor += chunkSamples
        }
        sessionDao.upsertSession(TranscriptionSessionEntity(
            taskId = "completing-speakers",
            filePath = sessionFile.absolutePath,
            fileSizeBytes = sessionFile.length(), fileMtimeMs = sessionFile.lastModified(),
            backendId = "whisper", modelPath = "/models/whisper",
            source = "share", state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM,
            speakerCountHint = 3,
            totalOutputSamples = cursor,
            createdAtMs = 1L, updatedAtMs = 1L,
        ))
        val totals = armWindowedSpeakerPass()

        val result = request("completing-speakers")

        assertTrue(result.isSuccess)
        assertEquals(listOf<Long?>(cursor), totals)
        assertEquals("the completing arm restores the frozen hint (TASK-1088)", listOf(3), windowedHints)
        assertTrue(lastSegments.isNotEmpty())
        assertTrue(lastSegments.all { it.speaker == 0 })
    }

    @Test
    fun `a pause during the windowed speaker pass parks the session and the resume reruns the pass`() = runTest {
        // TASK-1068, the device-proven bug: session_pause delivered during
        // the windowed pass (state COMPLETING, the stint over) was refused,
        // and 13-40 minutes of windows ran on against a Pause the user had
        // already tapped. The pass re-arms the stint's pause affordance for
        // its own span, honors the request at the next window boundary,
        // parks the COMPLETING session as PAUSED_USER (the decode is
        // complete and checkpointed, so the completing-resume derivation
        // skips the decode on Resume and reruns the pass from the store).
        var cursor = 0L
        for (i in 0 until chunkCount) {
            sessionDao.insertChunk(SessionChunkEntity(
                taskId = "completing-pause",
                startSample = cursor,
                endSample = cursor + chunkSamples,
                text = "w$i",
                cuesJson = com.antivocale.app.data.local.TimedSegmentsConverter.toJson(
                    listOf(expectedCue(i))),
            ))
            cursor += chunkSamples
        }
        sessionDao.upsertSession(TranscriptionSessionEntity(
            taskId = "completing-pause",
            filePath = sessionFile.absolutePath,
            fileSizeBytes = sessionFile.length(), fileMtimeMs = sessionFile.lastModified(),
            backendId = "whisper", modelPath = "/models/whisper",
            source = "share", state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM,
            totalOutputSamples = cursor,
            createdAtMs = 1L, updatedAtMs = 1L,
        ))
        every { preferencesManager.speakerLabelsEnabled } returns flowOf(true)
        every { preferencesManager.speakerIdEnabled } returns flowOf(false)
        orchestrator.ensureDiarizationModels = { Result.success(Unit) }
        orchestrator.wholeFileDiarization = { _, _, _, _, _ ->
            error("a session run must not retain its decode")
        }
        orchestrator.windowedDiarization = { _, filePath, _, _, _, _, onWindowProgress ->
            assertEquals(sessionFile.absolutePath, filePath)
            // The pass has re-armed the affordance: the gate accepts where
            // the old stint-only gate refused, and the tracker names this
            // task for the notification button and the History row.
            assertEquals("completing-pause", orchestrator.activeSessionTaskId)
            assertTrue(orchestrator.requestSessionPause("completing-pause"))
            // The next window boundary consumes the flag and stops the pass.
            onWindowProgress(1, 3)
            error("the pass must not return after the honored pause")
        }

        val parked = request("completing-pause")

        assertTrue(parked.isFailure)
        assertEquals(TranscriptionSessionEntity.STATE_PAUSED_USER,
            sessionDao.sessions.getValue("completing-pause").state)
        io.mockk.coVerify { logDao.parkProcessingAsPaused("completing-pause", null) }
        assertNull("the pass exit clears the affordance", orchestrator.activeSessionTaskId)

        // The resume derives the completing shape from the store (prefix end
        // equals the recorded total) and reruns the windowed pass, which now
        // completes and delivers the labeled transcript.
        val totals = armWindowedSpeakerPass()
        val resumed = request("completing-pause")

        assertTrue(resumed.isSuccess)
        assertEquals(listOf<Long?>(cursor), totals)
        assertTrue(lastSegments.isNotEmpty())
        assertTrue(lastSegments.all { it.speaker == 0 })
        assertNull(orchestrator.activeSessionTaskId)
    }

    @Test
    fun `a completing resume after a post-pass native death delivers unlabeled`() = runTest {
        // The recovery counted a native-crash or low-memory death after the
        // last checkpoint: the previous stint died inside the post-passes,
        // so this resume must not rerun the speaker pass into the same death.
        var cursor = 0L
        for (i in 0 until chunkCount) {
            sessionDao.insertChunk(SessionChunkEntity(
                taskId = "completing-crashed",
                startSample = cursor,
                endSample = cursor + chunkSamples,
                text = "w$i",
                cuesJson = com.antivocale.app.data.local.TimedSegmentsConverter.toJson(
                    listOf(expectedCue(i))),
            ))
            cursor += chunkSamples
        }
        sessionDao.upsertSession(TranscriptionSessionEntity(
            taskId = "completing-crashed",
            filePath = sessionFile.absolutePath,
            fileSizeBytes = sessionFile.length(), fileMtimeMs = sessionFile.lastModified(),
            backendId = "whisper", modelPath = "/models/whisper",
            source = "share", state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM,
            totalOutputSamples = cursor,
            crashAtOffsetCount = 1,
            createdAtMs = 1L, updatedAtMs = 1L,
        ))
        val totals = armWindowedSpeakerPass()

        val result = request("completing-crashed")

        assertEquals((0 until chunkCount).joinToString(" ") { "w$it" }, result.getOrNull())
        assertTrue("the speaker pass must not run", totals.isEmpty())
        assertEquals((0 until chunkCount).map { expectedCue(it) }, lastSegments)
        assertNull(sessionDao.sessions["completing-crashed"])
    }
    @Test
    fun `a cancellation escaping the close also escapes the resume gate's refusal path`() = runTest {
        // TASK-1132 review: the production reach path is the drain's call
        // into prepareSessionResume, whose refusal arms call the close
        // bare (no runCatching); this pin holds that shape so a future
        // wrap there cannot re-swallow the cancellation silently.
        stubStream()
        stubRow("ce-gate")
        sessionDao.upsertSession(TranscriptionSessionEntity(
            taskId = "ce-gate",
            filePath = sessionFile.absolutePath, fileSizeBytes = 10L, fileMtimeMs = 42L,
            backendId = "whisper", modelPath = "/models/whisper",
            source = "share", state = TranscriptionSessionEntity.STATE_PAUSED_USER,
            createdAtMs = 1L, updatedAtMs = 1L,
        ))
        sessionDao.insertChunk(SessionChunkEntity(
            taskId = "ce-gate", startSample = 0L, endSample = 160_000L, text = "checkpointed text"))
        coEvery { transcriptTextStore.landFullInterim("ce-gate", "checkpointed text") } throws
            CancellationException("cancelled mid-landing")

        val thrown = try {
            orchestrator.prepareSessionResume("ce-gate", mockk(relaxed = true)); null
        } catch (e: CancellationException) { e }
        assertNotNull("the cancellation must escape the resume gate's refusal path", thrown)
        assertTrue("the session stays for the user's Resume or Cancel tap",
            sessionDao.sessions.containsKey("ce-gate"))
    }

    @Test
    fun `a cancellation during the close-as-partial landing propagates instead of being logged`() = runTest {
        // TASK-1132: no sweep touches a PAUSED row, so the aborted close
        // leaves it to the user's Resume or Cancel tap instead of
        // continuing past the cancellation.
        sessionDao.upsertSession(TranscriptionSessionEntity(
            taskId = taskId, filePath = sessionFile.absolutePath,
            fileSizeBytes = sessionFile.length(), fileMtimeMs = sessionFile.lastModified(),
            backendId = "whisper", modelPath = "/models/whisper",
            source = "share", state = TranscriptionSessionEntity.STATE_PAUSED_SYSTEM,
            totalOutputSamples = 160_000L, createdAtMs = 1L, updatedAtMs = 1L))
        sessionDao.insertChunk(SessionChunkEntity(
            taskId = taskId, startSample = 0L, endSample = 160_000L, text = "checkpointed text"))
        coEvery { transcriptTextStore.landFullInterim(taskId, "checkpointed text") } throws
            CancellationException("cancelled mid-landing")

        val thrown = try {
            orchestrator.closeSessionAsPartial(taskId, "Resume refused"); null
        } catch (e: CancellationException) { e }
        assertNotNull("the cancellation must propagate out of the close arm", thrown)
        io.mockk.coVerify(exactly = 0) { logDao.closePausedAsError(any(), any()) }
        assertTrue("the aborted close leaves the session for the user's Resume or Cancel tap",
            sessionDao.sessions.containsKey(taskId))
    }
    @Test
    fun `cancelSessionTask survives a scope cancellation landing mid-close`() = runTest {
        // TASK-1138: a PAUSED History row's Cancel rides the service's
        // tracked launch; if onDestroy's scope cancel lands between the
        // row write and the session delete, the NonCancellable INSIDE
        // cancelSessionTask carries the close to completion (the
        // cancelIfPending discipline), so the PAUSED row and its
        // notification are not stranded (no sweep re-settles a PAUSED
        // row). The gate freezes the close exactly in that gap.
        sessionDao.upsertSession(TranscriptionSessionEntity(
            taskId = taskId, filePath = sessionFile.absolutePath,
            fileSizeBytes = sessionFile.length(), fileMtimeMs = sessionFile.lastModified(),
            backendId = "whisper", modelPath = "/models/whisper",
            source = "share", state = TranscriptionSessionEntity.STATE_PAUSED_USER,
            totalOutputSamples = 160_000L, createdAtMs = 1L, updatedAtMs = 1L))
        sessionDao.insertChunk(SessionChunkEntity(
            taskId = taskId, startSample = 0L, endSample = 160_000L, text = "checkpointed text"))
        val closeArrived = CompletableDeferred<Unit>()
        val releaseClose = CompletableDeferred<Unit>()
        io.mockk.coEvery { transcriptTextStore.landFullInterim(taskId, "checkpointed text") } coAnswers {
            closeArrived.complete(Unit); releaseClose.await(); "checkpointed text"
        }
        val closeScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val job = closeScope.launch { orchestrator.cancelSessionTask(taskId, mockk(relaxed = true)) }
        withTimeout(5_000) { closeArrived.await() }
        closeScope.cancel()
        releaseClose.complete(Unit)
        job.join()
        assertFalse("the close completed despite the mid-close scope cancel",
            sessionDao.sessions.containsKey(taskId))
        io.mockk.coVerify(exactly = 1) { logDao.closePausedAsError(taskId, any()) }
    }

    @Test
    fun `a cancellation landing mid-park on a cancelled job still escapes the pipelined run`() = runTest {
        // TASK-1137's guard (the park arm's cancel-rethrow is the one guard
        // the consolidation must not drop or reorder), in its PRODUCTION
        // shape under TASK-1337's contract: the landFullInterim write dies
        // with the caller's own cancel, exactly what a cancelled DataStore
        // write does at its suspension point. The stint arms a cooperative
        // pause at chunk 2 (requestSessionPause, the real boundary sentinel
        // path), the park's landing suspends, the job is cancelled, and the
        // rethrown cancellation must still ESCAPE processRequest: the main
        // frame sees an inactive job and keeps the Cancelled rethrow,
        // leaving the row to the cancelling caller's settle.
        stubStream()
        stubDecode { index ->
            if (index == 2) {
                assertTrue("a mid-stint pause must arm", orchestrator.requestSessionPause(taskId))
            }
            Result.success(TranscriptionResult(text = "w$index"))
        }
        val landingStarted = CompletableDeferred<Unit>()
        coEvery { transcriptTextStore.landFullInterim(taskId, any()) } coAnswers {
            landingStarted.complete(Unit)
            awaitCancellation()
        }

        val probe = CancelProbe()
        launchCancelProbe(probe) { request() }
        withTimeout(10_000) { landingStarted.await() }
        probe.job.cancelAndJoin()

        assertFalse("a cancelled park must not be answered", probe.answered.get())
        assertTrue("the cancellation must escape the pipelined run's park arm",
            probe.completion.get() is CancellationException)
        // TASK-1132's narrowing, pinned: the aborted park leaves the ACTIVE
        // row to the cold-start recovery (the PAUSED_USER write and the row
        // park both sit after the landing and never ran).
        val row = sessionDao.sessions[taskId]
        assertNotNull("the aborted park keeps the session row", row)
        assertEquals(TranscriptionSessionEntity.STATE_ACTIVE, row?.state)
        io.mockk.coVerify(exactly = 0) { logDao.parkProcessingAsPaused(any(), any()) }
    }

    @Test
    fun `a live-job cancellation from the park landing closes the row as a failure instead of escaping`() = runTest {
        // TASK-1337 narrowed TASK-1137's escape to the cancelled-job shape
        // above: a CE from the landing while the job is still LIVE is an
        // inner cancellation, and nobody cancels the job, so the old escape
        // self-cancelled the run with no listener terminal and left the row
        // PROCESSING until the cold-start sweep. The main frame now closes
        // it through the failure arms. The 1137 guard itself stays pinned
        // here: the CE still ESCAPES the park (the session never reaches
        // PAUSED_USER and the row never parks); only the main frame's
        // interpretation of a live-job CE changed.
        stubStream()
        stubDecode { index ->
            if (index == 2) {
                assertTrue("a mid-stint pause must arm", orchestrator.requestSessionPause(taskId))
            }
            Result.success(TranscriptionResult(text = "w$index"))
        }
        coEvery { transcriptTextStore.landFullInterim(taskId, any()) } throws
            CancellationException("cancelled mid-landing")

        val probe = CancelProbe()
        launchCancelProbe(probe) { request() }
        probe.job.join()

        assertTrue("a live-job inner cancellation must be answered as a failure",
            probe.answered.get())
        assertFalse("nobody cancelled this job; it must not end cancelled",
            probe.job.isCancelled)
        io.mockk.coVerify(exactly = 1) {
            listener.onError(any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        io.mockk.coVerify(atLeast = 1) { logDao.closeAsError(any(), any(), any()) }
        // The session rides the SAME state machine as any mid-session
        // engine failure: logError's unconditional "error" cleanup deletes
        // the session rows (TASK-1037's "any + error -> session rows
        // deleted, assembled text kept as partial"), so no orphan session
        // outlives the failed row and the cold-start sweep has nothing to
        // offer. The park writes themselves never ran.
        assertNull("the failure funnel deletes the aborted park's session",
            sessionDao.sessions[taskId])
        io.mockk.coVerify(exactly = 0) { logDao.parkProcessingAsPaused(any(), any()) }
    }
}
