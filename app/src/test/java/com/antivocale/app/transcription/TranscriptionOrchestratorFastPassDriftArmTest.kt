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
 * TASK-1381: the AUTO-RESOLUTION arm keeps the callback-less shape on
 * this lane: the fast probe selects on dir resolvability, not saved-path
 * liveness, so a dead saved path with a live staged variant drives the
 * resolution here too, with no stamp on the fast row and the debt
 * surviving the request.
 *
 * TASK-1384: the callback-less arm is VARIANT-shaped now, the same
 * comparison as the callback lane: a dead saved dir recognized as a
 * DIFFERENT variant still arms the flag, a same-variant re-home (the dead
 * dir name maps to the variant the resolution lands on) arms nothing, and
 * an unrecognized dead dir name is no drift on this lane either.
 *
 * Robolectric for the fast-arm probe (the DualGuardTest convention: the
 * candidate walk reads real context state a relaxed mock cannot answer);
 * the accurate side (gigaam) resolves nothing so the run degrades to the
 * F4 first-pass delivery, the same shape DualGuardTest pins.
 */
@RunWith(AndroidJUnit4::class)
class TranscriptionOrchestratorFastPassDriftArmTest : TranscriptionOrchestratorTestBase() {

    private lateinit var driftFlag: AtomicReference<Set<String>>

    private val fastText = "prima passata completa con abbastanza parole da sembrare un vocale vero"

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

    /**
     * The shared fast-pass scaffold: a GIGAAM-preferred audio request whose
     * fast-arm probe resolves the whisper entry onto [resolveDir], while
     * [corruptDir] (when set) fails its load with a corrupt verdict, and the
     * saved whisper path reads [savedPath]. The ALL-sweep stub is here
     * unconditionally: an unstubbed relaxed Flow explodes inside the walk's
     * runCatching and silently kills the fast arm (the modelPath trap).
     */
    private fun stageFastPass(context: Context, resolveDir: File, corruptDir: File?, savedPath: String) {
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } coAnswers {
            when ((thirdArg<BackendConfig>() as? BackendConfig.SherpaOnnxConfig)?.modelDir) {
                corruptDir?.absolutePath ->
                    Result.failure(TranscriptionException.CorruptModelFiles("corrupt files (test)"))
                resolveDir.absolutePath -> Result.success(Unit)
                else -> Result.failure(TranscriptionException.NotInitialized())
            }
        }
        val fastBackend = mockk<TranscriptionBackend>(relaxed = true) {
                // TASK-1409 A2: a relaxed mockk fabricates a child mock for the nullable
                // gate; the interface default (no per-file gate) must hold.
                every { fileLanguageGate } returns null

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
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.WHISPER) } returns flowOf(savedPath)
    }

    private suspend fun runFastRequest(
        context: Context,
        scope: kotlinx.coroutines.CoroutineScope,
        taskId: String,
    ): Result<String> = orchestrator.processRequest(
        taskId = taskId, requestType = "audio",
        filePath = "/path/to/audio.wav",
        overrides = RequestOverrides(source = null, sourcePackage = null),
        queuePosition = 1, queueTotal = 1,
        context = context, cacheDir = File("/cache"),
        listener = listener, coroutineScope = scope)

    @Test
    fun `a fast pass heal onto a sibling persists it and arms the flag without stamping the fast row`() = runTest {
        // Both dirs carry VALID shapes (the base helper's): the fast-arm probe
        // validates structurally, and the corrupt verdict below is the
        // mock's (the DeferralTest discipline: the load gate is the mocked
        // verdict).
        val context = ApplicationProvider.getApplicationContext<Context>()
        val turboDir = stageCatalogVariantDir(context, BuiltInBackendIds.WHISPER, "turbo")
        val smallDir = stageCatalogVariantDir(context, BuiltInBackendIds.WHISPER, "small")
        stageFastPass(context, smallDir, corruptDir = turboDir, savedPath = turboDir.absolutePath)

        val result = runFastRequest(context, this, "fast-heal")

        assertTrue("the F4 delivery failed: ${result.exceptionOrNull()}", result.isSuccess)
        // The heal persisted the sibling over the user's turbo choice, with no callback on this lane.
        coVerify(exactly = 1) { preferencesManager.saveSherpaModelPath(BuiltInBackendIds.WHISPER, smallDir.absolutePath) }
        assertTrue("the no-callback catalog heal must arm the flag",
            driftFlag.get().contains(BuiltInBackendIds.WHISPER))
        // The fast row's text is superseded by phase 2: no stamp on this lane.
        coVerify(exactly = 0) { logDao.setSwitchedToSibling(any()) }
    }

    /**
     * TASK-1384 AC1 on the fast lane: a same-variant re-home is no drift on
     * the callback-less lane either. The dead saved dir's NAME is the staged
     * small variant's dirName (the directory lives elsewhere, so the fast
     * probe cannot keep it), the resolution lands on the staged small dir:
     * same variant, another directory, so the resolution persists and stamps
     * no row, but the one-shot flag stays empty. The debt that never arms
     * cannot burn the entry's next real transcription.
     */
    @Test
    fun `a fast pass same-variant re-home resolves without arming the flag`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val smallDir = stageCatalogVariantDir(context, BuiltInBackendIds.WHISPER, "small")
        stageFastPass(context, smallDir, corruptDir = null,
            savedPath = "/models/av-1384-rehomed/sherpa-onnx-whisper-small")

        val result = runFastRequest(context, this, "fast-rehome")

        assertTrue("the F4 delivery failed: ${result.exceptionOrNull()}", result.isSuccess)
        coVerify(exactly = 1) { preferencesManager.saveSherpaModelPath(BuiltInBackendIds.WHISPER, smallDir.absolutePath) }
        assertTrue("a same-variant re-home must arm nothing on the fast lane",
            driftFlag.get().isEmpty())
        coVerify(exactly = 0) { logDao.setSwitchedToSibling(any()) }
    }

    /**
     * TASK-1384 AC1's arm half on the fast lane: a dead saved dir recognized
     * as a DIFFERENT variant (turbo) resolving onto the staged small dir is
     * real variant drift on the callback-less lane too, so the resolution
     * persists and arms the one-shot flag, stamping no row; the debt
     * survives the request (the gigaam consumer does not spend a whisper
     * key).
     */
    @Test
    fun `a fast pass auto-resolution onto a different variant still arms the flag without stamping`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val smallDir = stageCatalogVariantDir(context, BuiltInBackendIds.WHISPER, "small")
        stageFastPass(context, smallDir, corruptDir = null,
            savedPath = "/models/av-1384-dead/sherpa-onnx-whisper-turbo")

        val result = runFastRequest(context, this, "fast-variant-drift")

        assertTrue("the F4 delivery failed: ${result.exceptionOrNull()}", result.isSuccess)
        coVerify(exactly = 1) { preferencesManager.saveSherpaModelPath(BuiltInBackendIds.WHISPER, smallDir.absolutePath) }
        assertTrue("a different-variant resolution must arm the flag on the fast lane",
            driftFlag.get().contains(BuiltInBackendIds.WHISPER))
        coVerify(exactly = 0) { logDao.setSwitchedToSibling(any()) }
    }

    /**
     * TASK-1384's unrecognized corner on the fast lane: a dead saved dir
     * whose name maps to NO catalog variant is unclaimable evidence, so it
     * is no drift on the callback-less lane either (the resolution still
     * persists, nothing marks).
     */
    @Test
    fun `a fast pass resolution over an unrecognized dead saved dir arms nothing`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val smallDir = stageCatalogVariantDir(context, BuiltInBackendIds.WHISPER, "small")
        stageFastPass(context, smallDir, corruptDir = null,
            savedPath = "/models/av-1384-fast-dead-whisper")

        val result = runFastRequest(context, this, "fast-unrecognized")

        assertTrue("the F4 delivery failed: ${result.exceptionOrNull()}", result.isSuccess)
        coVerify(exactly = 1) { preferencesManager.saveSherpaModelPath(BuiltInBackendIds.WHISPER, smallDir.absolutePath) }
        assertTrue("an unrecognized dead dir is unclaimable: the flag must stay empty",
            driftFlag.get().isEmpty())
        coVerify(exactly = 0) { logDao.setSwitchedToSibling(any()) }
    }
}
