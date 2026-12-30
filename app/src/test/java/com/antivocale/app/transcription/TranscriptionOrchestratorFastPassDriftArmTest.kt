package com.antivocale.app.transcription

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.mockk.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import android.content.Context
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * TASK-1358 AC1: the healModelDir Sibling arm on a stamp-less lane. A
 * corrupt whisper variant is the SAVED path while a healthy sibling sits
 * beside it, and whisper resolves as the TWO-PASS FAST arm (the JVM's only
 * no-callback catalog lane: cohere hides from the fast probe without the
 * runner binary, and the completing-session resume carries its own fixture,
 * deferred with the reason recorded on the task). The fast load's heal
 * persists the sibling over the user's choice and ARMS the one-shot drift
 * flag; the fast pass's own row is never stamped (its text is superseded by
 * phase 2), and the flag survives for the entry's first real transcription.
 *
 * TASK-1381: the AUTO-RESOLUTION arm keeps the same callback-less shape on
 * this lane: the fast probe selects on dir resolvability, not saved-path
 * liveness, so a dead saved path with a live staged variant drives the
 * resolution here too, arming the path-shaped one-shot flag exactly as
 * before (AC3's stamp-less lanes are unchanged) with no stamp on the fast
 * row and the debt surviving the request.
 *
 * Robolectric for the fast-arm probe (the DualGuardTest convention: the
 * candidate walk reads real context state a relaxed mock cannot answer);
 * the accurate side (gigaam) resolves nothing so the run degrades to the
 * F4 first-pass delivery, the same shape DualGuardTest pins.
 */
@RunWith(AndroidJUnit4::class)
class TranscriptionOrchestratorFastPassDriftArmTest : TranscriptionOrchestratorTestBase() {

    private lateinit var driftFlag: AtomicReference<Set<String>>

    override fun baseSetUp() {
        super.baseSetUp()
        every { preferencesManager.inferenceProvider } returns flowOf("auto")
        every { preferencesManager.transcriptionLanguage } returns flowOf("auto")
    }

    @Before
    fun setUpRequestShape() {
        stubDefaultWhisperPreferences()
        driftFlag = stubHealedPathDriftRoundTrip()
    }

    @Test
    fun `a fast pass heal onto a sibling persists it and arms the flag without stamping the fast row`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // Both dirs carry VALID shapes (the base helper's): the fast-arm probe
        // validates structurally, and the corrupt verdict below is the
        // mock's (the DeferralTest discipline: the load gate is the mocked
        // verdict).
        val turboDir = stageCatalogVariantDir(context, BuiltInBackendIds.WHISPER, "turbo")
        val smallDir = stageCatalogVariantDir(context, BuiltInBackendIds.WHISPER, "small")
        val fastText = "prima passata completa con abbastanza parole da sembrare un vocale vero"

        coEvery { backendManager.setActiveBackend(any(), any(), any()) } coAnswers {
            when ((thirdArg<BackendConfig>() as? BackendConfig.SherpaOnnxConfig)?.modelDir) {
                turboDir.absolutePath ->
                    Result.failure(TranscriptionException.CorruptModelFiles("corrupt files (test)"))
                smallDir.absolutePath -> Result.success(Unit)
                else -> Result.failure(TranscriptionException.NotInitialized())
            }
        }
        val fastBackend = mockk<TranscriptionBackend>(relaxed = true) {
            every { id } returns BuiltInBackendIds.WHISPER
            every { isReady() } returns true
            every { isAudioSupported() } returns true
            every { supportsAudio } returns true
            every { maxChunkDurationSeconds } returns null
            every { displayName } returns "Whisper"
        }
        every { backendManager.hasActiveBackend() } returns false
        every { backendManager.getActiveBackend() } returns fastBackend
        coEvery { fastBackend.transcribeAudio(any(), any(), any()) } returns
            Result.success(TranscriptionResult(text = fastText))
        coEvery { fastBackend.transcribeAudioStreaming(any(), any(), any(), any()) } returns
            Result.success(TranscriptionResult(text = fastText))
        stubPreprocessing(listOf(FloatArray(1600)), 8.0)
        every { preferencesManager.refinementEnabled } returns flowOf(true)
        every { preferencesManager.transcriptionBackend } returns flowOf(BuiltInBackendIds.GIGAAM)
        // The fast-arm fallback walk reads EVERY candidate entry's saved path
        // (the modelPath trap: an unstubbed relaxed Flow explodes inside the
        // walk's runCatching and silently kills the fast arm).
        BuiltInBackendIds.ALL.forEach { id ->
            every { preferencesManager.sherpaModelPath(id) } returns flowOf("")
        }
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.WHISPER) } returns flowOf(turboDir.absolutePath)

        val result = orchestrator.processRequest(
            taskId = "fast-heal", requestType = "audio",
            filePath = "/path/to/audio.wav",
            overrides = RequestOverrides(source = null, sourcePackage = null),
            queuePosition = 1, queueTotal = 1,
            context = context, cacheDir = File("/cache"),
            listener = listener, coroutineScope = this)

        assertTrue("the F4 delivery failed: ${result.exceptionOrNull()}", result.isSuccess)
        // The heal persisted the sibling over the user's turbo choice, with no callback on this lane.
        coVerify(exactly = 1) { preferencesManager.saveSherpaModelPath(BuiltInBackendIds.WHISPER, smallDir.absolutePath) }
        assertTrue("the no-callback catalog heal must arm the flag",
            driftFlag.get().contains(BuiltInBackendIds.WHISPER))
        // The fast row's text is superseded by phase 2: no stamp on this lane.
        coVerify(exactly = 0) { logDao.setSwitchedToSibling(any()) }
    }

    /**
     * TASK-1381 AC3: the callback-less AUTO-RESOLUTION arm keeps the
     * TASK-1358 shape: a dead saved path (non-blank, no user-dir choice lost
     * in the recognition sense) resolves to the staged variant on the fast
     * load, persists it, arms the path-shaped one-shot flag, and stamps no
     * row; the debt survives the request (the gigaam consumer does not spend
     * a whisper key).
     */
    @Test
    fun `a fast pass auto-resolution over a dead saved path arms the flag without stamping`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val smallDir = stageCatalogVariantDir(context, BuiltInBackendIds.WHISPER, "small")
        val fastText = "prima passata completa con abbastanza parole da sembrare un vocale vero"

        coEvery { backendManager.setActiveBackend(any(), any(), any()) } coAnswers {
            when ((thirdArg<BackendConfig>() as? BackendConfig.SherpaOnnxConfig)?.modelDir) {
                smallDir.absolutePath -> Result.success(Unit)
                else -> Result.failure(TranscriptionException.NotInitialized())
            }
        }
        val fastBackend = mockk<TranscriptionBackend>(relaxed = true) {
            every { id } returns BuiltInBackendIds.WHISPER
            every { isReady() } returns true
            every { isAudioSupported() } returns true
            every { supportsAudio } returns true
            every { maxChunkDurationSeconds } returns null
            every { displayName } returns "Whisper"
        }
        every { backendManager.hasActiveBackend() } returns false
        every { backendManager.getActiveBackend() } returns fastBackend
        coEvery { fastBackend.transcribeAudio(any(), any(), any()) } returns
            Result.success(TranscriptionResult(text = fastText))
        coEvery { fastBackend.transcribeAudioStreaming(any(), any(), any(), any()) } returns
            Result.success(TranscriptionResult(text = fastText))
        stubPreprocessing(listOf(FloatArray(1600)), 8.0)
        every { preferencesManager.refinementEnabled } returns flowOf(true)
        every { preferencesManager.transcriptionBackend } returns flowOf(BuiltInBackendIds.GIGAAM)
        BuiltInBackendIds.ALL.forEach { id ->
            every { preferencesManager.sherpaModelPath(id) } returns flowOf("")
        }
        // A non-blank DEAD saved path: the fast load's auto-resolution moves
        // it onto the staged small dir (the variant identity is irrelevant on
        // this lane: the arm stays path-shaped).
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.WHISPER) } returns
            flowOf("/models/av-1381-fast-dead-whisper")

        val result = orchestrator.processRequest(
            taskId = "fast-resolve", requestType = "audio",
            filePath = "/path/to/audio.wav",
            overrides = RequestOverrides(source = null, sourcePackage = null),
            queuePosition = 1, queueTotal = 1,
            context = context, cacheDir = File("/cache"),
            listener = listener, coroutineScope = this)

        assertTrue("the F4 delivery failed: ${result.exceptionOrNull()}", result.isSuccess)
        coVerify(exactly = 1) { preferencesManager.saveSherpaModelPath(BuiltInBackendIds.WHISPER, smallDir.absolutePath) }
        assertTrue("the callback-less auto-resolution must arm the flag",
            driftFlag.get().contains(BuiltInBackendIds.WHISPER))
        coVerify(exactly = 0) { logDao.setSwitchedToSibling(any()) }
    }
}
