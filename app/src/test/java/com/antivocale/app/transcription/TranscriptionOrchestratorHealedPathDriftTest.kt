package com.antivocale.app.transcription

import io.mockk.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * TASK-1358: the healed-path drift flag's catalog-side arms and the one-shot
 * conditions. Three pins:
 *
 * - AC5 (catalog auto-resolution): the arm at loadCatalogBackend's
 *   resolution persists a different saved path whenever the user's dir
 *   vanished; the flag arms ONLY when the saved path was non-blank (a blank
 *   saved path names no user choice, so no drift), pinned both ways.
 * - AC5 (whistle twin): the same non-blank condition on
 *   loadWhistleBackend's resolution.
 * The healModelDir Sibling arm's no-callback pin lives in its own Robolectric
 * class (TranscriptionOrchestratorFastPassDriftArmTest): the fast-arm probe
 * needs a real context.
 *
 * The requests are text on purpose: the pin is the FLAG STATE, not the
 * delivered text, and the text request's post-load failure (a sherpa engine
 * does not generate text) proves the load itself ran to completion.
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

    @Test
    fun `catalog auto-resolution over a non-blank dead saved path arms the flag`() = runTest {
        val context = createMockContext("av-1358-")
        val smallDir = stageCatalogVariantDir(context, BuiltInBackendIds.WHISPER, "small")
        delegateSetActiveBackendToRealBackend(healthyDir = smallDir)
        every { preferencesManager.transcriptionBackend } returns flowOf(BuiltInBackendIds.WHISPER)
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.WHISPER) } returns
            flowOf("/models/av-1358-vanished-whisper")

        runTextRequest(context, this, "dead-saved")

        assertTrue("a non-blank saved path that resolved elsewhere is drift",
            driftFlag.get().contains(BuiltInBackendIds.WHISPER))
        coVerify(exactly = 1) { preferencesManager.saveSherpaModelPath(BuiltInBackendIds.WHISPER, smallDir.absolutePath) }
    }

    /** TASK-1381's boundary, pinned: a same-request arm never stamps its own row (the pre-load snapshot). */
    @Test
    fun `a transcription lane auto-resolution neither arms nor stamps`() = runTest {
        val context = createMockContext("av-1358-")
        val smallDir = stageCatalogVariantDir(context, BuiltInBackendIds.WHISPER, "small")
        delegateSetActiveBackendToRealBackend(healthyDir = smallDir)
        val whisper = mockk<TranscriptionBackend>(relaxed = true) {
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
            flowOf("/models/av-1358-vanished-whisper")

        val result = orchestrator.processRequest(
            taskId = "lane-heal", requestType = "audio",
            filePath = "/path/to/audio.wav",
            overrides = RequestOverrides(source = null, sourcePackage = null),
            queuePosition = 1, queueTotal = 1,
            context = context, cacheDir = File("/cache"),
            listener = listener, coroutineScope = this)

        assertTrue("the request failed: ${result.exceptionOrNull()}", result.isSuccess)
        coVerify(exactly = 1) { preferencesManager.saveSherpaModelPath(BuiltInBackendIds.WHISPER, smallDir.absolutePath) }
        // The arm is lane-independent (AC5's letter)...
        assertTrue("the auto-resolution arm is lane-independent", driftFlag.get().contains(BuiltInBackendIds.WHISPER))
        // ...but the CURRENT row goes unmarked (the pre-load snapshot keeps
        // the adjacent defect, TASK-1381, open): the flag spends on the NEXT
        // transcription of this entry.
        coVerify(exactly = 0) { logDao.setSwitchedToSibling(any()) }
    }

    @Test
    fun `whistle auto-resolution arms only over a non-blank saved path`() = runTest {
        val context = createMockContext("av-1358-")
        val resolvedDir = stageCatalogVariantDir(context, BuiltInBackendIds.WHISTLE, "v1")
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } coAnswers { Result.success(Unit) }

        // Blank saved path: no user choice, no arm.
        every { preferencesManager.transcriptionBackend } returns flowOf(BuiltInBackendIds.WHISTLE)
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.WHISTLE) } returns flowOf("")
        runTextRequest(context, this, "whistle-blank")
        assertTrue(driftFlag.get().isEmpty())

        // Non-blank dead saved path: the resolution moved the user's choice: drift.
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.WHISTLE) } returns
            flowOf("/models/av-1358-vanished-whistle")
        runTextRequest(context, this, "whistle-dead")
        assertTrue("the whistle twin must arm over a non-blank saved path",
            driftFlag.get().contains(BuiltInBackendIds.WHISTLE))
        // The resolved dir is the downloader slot the staging created.
        assertEquals(resolvedDir.absolutePath, File(context.filesDir, "whistle/whistle-v1").absolutePath)
        assertFalse(driftFlag.get().contains(LlmTranscriptionBackend.BACKEND_ID))
    }
}
