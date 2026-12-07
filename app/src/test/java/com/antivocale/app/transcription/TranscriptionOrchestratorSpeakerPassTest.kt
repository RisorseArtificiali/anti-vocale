package com.antivocale.app.transcription

import android.content.Context
import com.antivocale.app.R
import com.antivocale.app.audio.AudioPreprocessor
import com.antivocale.app.transcription.diarization.DiarizedSegment
import com.antivocale.app.transcription.diarization.SpeakerLabelTail
import com.antivocale.app.transcription.diarization.SpeakerTimeline
import com.antivocale.app.transcription.diarization.TimeSpan
import com.antivocale.app.transcription.diarization.WindowedDiarization
import com.antivocale.app.transcription.diarization.WindowedDiarizationStats
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.lang.ref.WeakReference

/**
 * TASK-1060.4: which speaker-pass arm a run takes. A pipelined run whose
 * audio fits the whole-file memory budget keeps the whole-file pass over its
 * retained chunks; a run over the budget (the TASK-597 metadata gate, or the
 * TASK-728 runtime guard when the duration is unreadable) takes the windowed
 * pass, which re-decodes the file with the run's exact decode length.
 * TASK-1091: a VAD-segmented whole-file run takes the windowed pass too
 * (its gap-stripped cues rule the retained arm out); only the TASK-681
 * offload arm skips the pass with no timeline at all. The
 * native diarization behind each arm is faked through the orchestrator's
 * seams, so the delivered cues carry the labels each arm produced.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TranscriptionOrchestratorSpeakerPassTest : TranscriptionOrchestratorTestBase() {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var backend: TranscriptionBackend
    private var deliveredCues: List<TimedSegment> = emptyList()
    private var wholeFileCalls = 0
    private val windowedCalls = mutableListOf<Pair<String, Long?>>()

    private val helloTokens = listOf(
        TimedToken("▁Hello", 0, 300),
        TimedToken("▁world", 350, 600),
        TimedToken("▁today", 650, 900),
    )

    override fun baseSetUp() {
        super.baseSetUp()
        backend = stubWhisperBackend()
        stubDefaultWhisperPreferences()
        every { preferencesManager.speakerLabelsEnabled } returns flowOf(true)
        every { preferencesManager.speakerIdEnabled } returns flowOf(false)
        // TASK-1095: both arms read the sensitivity step; BALANCED keeps
        // the pinned expectations on the shipped params.
        every { preferencesManager.speakerSensitivity } returns flowOf("BALANCED")
        coEvery { backend.transcribeAudio(any(), any(), any()) } returns
            Result.success(TranscriptionResult(text = "Hello world today", tokens = helloTokens))
        every { audioPreprocessor.mergeAndResample(any(), any()) } answers {
            firstArg<MutableList<FloatArray>>().first() to secondArg()
        }
        every {
            listener.onSuccess(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } answers {
            @Suppress("UNCHECKED_CAST")
            deliveredCues = args[10] as List<TimedSegment>
        }
        orchestrator.ensureDiarizationModels = { Result.success(Unit) }
        orchestrator.wholeFileDiarization = { _, _, _, _, _ ->
            wholeFileCalls++
            listOf(DiarizedSegment(0f, 1f, 0, null))
        }
        orchestrator.windowedDiarization = { _, filePath, totalSamples, _, _, _, _ ->
            windowedCalls += filePath to totalSamples
            WindowedDiarization(listOf(DiarizedSegment(0f, 1f, 1, null)), emptyMap(), WindowedDiarizationStats(0, 0, 0, 0, 0.0, 0, 0.0))
        }
    }

    private fun stubStream(samples: FloatArray) {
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
                    sampleRate = 16000, totalDurationSeconds = 1.0, expectedChunkCount = 1)))
            emit(AudioPreprocessor.StreamEvent.Chunk(
                AudioPreprocessor.StreamChunk(
                    samples = samples, sampleRate = 16000, chunkIndex = 0, isLast = true)))
        }
    }

    private suspend fun CoroutineScope.run(context: Context = mockk(relaxed = true)): Pair<Result<String>, String> {
        val audioFile = temporaryFolder.newFile("audio.ogg")
        val result = orchestrator.processRequest(
            taskId = "speakers", requestType = "audio",
            filePath = audioFile.absolutePath,
            overrides = RequestOverrides(source = null, sourcePackage = null),
            queuePosition = 1, queueTotal = 1,
            context = context,
            cacheDir = temporaryFolder.root,
            listener = listener,
            coroutineScope = this,
        )
        return result to audioFile.absolutePath
    }

    @Test
    fun `an in-budget run labels its cues through the whole-file pass`() = runTest {
        every { audioPreprocessor.getAudioDuration(any()) } returns 1.0
        stubStream(FloatArray(16000))

        val (result, _) = run()

        assertTrue(result.isSuccess)
        assertEquals(1, wholeFileCalls)
        assertTrue(windowedCalls.isEmpty())
        assertEquals(listOf(0), deliveredCues.map { it.speaker })
    }

    @Test
    fun `the whole-file arm persists its speaker-pass stats on the row`() = runTest {
        // TASK-1091 gap 2: the retained arm labeled cues but wrote no
        // speakerPassStats (only the windowed arm did), so a diarized row
        // from this arm was undiagnosable once the logcat rotated.
        coEvery { logDao.getByTaskId("speakers") } returns
            com.antivocale.app.data.local.LogEntity(
                id = "id-speakers", timestamp = 1L, taskId = "speakers",
                type = "AUDIO", status = "PROCESSING", filePath = "x", result = "")
        val written = io.mockk.slot<com.antivocale.app.data.local.RunTerminalColumns>()
        coEvery { logDao.updateRunTerminal(any(), capture(written)) } returns 0
        every { audioPreprocessor.getAudioDuration(any()) } returns 1.0
        stubStream(FloatArray(16000))

        val (result, _) = run()

        assertTrue(result.isSuccess)
        val stats = com.antivocale.app.data.local.ProcessingContextConverter
            .fromJson(written.captured.processingContext)?.speakerPassStats
        assertTrue("whole-file arm must persist stats, got: $stats",
            stats != null && "arm=whole" in stats && "speakers=1 " in stats)
    }

    @Test
    fun `the windowed arm persists its speaker-pass stats on the row`() = runTest {
        // TASK-1091 review: both arms ride SpeakerPassLabels.statsSummary,
        // whose argument defaults to null; dropping it at the windowed
        // construction would compile and pass every other test (the same
        // silent-drop class this task closed for the whole-file arm).
        coEvery { logDao.getByTaskId("speakers") } returns
            com.antivocale.app.data.local.LogEntity(
                id = "id-speakers", timestamp = 1L, taskId = "speakers",
                type = "AUDIO", status = "PROCESSING", filePath = "x", result = "")
        val written = io.mockk.slot<com.antivocale.app.data.local.RunTerminalColumns>()
        coEvery { logDao.updateRunTerminal(any(), capture(written)) } returns 0
        every { audioPreprocessor.getAudioDuration(any()) } returns 2 * 3600.0
        stubStream(FloatArray(16000))

        val (result, _) = run()

        assertTrue(result.isSuccess)
        val stats = com.antivocale.app.data.local.ProcessingContextConverter
            .fromJson(written.captured.processingContext)?.speakerPassStats
        assertTrue("windowed arm must persist stats, got: $stats",
            stats != null && "raw=" in stats && "stage2=" in stats)
    }

    @Test
    fun `an over-budget run labels its cues through the windowed pass with the exact decode length`() = runTest {
        // Enrico's case: two hours, far above any whole-file budget.
        every { audioPreprocessor.getAudioDuration(any()) } returns 2 * 3600.0
        stubStream(FloatArray(16000))

        val (result, filePath) = run()

        assertTrue(result.isSuccess)
        assertEquals(0, wholeFileCalls)
        assertEquals(listOf(filePath to 16000L), windowedCalls)
        assertEquals(listOf(1), deliveredCues.map { it.speaker })
    }

    @Test
    fun `a sessionless windowed pass keeps the pause gate closed`() = runTest {
        // TASK-1068: the tracker re-arms for SESSION runs only. A sessionless
        // run has nothing to park (no session row to flip, no resume
        // surface), so its pass must not open the gate: the request is
        // refused and the pass completes untouched with no stale affordance.
        every { audioPreprocessor.getAudioDuration(any()) } returns 2 * 3600.0
        orchestrator.windowedDiarization = { _, _, _, _, _, _, onWindowProgress ->
            assertFalse(orchestrator.requestSessionPause("speakers"))
            onWindowProgress(1, 2)
            WindowedDiarization(
                listOf(DiarizedSegment(0f, 1f, 1, null)), emptyMap(),
                WindowedDiarizationStats(0, 0, 0, 0, 0.0, 0, 0.0))
        }
        stubStream(FloatArray(16000))

        val (result, _) = run()

        assertTrue(result.isSuccess)
        assertNull(orchestrator.activeSessionTaskId)
    }

    @Test
    fun `the windowed arm releases the resident backend before the pass starts`() = runTest {
        // TASK-1066: the arm exists for memory pressure, so the diarizer's
        // native session must not run its first windows on top of the idle
        // ASR model (the mock manager records the order; the diarization
        // seam stands in for the pass's first native window).
        val order = mutableListOf<String>()
        every { backendManager.unloadActiveBackend() } answers { order += "unload" }
        orchestrator.windowedDiarization = { _, _, _, _, _, _, _ ->
            order += "windowed"
            WindowedDiarization(
                listOf(DiarizedSegment(0f, 1f, 1, null)), emptyMap(),
                WindowedDiarizationStats(0, 0, 0, 0, 0.0, 0, 0.0))
        }
        every { audioPreprocessor.getAudioDuration(any()) } returns 2 * 3600.0
        stubStream(FloatArray(16000))

        val (result, _) = run()

        assertTrue(result.isSuccess)
        assertEquals(listOf("unload", "windowed"), order)
    }

    @Test
    fun `the retained whole-file arm keeps the resident backend warm`() = runTest {
        // TASK-1066 scoping: only the windowed arm unloads (the task names
        // it: the over-budget long-file class the arm exists for). This
        // pins that the release did not silently spread to the retained
        // arm; extending it there is a maintainer call, not this task.
        every { audioPreprocessor.getAudioDuration(any()) } returns 1.0
        stubStream(FloatArray(16000))

        val (result, _) = run()

        assertTrue(result.isSuccess)
        assertEquals(1, wholeFileCalls)
        verify(exactly = 0) { backendManager.unloadActiveBackend() }
    }

    @Test
    fun `a VAD-segmented run labels its cues through the windowed pass`() = runTest {
        // TASK-1091 gap 1: with VAD on (the raw toggle or a forced-VAD
        // backend) the whole-file decode strips silence, so no contiguous
        // chunks exist to retain. The run now hands the pass the windowed
        // arm, which re-decodes the ORIGINAL file: VAD-run cue times are
        // original-file coordinates in every arm, so the two timelines
        // align without an offset map. The metadata duration (1s) decides
        // the length, NOT the preprocess result's speech-stripped total
        // (0.5s): the windows must cover the original file.
        every { preferencesManager.vadEnabled } returns flowOf(true)
        every { audioPreprocessor.getAudioDuration(any()) } returns 1.0
        stubPreprocessing(
            listOf(FloatArray(16000)),
            totalDurationSeconds = 0.5, isVadSegmented = true,
            chunkRangesMs = listOf(0L to 1000L))
        coEvery { backend.transcribeAudioStreaming(any(), any(), any(), any()) } returns
            Result.success(TranscriptionResult(text = "Hello world today", tokens = helloTokens))

        val (result, filePath) = run()

        assertTrue(result.isSuccess)
        assertEquals(0, wholeFileCalls)
        assertEquals(listOf(filePath to 16000L), windowedCalls)
        assertEquals(listOf(1), deliveredCues.map { it.speaker })
    }

    @Test
    fun `a VAD-off whole-file run keeps the retained arm`() = runTest {
        // An uncapped backend (the external-Transducer shape) decodes
        // whole-file even with VAD off; that decode's own contiguous chunks
        // stay the retained timeline. Pins that the TASK-1091 synthesis
        // guards only the VAD branch of the shared site.
        every { backend.maxChunkDurationSeconds } returns null
        stubPreprocessing(
            listOf(FloatArray(16000)),
            totalDurationSeconds = 1.0,
            chunkRangesMs = listOf(0L to 1000L))
        coEvery { backend.transcribeAudioStreaming(any(), any(), any(), any()) } returns
            Result.success(TranscriptionResult(text = "Hello world today", tokens = helloTokens))

        val (result, _) = run()

        assertTrue(result.isSuccess)
        assertEquals(1, wholeFileCalls)
        assertTrue(windowedCalls.isEmpty())
        assertEquals(listOf(0), deliveredCues.map { it.speaker })
    }

    @Test
    fun `the windowed pass's unlabeled speech outvotes a speaker's sliver of the cue`() = runTest {
        every { audioPreprocessor.getAudioDuration(any()) } returns 2 * 3600.0
        stubStream(FloatArray(16000))
        orchestrator.windowedDiarization = { _, _, _, _, _, _, _ ->
            WindowedDiarization(
                listOf(DiarizedSegment(0f, 0.1f, 1, null)), emptyMap(),
                WindowedDiarizationStats(0, 0, 0, 0, 0.0, 0, 0.0),
                unlabeledSpans = listOf(TimeSpan(0.1, 1.0)))
        }

        val (result, _) = run()

        assertTrue(result.isSuccess)
        assertEquals(listOf<Int?>(null), deliveredCues.map { it.speaker })
    }

    @Test
    fun `a run whose retention crosses the budget mid-stream switches to the windowed pass`() = runTest {
        // No readable duration: the metadata gate fails open and the runtime
        // guard trips on the first chunk, over the unreadable-memory budget
        // of 600 s worth of PCM across three copies (~13 MB).
        every { audioPreprocessor.getAudioDuration(any()) } throws IllegalStateException("no metadata")
        val oversized = FloatArray(3_500_000)
        stubStream(oversized)

        val (result, filePath) = run()

        assertTrue(result.isSuccess)
        assertEquals(0, wholeFileCalls)
        assertEquals(listOf(filePath to oversized.size.toLong()), windowedCalls)
        assertEquals(listOf(1), deliveredCues.map { it.speaker })
    }

    @Test
    fun `the retention guard releases the chunks it retained before the trip`() = runTest {
        // No readable duration: chunks 0 and 1 (4 MB together) fit the
        // ~13 MB unreadable-memory budget, chunk 2 (12 MB) trips the guard.
        // Once chunk 2 has moved on as the previous neighbor, nothing may
        // still pin chunk 1. Chunk 0 stays a small sacrifice: the first
        // chunk's processing suspends, and the frame that resumes it stays
        // on the stack for the rest of the stream, pinning that chunk.
        every { audioPreprocessor.getAudioDuration(any()) } throws IllegalStateException("no metadata")
        var tracked: WeakReference<FloatArray>? = null
        var releasedAfterTrip = false
        every {
            audioPreprocessor.prepareAudioStream(
                inputPath = any(), maxChunkDurationSeconds = any(), context = any(),
                enableVad = any(), availableRamBytes = any(), maxHeapBytes = any())
        } returns flow {
            emit(AudioPreprocessor.StreamEvent.Header(
                AudioPreprocessor.StreamHeader(
                    sampleRate = 16000, totalDurationSeconds = 0.0, expectedChunkCount = 4)))
            emit(chunk(FloatArray(16000), index = 0, isLast = false))
            emit(chunk(trackedSamples(1_000_000) { tracked = it }, index = 1, isLast = false))
            emit(chunk(FloatArray(3_000_000), index = 2, isLast = false))
            // The backend mock records its sample arguments; only the
            // orchestrator's own references are under test.
            clearMocks(backend, answers = false, recordedCalls = true, childMocks = false,
                verificationMarks = false, exclusionRules = false)
            releasedAfterTrip = collected(checkNotNull(tracked))
            emit(chunk(FloatArray(16000), index = 3, isLast = true))
        }

        val (result, _) = run()

        assertTrue(result.isSuccess)
        assertEquals(0, wholeFileCalls)
        assertEquals(1, windowedCalls.size)
        assertTrue("the tripped guard must release the retained chunks", releasedAfterTrip)
    }

    private fun chunk(samples: FloatArray, index: Int, isLast: Boolean) =
        AudioPreprocessor.StreamEvent.Chunk(
            AudioPreprocessor.StreamChunk(
                samples = samples, sampleRate = 16000, chunkIndex = index, isLast = isLast))

    /** Allocates outside the caller's frame so the weak reference is the only test-side handle. */
    private fun trackedSamples(size: Int, track: (WeakReference<FloatArray>) -> Unit) =
        FloatArray(size).also { track(WeakReference(it)) }

    private fun collected(ref: WeakReference<*>): Boolean {
        repeat(20) {
            if (ref.get() == null) return true
            System.gc()
            Thread.sleep(10)
        }
        return ref.get() == null
    }

    @Test
    fun `a failed windowed pass delivers the unlabeled transcript`() = runTest {
        every { audioPreprocessor.getAudioDuration(any()) } returns 2 * 3600.0
        stubStream(FloatArray(16000))
        orchestrator.windowedDiarization = { _, _, _, _, _, _, _ -> throw IllegalStateException("native failure") }

        val (result, _) = run()

        assertEquals("Hello world today", result.getOrNull())
        assertTrue(deliveredCues.isNotEmpty())
        assertTrue(deliveredCues.all { it.speaker == null })
    }

    @Test
    fun `the no-timeline skip names only the remote-offload cause`() = runTest {
        // TASK-1091: with the VAD path synthesizing its timeline, the one
        // run left that decodes without ever handing one to the pass is the
        // TASK-681 LAN-offload arm (nothing decodes on the phone). The skip
        // line must name that cause alone: the "VAD-segmented or" half is
        // now false and would misdirect a device diagnosis.
        every { backend.transcribesWholeContainer } returns true
        coEvery { backend.transcribeFile(any(), any()) } returns
            Result.success(TranscriptionResult(text = "Hello world today"))
        every { audioPreprocessor.getAudioDuration(any()) } returns 1.0

        var result: Result<String>? = null
        val lines = captureOrchestratorLogLines { result = run().first }

        assertTrue(result!!.isSuccess)
        val skips = lines.filter { it.startsWith("Speaker labels skipped: no sample timeline") }
        assertEquals("the offload arm skips exactly once", 1, skips.size)
        val skip = skips.single()
        assertTrue("skip cause must name the remote offload, got: $skip",
            skip.contains("TASK-681 remote-offloaded"))
        assertTrue("skip cause must not blame the VAD path anymore, got: $skip",
            !skip.contains("VAD-segmented"))
    }

    @Test
    fun `a native-label delivery stamps the native_labels skip reason on the row`() = runTest {
        // TASK-872 round: the producer's own labels are the honest skip
        // class; TASK-1058 carries that verdict onto the row, where the
        // user looks for the speakers.
        every { backend.emitsNativeSpeakerLabels } returns true
        every { audioPreprocessor.getAudioDuration(any()) } returns 1.0
        stubStream(FloatArray(16000))
        coEvery { logDao.getByTaskId("speakers") } returns
            com.antivocale.app.data.local.LogEntity(
                id = "id-speakers", timestamp = 1L, taskId = "speakers",
                type = "AUDIO", status = "PROCESSING", filePath = "x", result = "")
        val written = io.mockk.slot<com.antivocale.app.data.local.RunTerminalColumns>()
        coEvery { logDao.updateRunTerminal(any(), capture(written)) } returns 0

        val (result, _) = run()

        assertTrue(result.isSuccess)
        assertEquals(0, wholeFileCalls)
        assertTrue(windowedCalls.isEmpty())
        assertEquals(SpeakerTimeline.SKIP_NATIVE_LABELS, written.captured.speakerSkipReason)
    }

    @Test
    fun `the remote-offload arm stamps the no_timeline skip reason on the row`() = runTest {
        // TASK-1058: the no-timeline log-only skip was exactly the silent
        // class the user reported (Enrico, 2026-11-27). The row now names it.
        every { backend.transcribesWholeContainer } returns true
        coEvery { backend.transcribeFile(any(), any()) } returns
            Result.success(TranscriptionResult(text = "Hello world today"))
        every { audioPreprocessor.getAudioDuration(any()) } returns 1.0
        coEvery { logDao.getByTaskId("speakers") } returns
            com.antivocale.app.data.local.LogEntity(
                id = "id-speakers", timestamp = 1L, taskId = "speakers",
                type = "AUDIO", status = "PROCESSING", filePath = "x", result = "")
        val written = io.mockk.slot<com.antivocale.app.data.local.RunTerminalColumns>()
        coEvery { logDao.updateRunTerminal(any(), capture(written)) } returns 0

        val (result, _) = run()

        assertTrue(result.isSuccess)
        assertEquals(SpeakerTimeline.SKIP_NO_TIMELINE, written.captured.speakerSkipReason)
    }

    @Test
    fun `a degraded over-budget windowed pass stamps the memory_budget skip reason on the row`() = runTest {
        // TASK-1058: when the windowed arm itself cannot complete, the row
        // is unlabeled with the budget as the honest class (the arm's own
        // reason, not the pass's generic failure).
        every { audioPreprocessor.getAudioDuration(any()) } returns 2 * 3600.0
        stubStream(FloatArray(16000))
        orchestrator.windowedDiarization = { _, _, _, _, _, _, _ -> throw IllegalStateException("native failure") }
        coEvery { logDao.getByTaskId("speakers") } returns
            com.antivocale.app.data.local.LogEntity(
                id = "id-speakers", timestamp = 1L, taskId = "speakers",
                type = "AUDIO", status = "PROCESSING", filePath = "x", result = "")
        val written = io.mockk.slot<com.antivocale.app.data.local.RunTerminalColumns>()
        coEvery { logDao.updateRunTerminal(any(), capture(written)) } returns 0

        val (result, _) = run()

        assertTrue(result.isSuccess)
        assertEquals("Hello world today", result.getOrNull())
        assertEquals(SpeakerTimeline.SKIP_MEMORY_BUDGET, written.captured.speakerSkipReason)
    }

    @Test
    fun `the skip-token mapping names the windowed arms honestly`() {
        // TASK-1058: budget gates share one token, the resumed stint its
        // own, and the VAD arm carries none (its shape is the toggle's
        // choice, not a resource limit).
        assertEquals(SpeakerTimeline.SKIP_MEMORY_BUDGET,
            SpeakerTimeline.skipTokenFor(SpeakerTimeline.Reason.OVER_BUDGET))
        assertEquals(SpeakerTimeline.SKIP_MEMORY_BUDGET,
            SpeakerTimeline.skipTokenFor(SpeakerTimeline.Reason.RETENTION_ABANDONED))
        assertEquals(SpeakerTimeline.SKIP_RESUMED_STINT,
            SpeakerTimeline.skipTokenFor(SpeakerTimeline.Reason.RESUMED_SESSION))
        assertNull(SpeakerTimeline.skipTokenFor(SpeakerTimeline.Reason.VAD_SEGMENTED))
    }

    /** Collects the orchestrator-tagged Log.i lines while [body] runs. */
    private suspend fun captureOrchestratorLogLines(body: suspend () -> Unit): List<String> {
        val lines = mutableListOf<String>()
        mockkStatic(android.util.Log::class)
        every { android.util.Log.i(any(), any()) } answers {
            if (firstArg<String>() == "TranscriptionOrchestrator") lines += secondArg<String>()
            0
        }
        // The run logs at other levels and with throwables; a static mock
        // without an answer throws, so stub every overload it may touch.
        every { android.util.Log.i(any(), any(), any()) } answers { 0 }
        every { android.util.Log.d(any(), any()) } answers { 0 }
        every { android.util.Log.d(any(), any(), any()) } answers { 0 }
        every { android.util.Log.w(any<String>(), any<String>()) } answers { 0 }
        every { android.util.Log.w(any<String>(), any<Throwable>()) } answers { 0 }
        every { android.util.Log.w(any(), any(), any()) } answers { 0 }
        every { android.util.Log.e(any(), any()) } answers { 0 }
        every { android.util.Log.e(any(), any(), any()) } answers { 0 }
        every { android.util.Log.v(any(), any()) } answers { 0 }
        every { android.util.Log.v(any(), any(), any()) } answers { 0 }
        try {
            body()
        } finally {
            unmockkStatic(android.util.Log::class)
        }
        return lines
    }

    @Test
    fun `the shared tail splits a straddling cue at the word boundary and names its clusters`() {
        val tokens = listOf(
            TimedToken("▁Hello", 0, 300),
            TimedToken("▁world", 350, 600),
            TimedToken("▁good", 650, 900),
            TimedToken("▁day", 950, 1400),
        )
        val transcription = TranscriptionResult(
            text = "Hello world good day",
            segments = listOf(TimedSegment(0, 1400, "Hello world good day", tokens = tokens)),
            processing = ProcessingContext(decodePath = "pipeline"),
        )
        // The second voice takes over at 0.8 s, nearest the "good"/"day" gap.
        val segments = listOf(DiarizedSegment(0f, 0.8f, 0, null), DiarizedSegment(0.8f, 1.4f, 1, null))

        val labeled = SpeakerLabelTail.withSpeakerLabels(transcription, segments, mapOf(1 to "Bob"))

        assertEquals(listOf("Hello world good", "day"), labeled.segments.map { it.text })
        assertEquals(listOf(0, 1), labeled.segments.map { it.speaker })
        assertEquals(listOf(null, "Bob"), labeled.segments.map { it.speakerName })
        assertTrue(labeled.segments.all { it.tokens.isEmpty() })
        assertEquals("word_boundary=1", labeled.processing?.speakerResplit)
    }

    /**
     * TASK-1060.5: the windowed pass runs 13-40 minutes on the device; the
     * per-window callback the seam exposes must reach the processing status
     * through the speaker_labels_window_progress string, with the exact
     * window-count args (the "?" form covers the unknown total).
     */
    @Test
    fun `the windowed pass surfaces its per-window progress in the status`() = runTest {
        every { audioPreprocessor.getAudioDuration(any()) } returns 2 * 3600.0
        stubStream(FloatArray(16000))
        val context = mockk<Context>(relaxed = true)
        every { context.getString(R.string.speaker_labels_window_progress, "2", "5") } returns "win 2 of 5"
        every { context.getString(R.string.speaker_labels_window_progress, "3", "?") } returns "win 3 of ?"
        orchestrator.windowedDiarization = { _, _, _, _, _, _, onWindowProgress ->
            onWindowProgress(2, 5)
            onWindowProgress(3, null)
            WindowedDiarization(
                listOf(DiarizedSegment(0f, 1f, 1, null)), emptyMap(),
                WindowedDiarizationStats(0, 0, 0, 0, 0.0, 0, 0.0))
        }

        val (result, _) = run(context)

        assertTrue(result.isSuccess)
        verify { listener.onStatusUpdate("win 2 of 5") }
        verify { listener.onStatusUpdate("win 3 of ?") }
    }
}
