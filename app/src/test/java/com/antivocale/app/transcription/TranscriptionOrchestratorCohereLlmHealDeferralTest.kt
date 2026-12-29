package com.antivocale.app.transcription

import android.content.Context
import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.data.download.UpdateDirNames
import io.mockk.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * TASK-1355 (AC#2): the DEDICATED Cohere and LLM heal-guard tests. The
 * update-twin deferral shipped inside the TASK-1351 heal skeletons of
 * loadCohereBackend and loadLlmBackend (the same updateTwinOwns /
 * updateTwinDeferralError helpers the sherpa arm's
 * TranscriptionOrchestratorMissingModelTest pins), but no test drove
 * those two lanes directly. Each test stages the exact disk shape a kill
 * during an update of the lane's variant leaves (the variant dir with a
 * staging twin beside it), drives one text request, and asserts the
 * deferral's generic error plus that NOTHING was deleted: the dir and
 * the twin survive untouched for the startup recovery to settle.
 *
 * The corrupt verdict is the only shape that reaches these lanes' heal
 * arms (a dir resolving no bundle answers the honest no-model verdict
 * before it, and a missing bundle file inside a resolved dir keeps the
 * same CorruptModelFiles gate), so the load stub answers exactly that
 * typed verdict: the request aborts at the heal arm under test with no
 * LiteRT engine on the JVM, the MissingModelTest harness discipline.
 */
class TranscriptionOrchestratorCohereLlmHealDeferralTest : TranscriptionOrchestratorTestBase() {

    private val tempDirs = mutableListOf<File>()

    override fun baseSetUp() {
        super.baseSetUp()
        every { preferencesManager.inferenceProvider } returns flowOf("auto")
        every { preferencesManager.transcriptionLanguage } returns flowOf("auto")
    }

    @After
    fun tearDown() {
        tempDirs.forEach { it.deleteRecursively() }
        tempDirs.clear()
    }

    private suspend fun runTextRequest(context: Context, scope: CoroutineScope): Result<String> =
        orchestrator.processRequest(
            taskId = "heal-deferral-test",
            requestType = "text",
            filePath = null,
            overrides = RequestOverrides(prompt = "hi", source = null, sourcePackage = null),
            queuePosition = 1,
            queueTotal = 1,
            context = context,
            cacheDir = File("/cache"),
            listener = listener,
            coroutineScope = scope
        )

    /** The load gate: the typed corrupt verdict that arms the heal. */
    private fun stubLoadFailsCorrupt() {
        every { preferencesManager.keepAliveTimeout } returns flowOf(5)
        every { preferencesManager.threadCount } returns flowOf(4)
        every { backendManager.hasActiveBackend() } returns false
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } returns
            Result.failure(TranscriptionException.CorruptModelFiles("corrupt bundle (test)"))
    }

    /**
     * A variant dir under its entry's real storage root carrying the
     * catalog bundle file, with the update's staging twin beside it: the
     * disk shape a kill during the variant's revision update leaves.
     */
    private fun dirWithStagingTwin(entryId: String, variantName: String, context: Context): Pair<File, File> {
        val entry = BundledCatalog.byId(entryId)!!
        val variant = entry.variant(variantName)!!
        val storageRoot = File(context.filesDir, entry.storageDir ?: entryId).apply { mkdirs() }
        tempDirs.add(storageRoot.parentFile!!)
        val dir = File(storageRoot, variant.dirName).apply { mkdirs() }
        variant.files.forEach { File(dir, it.name).writeBytes("corrupt bundle bytes".toByteArray()) }
        val staging = File(storageRoot, UpdateDirNames.stagingName(variant.dirName)).apply { mkdirs() }
        File(staging, variant.files.first().name).writeBytes("staged revision bytes".toByteArray())
        return dir to staging
    }

    @Test
    fun `the cohere heal defers while an update twin owns the corrupt dir`() = runTest {
        val context = createMockContext()
        val (dir, staging) = dirWithStagingTwin(BuiltInBackendIds.COHERE_TRANSCRIBE, "nano-it", context)
        every { preferencesManager.transcriptionBackend } returns
            flowOf(BuiltInBackendIds.COHERE_TRANSCRIBE)
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE) } returns
            flowOf(dir.absolutePath)
        stubLoadFailsCorrupt()

        val result = runTextRequest(context, this)

        val error = result.exceptionOrNull()
        assertTrue("expected the deferral's generic error, got $error",
            error is TranscriptionException.ModelLoadError &&
                error !is TranscriptionException.CorruptModelFiles)
        assertTrue("the message must say who owns the dir",
            error!!.message!!.contains("interrupted revision update"))
        assertTrue("the corrupt dir must survive the deferred heal", dir.isDirectory)
        assertTrue("the staging twin must survive the deferred heal", staging.isDirectory)
        coVerify(exactly = 0) { preferencesManager.clearSherpaModelPath(any()) }
        coVerify(exactly = 0) { preferencesManager.saveSherpaModelPath(any(), any()) }
        coVerify(exactly = 0) { preferencesManager.clearModelPath() }
    }

    @Test
    fun `the llm heal defers while an update twin owns the corrupt dir`() = runTest {
        val context = createMockContext()
        val (dir, staging) = dirWithStagingTwin(LlmTranscriptionBackend.BACKEND_ID, "gemma-4-e2b", context)
        every { preferencesManager.transcriptionBackend } returns
            flowOf(LlmTranscriptionBackend.BACKEND_ID)
        every { preferencesManager.modelPath } returns flowOf(dir.absolutePath)
        stubLoadFailsCorrupt()

        val result = runTextRequest(context, this)

        val error = result.exceptionOrNull()
        assertTrue("expected the deferral's generic error, got $error",
            error is TranscriptionException.ModelLoadError &&
                error !is TranscriptionException.CorruptModelFiles)
        assertTrue("the message must say who owns the dir",
            error!!.message!!.contains("interrupted revision update"))
        assertTrue("the corrupt dir must survive the deferred heal", dir.isDirectory)
        assertTrue("the staging twin must survive the deferred heal", staging.isDirectory)
        // The lane's delete arm never runs: neither preference is cleared.
        // (saveModelPath is NOT asserted to zero: llmLaneModelPath's own
        // TASK-1241 directory-to-bundle heal persists before the load.)
        coVerify(exactly = 0) { preferencesManager.clearModelPath() }
        coVerify(exactly = 0) { preferencesManager.clearSherpaModelPath(any()) }
    }
}
