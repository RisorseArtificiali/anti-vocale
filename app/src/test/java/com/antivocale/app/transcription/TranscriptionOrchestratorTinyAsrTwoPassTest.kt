package com.antivocale.app.transcription

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * TASK-1409 B1-fix2 (review rule 2b): a two-pass run with TinyASR as the
 * ACCURATE engine derives the row's model-credit name AFTER the load. The
 * pre-B1-fix2 code preferred the pre-load phase2Name (computed on the
 * saved path before ensureBackendLoaded), so a pinned language whose
 * covering pack loaded during the phase-2 load left the row naming the
 * OLD pack. The credit names the pack that decodes.
 *
 * Robolectric for the fast-arm probe (the DualGuardTest convention: the
 * candidate walk reads real context state a relaxed mock cannot answer).
 */
@RunWith(AndroidJUnit4::class)
class TranscriptionOrchestratorTinyAsrTwoPassTest : TranscriptionOrchestratorTestBase() {

    private val fastText = "prima passata completa con abbastanza parole da sembrare un vocale vero"

    /** The active resident as a store (the load swaps it per phase). */
    private val activeBackend = MutableStateFlow<TranscriptionBackend?>(null)
    private lateinit var tinyasrSavedPath: MutableStateFlow<String>

    @Before
    override fun baseSetUp() {
        super.baseSetUp()
        stubDefaultWhisperPreferences()
        every { preferencesManager.inferenceProvider } returns flowOf("auto")
        every { preferencesManager.transcriptionLanguage } returns flowOf("de")
        every { preferencesManager.refinementEnabled } returns flowOf(true)
        every { preferencesManager.progressiveTranscription } returns flowOf(false)
        every { preferencesManager.vadEnabled } returns flowOf(false)
        every { preferencesManager.speakerLabelsEnabled } returns flowOf(false)
        orchestrator.emptyChunkRecoveryEnabled = false
        BuiltInBackendIds.ALL.forEach { id ->
            every { preferencesManager.sherpaModelPath(id) } returns flowOf("")
        }
        tinyasrSavedPath = stubTinyAsrSavedPathStore()
        every { preferencesManager.transcriptionBackend } returns flowOf(BuiltInBackendIds.TINYASR)
        every { audioPreprocessor.getAudioDuration(any()) } returns 8.0
        coEvery { transcriptionCalibrator.getEstimate(any(), any()) } returns null
        stubPreprocessing(listOf(FloatArray(1600)), 8.0)
    }

    /**
     * The two-pass scaffold: whisper is the FAST arm (staged so the probe's
     * candidate walk resolves it), TinyASR the ACCURATE side with a de pin
     * whose covering fr-de pack loads during the phase-2 load.
     */
    private fun stageTwoPass(context: Context) {
        val smallDir = stageCatalogVariantDir(context, BuiltInBackendIds.WHISPER, "small")
        stageTinyasrPack(context.filesDir, "en-es-it-pt")
        stageTinyasrPack(context.filesDir, "fr-de")
        tinyasrSavedPath.value = File(context.filesDir, "tinyasr/tinyasr-en-es-it-pt").absolutePath

        val fastBackend = mockk<TranscriptionBackend>(relaxed = true) {
            every { fileLanguageGate } returns null
            every { id } returns BuiltInBackendIds.WHISPER
            every { isReady() } returns true
            every { isAudioSupported() } returns true
            every { supportsAudio } returns true
            every { maxChunkDurationSeconds } returns null
            every { displayName } returns "Whisper"
            every { getModelPath() } returns smallDir.absolutePath
        }
        val accurateBackend = stubStreamingBackend(BuiltInBackendIds.TINYASR, "TinyASR")
        every { backendManager.hasActiveBackend() } returns false
        every { backendManager.getActiveBackend() } answers { activeBackend.value }
        coEvery { backendManager.getBackend(any()) } answers {
            if (firstArg<String>() == BuiltInBackendIds.WHISPER) fastBackend else accurateBackend
        }
        // The manager as a store: the load swaps the resident (whisper for
        // the fast pass, tinyasr for phase 2), the decodes read whoever is
        // active in THEIR phase. The tinyasr resident's MODEL PATH follows
        // its load (B1-fix3: the phase-2 credit derives the pack name from
        // the RESIDENT path, the same in-memory authority production reads).
        val tinyasrLoadedDir = java.util.concurrent.atomic.AtomicReference<String?>(
            File(context.filesDir, "tinyasr/tinyasr-en-es-it-pt").absolutePath)
        every { accurateBackend.getModelPath() } answers { tinyasrLoadedDir.get() }
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } coAnswers {
            activeBackend.value = if (firstArg<String>() == BuiltInBackendIds.WHISPER) fastBackend
            else accurateBackend
            (thirdArg<BackendConfig>() as? BackendConfig.TinyAsrConfig)?.asrPath?.let {
                tinyasrLoadedDir.set(File(File(it).parent).absolutePath)
            }
            Result.success(Unit)
        }
        coEvery { fastBackend.transcribeAudioStreaming(any(), any(), any(), any()) } returns
            Result.success(TranscriptionResult(text = fastText))
        coEvery { accurateBackend.transcribeAudio(any(), any(), any()) } returns
            Result.success(TranscriptionResult(text = "decodifica accurata", detectedLanguage = "de"))
        coEvery { accurateBackend.transcribeAudioStreaming(any(), any(), any(), any()) } returns
            Result.success(TranscriptionResult(text = "decodifica accurata", detectedLanguage = "de"))
    }

    @Test
    fun `the two-pass row names the covering pack the phase-2 load selected`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        stageTwoPass(context)

        val result = orchestrator.processRequest(
            taskId = "twopass-credit", requestType = "audio",
            filePath = "/path/to/audio.wav",
            overrides = RequestOverrides(source = null, sourcePackage = null),
            queuePosition = 1, queueTotal = 1,
            context = context, cacheDir = File("/cache"),
            listener = listener, coroutineScope = this)

        assertTrue("the run failed: ${result.exceptionOrNull()}", result.isSuccess)
        val names = mutableListOf<String>()
        io.mockk.coVerify(atLeast = 1) { logDao.setModelName(eq("twopass-credit"), capture(names)) }
        val frTitle = context.variantTitle(
            com.antivocale.app.transcription.CatalogVariantUi.of(
                BuiltInBackendIds.TINYASR, "fr-de"))
        val enTitle = context.variantTitle(
            com.antivocale.app.transcription.CatalogVariantUi.of(
                BuiltInBackendIds.TINYASR, "en-es-it-pt"))
        // The PHASE-2 CREDIT write is the seam: it must name the covering
        // pack the load selected. A degraded refinement's F8 re-credit may
        // overwrite the row with the FAST model afterward (the designed
        // F8 rule), so the assertion targets the credit writes, not the
        // final row state.
        assertTrue("the phase-2 credit names the covering pack (names=$names)",
            names.any { it.contains(frTitle) })
        assertTrue("never the pre-load saved pack (names=$names)",
            names.none { it.contains(enTitle) })
    }
}
