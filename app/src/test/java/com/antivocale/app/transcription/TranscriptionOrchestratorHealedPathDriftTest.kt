package com.antivocale.app.transcription

import io.mockk.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * TASK-1358/1381: the healed-path drift flag's catalog-side rules. Pins:
 *
 * - TASK-1358 (catalog auto-resolution): a BLANK saved path persists the
 *   resolution but names no user choice, so nothing arms or stamps, both
 *   lanes.
 * - TASK-1381 AC1: on a callback lane an auto-resolution onto a DIFFERENT
 *   variant stamps the current row and arms nothing.
 * - TASK-1381 AC2, reshaped by TASK-1384: an auto-resolution onto the SAME
 *   variant in another directory (a catalog revision renamed the dir; the
 *   orphan cleaner reclaimed the old one) neither stamps nor arms, on every
 *   lane: catalog and whistle, transcription lane and text lane (the whistle
 *   catalog carries a single variant, so EVERY whistle heal is this case by
 *   construction).
 * - TASK-1384: an UNRECOGNIZED saved dir name is unclaimable evidence (the
 *   strict recognizer returns null, never the default-variant guess), so it
 *   is no drift even when the resolution lands on a real variant dir.
 * The healModelDir Sibling arm's no-callback pin and the callback-less
 * AUTO-RESOLUTION arm's pin (the two-pass fast load: the fast probe selects on
 * dir resolvability, not saved-path liveness, so a fast catalog entry with a
 * dead saved path drives the arm) live in the Robolectric class
 * TranscriptionOrchestratorFastPassDriftArmTest: the fast-arm probe needs a
 * real context. The completing-session resume, the other callback-less
 * catalog lane, keeps the same TASK-1358 shape untested here, the same
 * fixture deferral TASK-1358 recorded.
 *
 * The same-variant text requests are text on purpose: the pin is the FLAG
 * STATE and the ROW, not the delivered text, and the text request's post-load
 * failure (a sherpa engine does not generate text) proves the load itself ran
 * to completion.
 */
class TranscriptionOrchestratorHealedPathDriftTest : TranscriptionOrchestratorTestBase() {

    private lateinit var driftFlag: AtomicReference<Set<String>>

    override fun baseSetUp() {
        super.baseSetUp()
        every { preferencesManager.inferenceProvider } returns flowOf("auto")
        every { preferencesManager.transcriptionLanguage } returns flowOf("auto")
    }

    @Before
    fun setUpFlagAndCommonPrefs() {
        stubDefaultWhisperPreferences()
        every { preferencesManager.refinementEnabled } returns flowOf(false)
        driftFlag = stubHealedPathDriftRoundTrip()
    }

    private suspend fun runTextRequest(
        context: android.content.Context,
        scope: kotlinx.coroutines.CoroutineScope,
        taskId: String,
    ): Result<String> = orchestrator.processRequest(
        taskId = taskId,
        requestType = "text",
        filePath = null,
        overrides = RequestOverrides(prompt = "hi", source = null, sourcePackage = null),
        queuePosition = 1,
        queueTotal = 1,
        context = context,
        cacheDir = File("/cache"),
        listener = listener,
        coroutineScope = scope,
    )

    @Test
    fun `catalog auto-resolution over a blank saved path persists but arms nothing`() = runTest {
        val context = createMockContext("av-1358-")
        val smallDir = stageCatalogVariantDir(context, BuiltInBackendIds.WHISPER, "small")
        delegateSetActiveBackendToRealBackend(healthyDir = smallDir)
        every { preferencesManager.transcriptionBackend } returns flowOf(BuiltInBackendIds.WHISPER)
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.WHISPER) } returns flowOf("")

        runTextRequest(context, this, "blank-saved")

        // The resolution ran and persisted (resolved != blank), but a blank
        // saved path named no user choice: no drift, no flag.
        coVerify(exactly = 1) { preferencesManager.saveSherpaModelPath(BuiltInBackendIds.WHISPER, smallDir.absolutePath) }
        assertTrue("a blank saved path is no user choice: the flag must stay empty", driftFlag.get().isEmpty())
    }

    /**
     * TASK-1381 AC2 on a callback lane whose request is not a transcript row:
     * the dead saved dir names no catalog dirName, so the strict recognizer
     * (TASK-1384) cannot claim a variant on that side and the resolution
     * claims no drift: neither a stamp nor an arm. The text request's
     * post-load failure proves the load ran.
     */
    @Test
    fun `catalog auto-resolution onto the same variant neither arms nor stamps on the text lane`() = runTest {
        val context = createMockContext("av-1381-")
        val smallDir = stageCatalogVariantDir(context, BuiltInBackendIds.WHISPER, "small")
        delegateSetActiveBackendToRealBackend(healthyDir = smallDir)
        every { preferencesManager.transcriptionBackend } returns flowOf(BuiltInBackendIds.WHISPER)
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.WHISPER) } returns
            flowOf("/models/av-1381-renamed-away-whisper")

        runTextRequest(context, this, "same-variant-text")

        coVerify(exactly = 1) { preferencesManager.saveSherpaModelPath(BuiltInBackendIds.WHISPER, smallDir.absolutePath) }
        assertTrue("a same-variant resolution is no drift: the flag must stay empty", driftFlag.get().isEmpty())
        coVerify(exactly = 0) { logDao.setSwitchedToSibling(any()) }
    }

    /** TASK-1381 AC1: a DIFFERENT variant on the transcription lane stamps the current row, arms nothing. */
    @Test
    fun `a transcription lane auto-resolution onto a different variant stamps the current row and arms nothing`() = runTest {
        val context = createMockContext("av-1381-")
        val smallDir = stageCatalogVariantDir(context, BuiltInBackendIds.WHISPER, "small")
        delegateSetActiveBackendToRealBackend(healthyDir = smallDir)
        val whisper = mockk<TranscriptionBackend>(relaxed = true) {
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
        every { backendManager.getActiveBackend() } returns whisper
        stubWholeFileDecode(whisper, "transcript from the sibling variant")
        every { preferencesManager.transcriptionBackend } returns flowOf(BuiltInBackendIds.WHISPER)
        // The saved path names the RECOGNIZED turbo variant, whose dir is gone:
        // the resolution lands on small, a different variant.
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.WHISPER) } returns
            flowOf(File(context.filesDir, "whisper/sherpa-onnx-whisper-turbo").absolutePath)

        val result = orchestrator.processRequest(
            taskId = "variant-drift", requestType = "audio",
            filePath = "/path/to/audio.wav",
            overrides = RequestOverrides(source = null, sourcePackage = null),
            queuePosition = 1, queueTotal = 1,
            context = context, cacheDir = File("/cache"),
            listener = listener, coroutineScope = this)

        assertTrue("the request failed: ${result.exceptionOrNull()}", result.isSuccess)
        coVerify(exactly = 1) { preferencesManager.saveSherpaModelPath(BuiltInBackendIds.WHISPER, smallDir.absolutePath) }
        // The CURRENT row is told (the TASK-1358 adjacent defect)...
        coVerify(exactly = 1) { logDao.setSwitchedToSibling("variant-drift") }
        // ...so no flag debt may survive for the NEXT row (no double mark).
        assertTrue("the stamped row must leave no flag debt", driftFlag.get().isEmpty())
    }

    /**
     * TASK-1381 review F1: a GENERIC load failure (OOM, transient) keeps the
     * next row's mark: the resolved path was already persisted, so without
     * the fallback arm the next request would see saved == resolved and the
     * variant takeover would be permanently untold. The failure is
     * deliberately NON-typed: a typed verdict routes into the heal chain,
     * whose NoSibling early return is the disclosed F4 corner (the
     * sibling-retry failure keeps its TASK-1358 shape). The whistle twin has
     * no such test: its single variant makes every failure same-variant, the
     * AC2 no-mark case.
     */
    @Test
    fun `a failed load after a different-variant auto-resolution arms the flag instead`() = runTest {
        val context = createMockContext("av-1381-")
        val smallDir = stageCatalogVariantDir(context, BuiltInBackendIds.WHISPER, "small")
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } coAnswers {
            Result.failure(TranscriptionException.ModelLoadError("transient load failure (test)"))
        }
        every { preferencesManager.transcriptionBackend } returns flowOf(BuiltInBackendIds.WHISPER)
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.WHISPER) } returns
            flowOf(File(context.filesDir, "whisper/sherpa-onnx-whisper-turbo").absolutePath)

        val result = orchestrator.processRequest(
            taskId = "variant-drift-failed", requestType = "audio",
            filePath = "/path/to/audio.wav",
            overrides = RequestOverrides(source = null, sourcePackage = null),
            queuePosition = 1, queueTotal = 1,
            context = context, cacheDir = File("/cache"),
            listener = listener, coroutineScope = this)

        assertTrue("the load unexpectedly succeeded: ${result.getOrNull()}", result.isFailure)
        coVerify(exactly = 1) { preferencesManager.saveSherpaModelPath(BuiltInBackendIds.WHISPER, smallDir.absolutePath) }
        coVerify(exactly = 0) { logDao.setSwitchedToSibling(any()) }
        assertTrue("a failed stamp keeps the debt", driftFlag.get().contains(BuiltInBackendIds.WHISPER))
    }

    /**
     * TASK-1381 AC2 on the transcription lane, the updated TASK-1358 boundary
     * pin: the dead saved dir names no catalog dirName, so the strict
     * recognizer (TASK-1384) cannot claim a variant on that side: same
     * variant by absence of evidence, neither a stamp nor an arm.
     */
    @Test
    fun `a transcription lane auto-resolution onto the same variant neither arms nor stamps`() = runTest {
        val context = createMockContext("av-1381-")
        val smallDir = stageCatalogVariantDir(context, BuiltInBackendIds.WHISPER, "small")
        delegateSetActiveBackendToRealBackend(healthyDir = smallDir)
        val whisper = mockk<TranscriptionBackend>(relaxed = true) {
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
        every { backendManager.getActiveBackend() } returns whisper
        stubWholeFileDecode(whisper, "transcript from the sibling variant")
        every { preferencesManager.transcriptionBackend } returns flowOf(BuiltInBackendIds.WHISPER)
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.WHISPER) } returns
            flowOf("/models/av-1381-renamed-away-whisper")

        val result = orchestrator.processRequest(
            taskId = "lane-same-variant", requestType = "audio",
            filePath = "/path/to/audio.wav",
            overrides = RequestOverrides(source = null, sourcePackage = null),
            queuePosition = 1, queueTotal = 1,
            context = context, cacheDir = File("/cache"),
            listener = listener, coroutineScope = this)

        assertTrue("the request failed: ${result.exceptionOrNull()}", result.isSuccess)
        coVerify(exactly = 1) { preferencesManager.saveSherpaModelPath(BuiltInBackendIds.WHISPER, smallDir.absolutePath) }
        assertTrue("a same-variant resolution is no drift: the flag must stay empty", driftFlag.get().isEmpty())
        coVerify(exactly = 0) { logDao.setSwitchedToSibling(any()) }
    }

    /**
     * TASK-1384's unrecognized corner ON THE CALLBACK LANE, the second
     * angle: a vanished dirName that maps to NO catalog variant (a retired
     * dirName of a non-default variant) must not read as a variant change
     * onto the variant the resolution lands on. Under the pre-1384 default
     * fallback the saved side read as the default (small) and the takeover
     * onto turbo stamped a row that never switched; the strict recognizer
     * returns null there and the takeover is silent.
     */
    @Test
    fun `an unrecognized retired dirName does not stamp a takeover onto the resolved variant`() = runTest {
        val context = createMockContext("av-1384-")
        // Only turbo is staged: the resolution lands on turbo.
        val turboDir = stageCatalogVariantDir(context, BuiltInBackendIds.WHISPER, "turbo")
        delegateSetActiveBackendToRealBackend(healthyDir = turboDir)
        val whisper = mockk<TranscriptionBackend>(relaxed = true) {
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
        every { backendManager.getActiveBackend() } returns whisper
        stubWholeFileDecode(whisper, "transcript from the resolved variant")
        every { preferencesManager.transcriptionBackend } returns flowOf(BuiltInBackendIds.WHISPER)
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.WHISPER) } returns
            flowOf("/models/av-1384-retired-turbo-name")

        val result = orchestrator.processRequest(
            taskId = "retired-name", requestType = "audio",
            filePath = "/path/to/audio.wav",
            overrides = RequestOverrides(source = null, sourcePackage = null),
            queuePosition = 1, queueTotal = 1,
            context = context, cacheDir = File("/cache"),
            listener = listener, coroutineScope = this)

        assertTrue("the request failed: ${result.exceptionOrNull()}", result.isSuccess)
        coVerify(exactly = 1) { preferencesManager.saveSherpaModelPath(BuiltInBackendIds.WHISPER, turboDir.absolutePath) }
        assertTrue("an unclaimable saved name is no drift: the flag must stay empty",
            driftFlag.get().isEmpty())
        coVerify(exactly = 0) { logDao.setSwitchedToSibling(any()) }
    }

    /**
     * TASK-1381 AC2, whistle text lane: the catalog carries ONE whistle
     * variant, so a dead non-canonical saved dir resolves into the same
     * variant's dir: neither a stamp nor an arm on a callback lane. The blank
     * half keeps the TASK-1358 blank-saved-path pin.
     */
    @Test
    fun `whistle auto-resolution is same-variant by construction and neither arms nor stamps`() = runTest {
        val context = createMockContext("av-1381-")
        val resolvedDir = stageCatalogVariantDir(context, BuiltInBackendIds.WHISTLE, "v1")
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } coAnswers { Result.success(Unit) }

        // Blank saved path: no user choice, nothing marks.
        every { preferencesManager.transcriptionBackend } returns flowOf(BuiltInBackendIds.WHISTLE)
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.WHISTLE) } returns flowOf("")
        runTextRequest(context, this, "whistle-blank")
        assertTrue(driftFlag.get().isEmpty())

        // Non-blank dead saved dir: same variant (the only one), another
        // directory: no drift to tell.
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.WHISTLE) } returns
            flowOf("/models/av-1381-renamed-away-whistle")
        runTextRequest(context, this, "whistle-dead")
        assertTrue("a same-variant whistle resolution is no drift: the flag must stay empty",
            driftFlag.get().isEmpty())
        // The mock's path flow does not round-trip the save, so BOTH requests
        // resolve the dead path and persist the canonical dir.
        coVerify(exactly = 2) { preferencesManager.saveSherpaModelPath(BuiltInBackendIds.WHISTLE, resolvedDir.absolutePath) }
        coVerify(exactly = 0) { logDao.setSwitchedToSibling(any()) }
    }

    /** TASK-1381 AC2, whistle transcription lane: same single-variant collapse, end to end on the audio surface. */
    @Test
    fun `a whistle transcription lane heal neither stamps nor arms`() = runTest {
        val context = createMockContext("av-1381-")
        val resolvedDir = stageCatalogVariantDir(context, BuiltInBackendIds.WHISTLE, "v1")
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } coAnswers { Result.success(Unit) }
        val whistle = mockk<TranscriptionBackend>(relaxed = true) {
                // TASK-1409 A2: a relaxed mockk fabricates a child mock for the nullable
                // gate; the interface default (no per-file gate) must hold.
                every { fileLanguageGate } returns null

            every { id } returns BuiltInBackendIds.WHISTLE
            every { isReady() } returns true
            every { isAudioSupported() } returns true
            every { supportsAudio } returns true
            every { maxChunkDurationSeconds } returns null
            every { displayName } returns "Whistle"
        }
        every { backendManager.getActiveBackend() } returns whistle
        stubWholeFileDecode(whistle, "transcript from the healed whistle dir")
        every { preferencesManager.transcriptionBackend } returns flowOf(BuiltInBackendIds.WHISTLE)
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.WHISTLE) } returns
            flowOf("/models/av-1381-renamed-away-whistle")

        val result = orchestrator.processRequest(
            taskId = "whistle-lane", requestType = "audio",
            filePath = "/path/to/audio.wav",
            overrides = RequestOverrides(source = null, sourcePackage = null),
            queuePosition = 1, queueTotal = 1,
            context = context, cacheDir = File("/cache"),
            listener = listener, coroutineScope = this)

        assertTrue("the request failed: ${result.exceptionOrNull()}", result.isSuccess)
        coVerify(exactly = 1) { preferencesManager.saveSherpaModelPath(BuiltInBackendIds.WHISTLE, resolvedDir.absolutePath) }
        assertTrue("the single-variant collapse leaves no drift debt", driftFlag.get().isEmpty())
        coVerify(exactly = 0) { logDao.setSwitchedToSibling(any()) }
    }
}
