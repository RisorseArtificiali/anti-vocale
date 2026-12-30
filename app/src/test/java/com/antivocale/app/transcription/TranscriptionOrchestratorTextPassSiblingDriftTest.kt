package com.antivocale.app.transcription

import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.data.local.LogEntity
import io.mockk.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import android.content.Context
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * TASK-1358: the text-pass sibling drift, end to end. Request 1 drives the
 * punctuation pass (the no-callback refinement lane, the same shape as the
 * summary pass) while the user's Gemma bundle is corrupt and a healthy
 * sibling variant sits beside it: the load's heal deletes the corrupt dir,
 * SAVES the sibling bundle as the generic model path (the user's variant
 * choice is overwritten, no row involved), and ARMS the one-shot drift flag
 * for the llm entry. Request 2 is the first transcription of the flagged
 * entry: its row is stamped switchedToSibling and the flag is consumed.
 * Request 3 proves the one-shot semantics: the second transcription of the
 * same (still sibling-serving) entry is NOT stamped, exactly what a
 * transcription-lane heal does for the rows after the one it switched on.
 *
 * Harness conventions follow TranscriptionOrchestratorCohereLlmHealDeferralTest
 * (the load gate is the mocked setActiveBackend verdict; no LiteRT engine on
 * the JVM) and TranscriptionOrchestratorPunctuationPassTest (the gigaam
 * whole-file fixture that reaches applyPunctuationPass's no-callback load).
 */
class TranscriptionOrchestratorTextPassSiblingDriftTest : TranscriptionOrchestratorTestBase() {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var gigaamBackend: TranscriptionBackend
    private lateinit var llmBackend: TranscriptionBackend

    /** The generic Gemma path preference, round-tripped through the mock so later requests genuinely read what an earlier heal persisted. */
    private val llmSavedPath = AtomicReference("")

    /** The drift flag, round-tripped the same way (the base helper). */
    private lateinit var driftFlag: AtomicReference<Set<String>>

    private val rawUnpunctuated = "привет как дела сегодня мы обсудим новый проект"
    private val punctuatedByGemma = "Привет, как дела? Сегодня мы обсудим новый проект."
    private val refinedBySibling = "transcript produced by the sibling variant"

    override fun baseSetUp() {
        super.baseSetUp()
        every { preferencesManager.inferenceProvider } returns flowOf("auto")
        every { preferencesManager.transcriptionLanguage } returns flowOf("auto")
    }

    @Before
    fun setUpRequestShape() {
        gigaamBackend = mockk(relaxed = true) {
            every { id } returns "gigaam"
            every { isReady() } returns true
            every { isAudioSupported() } returns true
            every { supportsAudio } returns true
            every { maxChunkDurationSeconds } returns null
            every { displayName } returns "GigaAM v3"
        }
        llmBackend = mockk(relaxed = true) {
            every { id } returns LlmTranscriptionBackend.BACKEND_ID
            every { isReady() } returns true
            every { isAudioSupported() } returns true
            every { supportsAudio } returns true
            every { maxChunkDurationSeconds } returns null
            every { displayName } returns "Gemma 4 E2B"
        }
        stubDefaultWhisperPreferences()
        setUpGigaamWholeFileFixture(gigaamBackend)
        every { preferencesManager.transcriptionBackend } returns flowOf("gigaam")
        every { preferencesManager.vadEnabled } returns flowOf(false)
        every { preferencesManager.sherpaModelPath("gigaam") } returns flowOf("/models/gigaam")
        every { preferencesManager.refinementEnabled } returns flowOf(false)
        every { preferencesManager.punctuationMode } returns flowOf("always")
        every { preferencesManager.punctuationPrompt } returns flowOf("")
        driftFlag = stubHealedPathDriftRoundTrip()
        every { preferencesManager.modelPath } answers { flowOf(llmSavedPath.get()) }
        coEvery { preferencesManager.saveModelPath(any()) } coAnswers { llmSavedPath.set(firstArg()) }
        coEvery { logDao.getByTaskId(any()) } coAnswers {
            LogEntity(id = firstArg(), timestamp = 1L, taskId = firstArg(),
                type = "AUDIO", status = "PROCESSING", prompt = "", result = "")
        }
    }

    /** The catalog's two llm variants: corrupt e2b saved, healthy e4b sibling in the same storage root. */
    private fun stageLlmVariants(context: Context): Pair<String, String> {
        val entry = BundledCatalog.byId(LlmTranscriptionBackend.BACKEND_ID)!!
        fun bundle(variantName: String, corrupt: Boolean) = File(
            stageCatalogVariantDir(context, LlmTranscriptionBackend.BACKEND_ID, variantName, corrupt),
            entry.variant(variantName)!!.files.first().name)
        return bundle("gemma-4-e2b", corrupt = true).absolutePath to
            bundle("gemma-4-e4b", corrupt = false).absolutePath
    }

    /** The load gate: the corrupt bundle fails with the typed verdict, the sibling loads; the swap flips getActiveBackend. */
    private fun stubLlmLoadHeal(corruptPath: String, siblingPath: String) {
        val swapped = AtomicBoolean(false)
        every { backendManager.getActiveBackend() } answers {
            if (swapped.get()) llmBackend else gigaamBackend
        }
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } coAnswers {
            when ((thirdArg<BackendConfig>() as? BackendConfig.LiteRTConfig)?.modelPath) {
                corruptPath -> Result.failure(TranscriptionException.CorruptModelFiles("corrupt bundle (test)"))
                siblingPath -> { swapped.set(true); Result.success(Unit) }
                else -> Result.success(Unit)
            }
        }
        every { llmBackend.getModelPath() } returns siblingPath
    }

    private suspend fun runAudioRequest(
        context: Context,
        scope: CoroutineScope,
        taskId: String,
        audioFile: File,
    ): Result<String> = orchestrator.processRequest(
        taskId = taskId, requestType = "audio",
        filePath = audioFile.absolutePath,
        overrides = RequestOverrides(source = null, sourcePackage = null),
        queuePosition = 1, queueTotal = 1,
        context = context, cacheDir = temporaryFolder.root,
        listener = listener, coroutineScope = scope)

    @Test
    fun `a text pass heal arms the flag and the first transcription of the entry stamps its row and consumes it`() = runTest {
        val context = createMockContext("av-1358-")
        val (corruptPath, siblingPath) = stageLlmVariants(context)
        llmSavedPath.set(corruptPath)
        stubLlmLoadHeal(corruptPath, siblingPath)

        // Request 1: gigaam decodes; the punctuation pass loads the LLM, its heal persists the sibling and arms the flag.
        stubWholeFileDecode(gigaamBackend, rawUnpunctuated)
        val request1 = runAudioRequest(context, this, "task-1", temporaryFolder.newFile("audio1.ogg"))
        assertTrue("request 1 failed: ${request1.exceptionOrNull()}", request1.isSuccess)
        assertEquals("the text-pass heal must persist the sibling bundle as the saved Gemma path",
            siblingPath, llmSavedPath.get())
        assertTrue("the no-callback heal must arm the drift flag for the llm entry",
            driftFlag.get().contains(LlmTranscriptionBackend.BACKEND_ID))

        // Request 2: the user selects the LLM backend; the drifted saved path serves, the row is stamped, the flag is consumed.
        every { preferencesManager.transcriptionBackend } returns flowOf(LlmTranscriptionBackend.BACKEND_ID)
        stubWholeFileDecode(llmBackend, refinedBySibling)
        val request2 = runAudioRequest(context, this, "task-2", temporaryFolder.newFile("audio2.ogg"))
        assertTrue("request 2 failed: ${request2.exceptionOrNull()}", request2.isSuccess)
        assertEquals("the first transcription of the flagged entry must be served by the drifted sibling engine",
            refinedBySibling, request2.getOrNull())
        coVerify(exactly = 1) { logDao.setSwitchedToSibling("task-2") }
        assertTrue("the stamp consumes the flag", driftFlag.get().isEmpty())
        // The load found no mismatch: request 2 issued no additional LLM load (both calls are request 1's corrupt + sibling).
        coVerify(exactly = 2) { backendManager.setActiveBackend(eq(LlmTranscriptionBackend.BACKEND_ID), any(), any()) }
    }

    @Test
    fun `the second transcription of the still drifted entry is not stamped`() = runTest {
        val context = createMockContext("av-1358-")
        val (corruptPath, siblingPath) = stageLlmVariants(context)
        llmSavedPath.set(corruptPath)
        stubLlmLoadHeal(corruptPath, siblingPath)

        stubWholeFileDecode(gigaamBackend, rawUnpunctuated)
        runAudioRequest(context, this, "task-1", temporaryFolder.newFile("audio1.ogg"))
        every { preferencesManager.transcriptionBackend } returns flowOf(LlmTranscriptionBackend.BACKEND_ID)
        stubWholeFileDecode(llmBackend, refinedBySibling)
        runAudioRequest(context, this, "task-2", temporaryFolder.newFile("audio2.ogg"))
        val request3 = runAudioRequest(context, this, "task-3", temporaryFolder.newFile("audio3.ogg"))

        assertTrue("request 3 failed: ${request3.exceptionOrNull()}", request3.isSuccess)
        coVerify(exactly = 1) { logDao.setSwitchedToSibling("task-2") }
        // The one-shot semantics: the sibling still serves, no further row is told.
        coVerify(exactly = 0) { logDao.setSwitchedToSibling("task-3") }
    }

    @Test
    fun `a transcription lane heal stamps through the callback and arms nothing`() = runTest {
        val context = createMockContext("av-1358-")
        val (corruptPath, siblingPath) = stageLlmVariants(context)
        llmSavedPath.set(corruptPath)
        stubLlmLoadHeal(corruptPath, siblingPath)
        // The user's chosen ASR IS the LLM: the corrupt bundle heals on the
        // accurate load, whose callback stamps the row itself.
        every { preferencesManager.transcriptionBackend } returns flowOf(LlmTranscriptionBackend.BACKEND_ID)
        stubWholeFileDecode(llmBackend, refinedBySibling)

        val request = runAudioRequest(context, this, "task-1", temporaryFolder.newFile("audio.ogg"))

        assertTrue("request failed: ${request.exceptionOrNull()}", request.isSuccess)
        coVerify(exactly = 1) { logDao.setSwitchedToSibling("task-1") }
        assertTrue("the callback lane must not arm the drift flag", driftFlag.get().isEmpty())
    }
}
