package com.antivocale.app.receiver

import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.ShareShortcutManager
import com.antivocale.app.data.ShareTargetManager
import com.antivocale.app.data.catalog.RetiredModelDirs
import com.antivocale.app.transcription.BuiltInBackendIds
import com.antivocale.app.transcription.LlmTranscriptionBackend
import com.antivocale.app.transcription.ModelActivator
import com.antivocale.app.transcription.SilentModelDemoter
import com.antivocale.app.transcription.staticRegistry
import com.antivocale.app.testing.RepoFiles
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * TASK-1223: the shared choice handlers behind the notice's Keep action, the
 * confirm activity's Delete and the SPI's retired_model_choose op. JVM-only:
 * a mocked Context over a real temp dir exercises the delete boundary and
 * the preference arms without Android.
 */
class RetiredModelCleanupTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val preferences = FakePreferencesManager()
    private val context = mockk<android.content.Context>()

    /** TASK-1378: the Free arm's llm-lane retirement collaborators. The
     *  activator is the real one over the same fake preferences (the
     *  backend reset must land where the test reads it); the share side is
     *  the relaxed mock the delete-arm tests verify calls against. */
    private val shareTargetManager = mockk<ShareTargetManager>(relaxed = true)
    private val shareShortcutManager = mockk<ShareShortcutManager>(relaxed = true)
    private val modelActivator = ModelActivator(
        preferences, SilentModelDemoter(preferences),
        ExternalModelStore(preferences), staticRegistry())

    private fun laneRetirement() = RetiredModelCleanup.LlmLaneRetirement(
        modelActivator, shareTargetManager, shareShortcutManager)

    private fun modelsDir(): File = File(tmp.getRoot(), RetiredModelDirs.MODELS_SUBDIR)
        .apply { mkdirs() }

    private fun stagedModelsDir(): File = modelsDir().also {
        File(it, "gemma-3n-e2b").apply { mkdirs() }
            .resolve("gemma-3n-E2B-it-int4.litertlm").writeBytes(ByteArray(64))
        File(it, "gemma-3n-E4B-it-int4.litertlm").writeBytes(ByteArray(32))
        // Not retired: must never be touched by a free.
        File(it, "gemma-4-e2b").apply { mkdirs() }
            .resolve("gemma-4-E2B-it.litertlm").writeBytes(ByteArray(8))
    }

    private fun artifacts(models: File) = RetiredModelDirs.scan(models)

    @Before
    fun setUp() {
        every { context.filesDir } returns tmp.getRoot()
    }

    @Test
    fun `free deletes exactly the retired artifacts and nothing else`() = runTest {
        val models = stagedModelsDir()

        val freed = RetiredModelCleanup.freeUp(context, preferences, artifacts(models).map { it.name })

        assertEquals(96L, freed)
        assertFalse(File(models, "gemma-3n-e2b").exists())
        assertFalse(File(models, "gemma-3n-E4B-it-int4.litertlm").exists())
        // The live neighbor survives: the frozen set is the whole boundary.
        assertTrue(File(models, "gemma-4-e2b/gemma-4-E2B-it.litertlm").exists())
        assertEquals(RetiredModelCleanup.CHOICE_FREE, preferences._retiredModelChoice.value)
    }

    @Test
    fun `freeUp records nothing when no target could be deleted`() = runTest {
        // The empty models dir: the frozen name resolves to an artifact
        // that no longer exists on disk.
        val models = modelsDir()

        // A frozen name whose artifact vanished between the offer and the
        // delete: freed 0, and the one-time decision must NOT record, or a
        // failed delete would strand the artifact with no notice, no card
        // and no retry surface.
        val freed = RetiredModelCleanup.freeUp(context, preferences, listOf("gemma-3n-e2b"))

        assertEquals(0L, freed)
        assertNull(preferences.retiredModelChoice.firstOrNull())
    }

    @Test
    fun `a partial delete failure leaves the offer alive`() = runTest {
        val models = stagedModelsDir()
        // The undeletable target: a read-only directory cannot lose its
        // children (POSIX unlink needs the parent's write bit), so the
        // tree cannot be fully removed however hard the pass tries.
        val survivor = File(models, "gemma-3n-e2b")
        assertTrue(survivor.setWritable(false))
        try {
            val freed = RetiredModelCleanup.freeUp(
                context, preferences, artifacts(models).map { it.name })

            // The deletable flat file went away and is accounted...
            assertEquals(32L, freed)
            assertFalse(File(models, "gemma-3n-E4B-it-int4.litertlm").exists())
            // ...but the survivor is still on disk and the decision must
            // stay unset: a recorded choice here would strand it with no
            // notice, no card and no retry surface.
            assertTrue(survivor.exists())
            assertNull(preferences.retiredModelChoice.firstOrNull())
        } finally {
            // Give TemporaryFolder's cleanup back the write bit it needs.
            survivor.setWritable(true)
        }
    }

    @Test
    fun `a partially emptied survivor counts the bytes its failed pass did remove`() = runTest {
        val models = modelsDir()
        // The partially deletable tree: the writable top-level child goes
        // away, but the read-only grandchild dir cannot lose its own
        // children (POSIX unlink needs the parent's write bit), so the
        // pass removes some children, fails on the locked one and the
        // survivor stays on disk.
        val survivor = File(models, "gemma-3n-e2b").apply { mkdirs() }
        File(survivor, "gemma-3n-E2B-it-int4.litertlm").writeBytes(ByteArray(64))
        val lockedDir = File(survivor, "locked").apply { mkdirs() }
        File(lockedDir, "weights.bin").writeBytes(ByteArray(128))
        assertTrue(lockedDir.setWritable(false))
        try {
            val freed = RetiredModelCleanup.freeUp(context, preferences, listOf("gemma-3n-e2b"))

            // TASK-1277: the boolean only says something survived, so the
            // count is the target's own before/after size: the 64 bytes
            // DID leave the disk and must be counted, the locked 128
            // must not.
            assertEquals(64L, freed)
            assertFalse(File(survivor, "gemma-3n-E2B-it-int4.litertlm").exists())
            assertTrue(File(lockedDir, "weights.bin").exists())
            assertNull(preferences.retiredModelChoice.firstOrNull())
        } finally {
            // Give TemporaryFolder's cleanup back the write bit it needs.
            lockedDir.setWritable(true)
        }
    }

    @Test
    fun `a partial delete failure still clears a path inside a deleted artifact`() = runTest {
        val models = stagedModelsDir()
        // The active path points AT the artifact this pass will delete,
        // while the sibling directory survives read-only.
        preferences._modelPath.value =
            File(models, "gemma-3n-E4B-it-int4.litertlm").absolutePath
        val survivor = File(models, "gemma-3n-e2b")
        assertTrue(survivor.setWritable(false))
        try {
            val freed = RetiredModelCleanup.freeUp(
                context, preferences, artifacts(models).map { it.name })

            assertEquals(32L, freed)
            assertTrue(survivor.exists())
            // The decision stays unset (the survivor keeps its offer)...
            assertNull(preferences.retiredModelChoice.firstOrNull())
            // ...but the active path must not outlive the artifact that
            // DID go away, or the retry pass can no longer see it.
            assertNull(preferences._modelPath.value)
        } finally {
            survivor.setWritable(true)
        }
    }

    @Test
    fun `free ignores names outside the frozen retired set`() = runTest {
        val models = stagedModelsDir()

        val freed = RetiredModelCleanup.freeUp(
            context, preferences, listOf("gemma-4-e2b", "gemma-3n-e2b"))

        assertEquals(64L, freed)
        assertFalse(File(models, "gemma-3n-e2b").exists())
        assertTrue(File(models, "gemma-4-e2b").exists())
    }

    @Test
    fun `free scrubs a refinement pin naming llm when it clears the dangling path`() = runTest {
        // TASK-1333: the Free arm retires the llm lane outright when the
        // active generic modelPath dangles, so a pin naming llm would
        // dead-end every two-pass accurate-side load; the arm mirrors the
        // delete arms and scrubs it beside the clearModelPath.
        val models = stagedModelsDir()
        preferences._modelPath.value =
            File(models, "gemma-3n-e2b/gemma-3n-E2B-it-int4.litertlm").absolutePath
        preferences._refinementModelBackendId.value = LlmTranscriptionBackend.BACKEND_ID

        RetiredModelCleanup.freeUp(context, preferences, listOf("gemma-3n-e2b"))

        assertNull(preferences._modelPath.value)
        assertEquals("", preferences._refinementModelBackendId.value)
    }

    @Test
    fun `free keeps a refinement pin naming another entry`() = runTest {
        // The scrub keys on the id: a pin naming a live entry survives the
        // dangling-path clear untouched.
        val models = stagedModelsDir()
        preferences._modelPath.value =
            File(models, "gemma-3n-e2b/gemma-3n-E2B-it-int4.litertlm").absolutePath
        preferences._refinementModelBackendId.value = BuiltInBackendIds.COHERE_TRANSCRIBE

        RetiredModelCleanup.freeUp(context, preferences, listOf("gemma-3n-e2b"))

        assertEquals(BuiltInBackendIds.COHERE_TRANSCRIBE, preferences._refinementModelBackendId.value)
    }

    @Test
    fun `free resets a modelPath that pointed inside a deleted artifact`() = runTest {
        val models = stagedModelsDir()
        preferences._modelPath.value =
            File(models, "gemma-3n-e2b/gemma-3n-E2B-it-int4.litertlm").absolutePath

        RetiredModelCleanup.freeUp(context, preferences, listOf("gemma-3n-e2b"))

        assertNull(preferences._modelPath.value)
        assertEquals(RetiredModelCleanup.CHOICE_FREE, preferences._retiredModelChoice.value)
    }

    @Test
    fun `free keeps a modelPath that points at a live model`() = runTest {
        val models = stagedModelsDir()
        val live = File(models, "gemma-4-e2b/gemma-4-E2B-it.litertlm")
        preferences._modelPath.value = live.absolutePath

        RetiredModelCleanup.freeUp(context, preferences, listOf("gemma-3n-e2b"))

        assertEquals(live.absolutePath, preferences._modelPath.value)
    }

    @Test
    fun `keep records the decision and deletes nothing`() = runTest {
        val models = stagedModelsDir()

        RetiredModelCleanup.keep(context, preferences)

        assertEquals(RetiredModelCleanup.CHOICE_KEEP, preferences._retiredModelChoice.value)
        assertTrue(File(models, "gemma-3n-e2b").exists())
        assertTrue(File(models, "gemma-3n-E4B-it-int4.litertlm").exists())
    }

    @Test
    fun `free deactivates an active llm backend selection and retires its share surface`() = runTest {
        // TASK-1378: parity with the delete arms. The freed artifacts
        // carried the ACTIVE llm model, so the path clear alone would leave
        // a selection that surfaces a load error on next launch and a share
        // alias still offered with no model behind it.
        val models = stagedModelsDir()
        preferences._modelPath.value =
            File(models, "gemma-3n-e2b/gemma-3n-E2B-it-int4.litertlm").absolutePath
        preferences._transcriptionBackend.value = LlmTranscriptionBackend.BACKEND_ID
        preferences._refinementModelBackendId.value = LlmTranscriptionBackend.BACKEND_ID

        RetiredModelCleanup.freeUp(context, preferences, listOf("gemma-3n-e2b"), laneRetirement())

        assertNull(preferences._modelPath.value)
        assertEquals(
            PreferencesManager.DEFAULT_TRANSCRIPTION_BACKEND,
            preferences._transcriptionBackend.value)
        // The TASK-1333 scrub still happened beside the clear:
        // deactivateLlm never touches the refinement pin.
        assertEquals("", preferences._refinementModelBackendId.value)
        coVerify(exactly = 1) {
            shareTargetManager.onModelDeletedNow(LlmTranscriptionBackend.BACKEND_ID)
        }
        coVerify(exactly = 1) { shareShortcutManager.refresh() }
    }

    @Test
    fun `free leaves another active backend and the share surfaces untouched when the path dangles`() = runTest {
        val models = stagedModelsDir()
        preferences._modelPath.value =
            File(models, "gemma-3n-e2b/gemma-3n-E2B-it-int4.litertlm").absolutePath
        preferences._transcriptionBackend.value = BuiltInBackendIds.COHERE_TRANSCRIBE

        RetiredModelCleanup.freeUp(context, preferences, listOf("gemma-3n-e2b"), laneRetirement())

        // Only the dangling path clears: the selection and the surfaces
        // belong to another backend and must not move.
        assertNull(preferences._modelPath.value)
        assertEquals(
            BuiltInBackendIds.COHERE_TRANSCRIBE, preferences._transcriptionBackend.value)
        coVerify(exactly = 0) { shareTargetManager.onModelDeletedNow(any()) }
        coVerify(exactly = 0) { shareShortcutManager.refresh() }
    }

    @Test
    fun `a retried free retires the llm lane once even when a reappeared artifact goes`() = runTest {
        val models = stagedModelsDir()
        preferences._modelPath.value =
            File(models, "gemma-3n-E4B-it-int4.litertlm").absolutePath
        preferences._transcriptionBackend.value = LlmTranscriptionBackend.BACKEND_ID

        RetiredModelCleanup.freeUp(
            context, preferences, listOf("gemma-3n-E4B-it-int4.litertlm"), laneRetirement())
        // The reappeared artifact (a restore or an old leftover copy
        // between the offer and the retry): the pass deletes real bytes,
        // but the lane already retired, so it must not fire twice.
        withContext(Dispatchers.IO) {
            File(models, "gemma-3n-E4B-it-int4.litertlm").writeBytes(ByteArray(32))
        }
        RetiredModelCleanup.freeUp(
            context, preferences, listOf("gemma-3n-E4B-it-int4.litertlm"), laneRetirement())

        assertEquals(
            PreferencesManager.DEFAULT_TRANSCRIPTION_BACKEND,
            preferences._transcriptionBackend.value)
        coVerify(exactly = 1) {
            shareTargetManager.onModelDeletedNow(LlmTranscriptionBackend.BACKEND_ID)
        }
        coVerify(exactly = 1) { shareShortcutManager.refresh() }
    }

    @Test
    fun `free without the lane retirement keeps the arm's pre-1378 shape`() = runTest {
        // The SPI's shared unit fakes pass no singletons: the path clear
        // and the pin scrub still run, the lane consequences do not.
        val models = stagedModelsDir()
        preferences._modelPath.value =
            File(models, "gemma-3n-e2b/gemma-3n-E2B-it-int4.litertlm").absolutePath
        preferences._transcriptionBackend.value = LlmTranscriptionBackend.BACKEND_ID

        RetiredModelCleanup.freeUp(context, preferences, listOf("gemma-3n-e2b"))

        assertNull(preferences._modelPath.value)
        assertEquals(
            LlmTranscriptionBackend.BACKEND_ID, preferences._transcriptionBackend.value)
        coVerify(exactly = 0) { shareTargetManager.onModelDeletedNow(any()) }
        coVerify(exactly = 0) { shareShortcutManager.refresh() }
    }

    @Test
    fun `free retires the llm lane when a blank path already left the selection dangling`() = runTest {
        // Review F1 on TASK-1378: a pre-1378 partial free (or the heal
        // lane) can clear the path WITHOUT resetting the backend, so llm
        // stays selected with no model recorded. This pass deletes the
        // artifacts: the retirement must still close the selection, or the
        // recorded decision would strand it with no retry surface left.
        val models = stagedModelsDir()
        preferences._transcriptionBackend.value = LlmTranscriptionBackend.BACKEND_ID

        RetiredModelCleanup.freeUp(context, preferences, listOf("gemma-3n-e2b"), laneRetirement())

        assertEquals(
            PreferencesManager.DEFAULT_TRANSCRIPTION_BACKEND,
            preferences._transcriptionBackend.value)
        coVerify(exactly = 1) {
            shareTargetManager.onModelDeletedNow(LlmTranscriptionBackend.BACKEND_ID)
        }
        coVerify(exactly = 1) { shareShortcutManager.refresh() }
    }

    @Test
    fun `every production free call site passes the llm-lane retirement`() = runTest {
        // Review F4 on TASK-1378: the holder parameter defaults to null
        // (the SPI's shared unit fakes have no singletons), so a future
        // production caller that forgets it would silently ship the
        // pre-1378 shape; this pin fails when a call site appears outside
        // the two wired files (the BackendRegistryTest manifest-pin
        // pattern: update it consciously, seeing the requirement).
        val (callers, activity, spi) = withContext(Dispatchers.IO) {
            Triple(
                listOf(
                    RepoFiles.resolve("src/main/java"),
                    RepoFiles.resolve("src/debug/java"))
                    .flatMap { root ->
                        root.walkTopDown()
                            .filter { it.isFile && it.extension == "kt" }
                            .filter { it.readText().contains("RetiredModelCleanup.free") }
                            .map { it.name }
                    }
                    .toSet(),
                RepoFiles.readText(
                    "src/main/java/com/antivocale/app/receiver/RetiredModelConfirmActivity.kt"),
                RepoFiles.readText(
                    "src/main/java/com/antivocale/app/testing/TestSpiOps.kt"))
        }
        assertEquals(
            setOf("RetiredModelConfirmActivity.kt", "TestSpiOps.kt"), callers)
        assertTrue(activity.contains("LlmLaneRetirement("))
        assertTrue(spi.contains("context, preferences, llmLaneRetirement)"))
    }
}
