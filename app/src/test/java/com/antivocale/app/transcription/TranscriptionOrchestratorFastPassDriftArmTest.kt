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
}
