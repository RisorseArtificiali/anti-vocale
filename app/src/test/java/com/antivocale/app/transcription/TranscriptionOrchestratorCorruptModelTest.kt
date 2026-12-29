package com.antivocale.app.transcription

import android.content.Context
import com.antivocale.app.data.catalog.BundledCatalog
import io.mockk.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * TASK-660 layers 1+2 wiring: a built-in model file corrupted ON DISK must
 * never reach the native recognizer constructor (see
 * [TranscriptionException.CorruptModelFiles] for the abort mechanism). The
 * load returns the typed verdict and the orchestrator deletes the corrupt
 * model dir so the Models tab offers a clean re-download. The negative cases
 * pin the guard: any other load failure deletes nothing.
 *
 * [TranscriptionBackendManager.setActiveBackend] is the only mocked hop and
 * delegates to a REAL [SherpaBackend.initialize], whose validation runs and
 * fails before any native construction (JVM-safe by construction).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TranscriptionOrchestratorCorruptModelTest : TranscriptionOrchestratorTestBase() {

    private val tempDirs = mutableListOf<File>()

    override fun baseSetUp() {
        super.baseSetUp()
        every { preferencesManager.inferenceProvider } returns flowOf("auto")
        every { preferencesManager.transcriptionLanguage } returns flowOf("auto")
    }

    @After
    fun tearDown() {
        // A patched seed (the cohere sibling fixture) must not leak into
        // later classes sharing this worker JVM (the catalog singleton
        // caches per process; the ModelViewModelBundleLinkTest convention).
        com.antivocale.app.data.catalog.BundledCatalog.seed(
            bundledCatalogEntriesForTest())
        tempDirs.forEach { it.deleteRecursively() }
        tempDirs.clear()
    }

    private suspend fun runTextRequest(context: Context, scope: kotlinx.coroutines.CoroutineScope): Result<String> =
        orchestrator.processRequest(
            taskId = "corrupt-model-test",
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

    @Test
    fun `corrupt encoder returns the typed verdict, names the file and deletes the dir`() = runTest {
        val dir = createCorruptTurboDir()
        stubWhisperLoad(dir)
        delegateSetActiveBackendToRealBackend()

        val result = runTextRequest(createMockContext(), this)

        val error = result.exceptionOrNull()
        assertTrue("expected CorruptModelFiles, got $error",
            error is TranscriptionException.CorruptModelFiles)
        // TASK-887: the no-sibling heal keeps the flag off (the re-download
        // copy stays honest for the entry that has nothing to switch to).
        assertFalse("no sibling: the flag must stay off",
            (error as TranscriptionException.CorruptModelFiles).switchedToSibling)
        assertTrue("the message must name the failing file",
            error!!.message!!.contains("turbo-encoder-attn.int8.onnx"))
        assertTrue("the message must say corrupted",
            error.message!!.contains("corrupted"))
        assertTrue("the message must say re-download",
            error.message!!.contains("re-download"))
        assertFalse("the corrupt model dir must be gone", dir.exists())
        coVerify { preferencesManager.clearSherpaModelPath(BuiltInBackendIds.WHISPER) }
    }

    /**
     * Review F4: the healthy-SIBLING branch of the heal. The corrupt turbo dir
     * is the SAVED variant; a healthy small variant lives in the manager's
     * storage root (where resolveActiveModelPath scans). The heal must delete
     * only turbo and RE-SAVE the sibling's path, so the next request switches
     * to the healthy model instead of wedging the entry.
     */
    @Test
    fun `heal with a healthy sibling variant re-saves the sibling path`() = runTest {
        val context = createMockContext()
        val entry = BundledCatalog.byId(BuiltInBackendIds.WHISPER)!!
        val storageRoot = File(context.filesDir, entry.storageDir ?: BuiltInBackendIds.WHISPER)
        storageRoot.mkdirs()
        tempDirs.add(storageRoot.parentFile)
        // Healthy sibling: small variant with valid-shaped files.
        val small = entry.variant("small")!!
        val smallDir = File(storageRoot, small.dirName)
        smallDir.mkdirs()
        small.files.forEach { f ->
            val file = File(smallDir, f.name)
            if (f.name.endsWith(".onnx")) {
                file.writeBytes(ByteArray(2048).also { it[0] = 0x08 })
            } else {
                file.writeText((1..100).joinToString("\n") { "tok$it $it" })
            }
        }
        // Corrupt turbo saved as the active path, in the SAME storage root so
        // the heal's delete targets the installed location.
        val turbo = entry.variant("turbo")!!
        val turboDir = File(storageRoot, turbo.dirName)
        turboDir.mkdirs()
        turbo.files.forEach { f ->
            val file = File(turboDir, f.name)
            if (f.name.endsWith(".onnx")) {
                file.writeBytes(ByteArray(2048).also { it[0] = 0x08 })
                if (f.name.contains("encoder")) file.writeBytes(ByteArray(2048))
            } else {
                file.writeText((1..100).joinToString("\n") { "tok$it $it" })
            }
        }
        stubWhisperLoad(turboDir)
        delegateSetActiveBackendToRealBackend(healthyDir = smallDir)

        val result = runTextRequest(context, this)

        // TASK-904: the heal landed on the healthy sibling and the load
        // RETRIED on it, so the request gets PAST the model gate. This
        // harness drives a TEXT request on the audio-only sherpa backend,
        // so the run still ends downstream ("does not support text
        // generation"); the contract here is that the typed heal verdict
        // is GONE: the load succeeded, the switch was transparent.
        val error = result.exceptionOrNull()
        assertTrue("expected the sibling retry to clear the model load, got $error",
            error !is TranscriptionException.CorruptModelFiles &&
                error !is TranscriptionException.MissingModelFiles)
        assertFalse("the corrupt turbo dir must be gone", turboDir.exists())
        assertTrue("the healthy sibling dir must stay", smallDir.exists())
        coVerify { preferencesManager.saveSherpaModelPath(BuiltInBackendIds.WHISPER, smallDir.absolutePath) }
        coVerify(exactly = 0) { preferencesManager.clearSherpaModelPath(any()) }
    }

    /**
     * TASK-904: the sibling retry is BOUNDED. When the sibling itself fails
     * validation, the request fails with the retry's typed verdict carrying
     * the 887 sibling flag (the copy names the switch), NO nested heal runs
     * (the corrupt sibling dir stays, saved as the active path, and gets its
     * own heal chain on the NEXT request - self-limiting, one variant per
     * request).
     */
    @Test
    fun `a corrupt sibling fails the retry with the sibling copy and no nested heal`() = runTest {
        val context = createMockContext()
        val entry = BundledCatalog.byId(BuiltInBackendIds.WHISPER)!!
        val storageRoot = File(context.filesDir, entry.storageDir ?: BuiltInBackendIds.WHISPER)
        storageRoot.mkdirs()
        tempDirs.add(storageRoot.parentFile)
        val small = entry.variant("small")!!
        val smallDir = File(storageRoot, small.dirName)
        smallDir.mkdirs()
        small.files.forEach { f ->
            val file = File(smallDir, f.name)
            if (f.name.endsWith(".onnx")) {
                // Structural pass, pin fail is not even reached: zero the
                // ONNX magic so the RETRY fails the structural gate.
                file.writeBytes(ByteArray(2048))
            } else {
                file.writeText((1..100).joinToString("\n") { "tok$it $it" })
            }
        }
        val turbo = entry.variant("turbo")!!
        val turboDir = File(storageRoot, turbo.dirName)
        turboDir.mkdirs()
        turbo.files.forEach { f ->
            val file = File(turboDir, f.name)
            if (f.name.endsWith(".onnx")) {
                file.writeBytes(ByteArray(2048).also { it[0] = 0x08 })
                if (f.name.contains("encoder")) file.writeBytes(ByteArray(2048))
            } else {
                file.writeText((1..100).joinToString("\n") { "tok$it $it" })
            }
        }
        stubWhisperLoad(turboDir)
        // The retry runs REAL validation on the sibling dir too (the
        // delegate's savedDir gate makes only the FIRST load special).
        delegateSetActiveBackendToRealBackend()

        val result = runTextRequest(context, this)

        val error = result.exceptionOrNull()
        assertTrue("expected the corrupt sibling to fail the retry typed, got $error",
            error is TranscriptionException.CorruptModelFiles)
        // Review F2: the flag rides FALSE here - the sibling just failed, so
        // the plain healed copy (re-download) is the honest remedy, not the
        // "no download needed" sibling copy.
        assertFalse("the sibling flag must NOT ride a failed retry",
            (error as TranscriptionException.CorruptModelFiles).switchedToSibling)
        assertEquals("the prefix rides once (the re-raise carries the detail)",
            1, Regex("Model load failed:").findAll(error.message!!).count())
        assertFalse("the corrupt turbo dir is gone (first heal)", turboDir.exists())
        assertTrue("NO nested heal: the corrupt sibling dir stays for the next request",
            smallDir.exists())
        coVerify { preferencesManager.saveSherpaModelPath(BuiltInBackendIds.WHISPER, smallDir.absolutePath) }
    }

    @Test
    fun `a generic ModelLoadError does not delete the dir`() = runTest {
        val dir = createCorruptTurboDir()
        stubWhisperLoad(dir)
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } returns
            Result.failure(TranscriptionException.ModelLoadError("synthetic non-corruption failure"))

        val result = runTextRequest(createMockContext(), this)

        assertTrue(result.isFailure)
        assertTrue(dir.exists())
        coVerify(exactly = 0) { preferencesManager.clearSherpaModelPath(any()) }
    }

    @Test
    fun `an OOM-class load failure does not delete the dir`() = runTest {
        val dir = createCorruptTurboDir()
        stubWhisperLoad(dir)
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } returns
            Result.failure(TranscriptionException.InsufficientMemory("avail 1MB"))

        val result = runTextRequest(createMockContext(), this)

        assertTrue(result.isFailure)
        assertTrue(dir.exists())
        coVerify(exactly = 0) { preferencesManager.clearSherpaModelPath(any()) }
    }

    /**
     * TASK-1177: the Cohere lane's heal. A corrupt bundle verdict from the
     * llm backend's pin gate deletes the corrupt VARIANT DIR; with no
     * validating sibling the corrupt verdict stands for the History row and
     * the keyed preference is cleared (the Models tab re-offers the
     * download; the share retirement rides the same no-sibling arm as the
     * sherpa heal).
     */
    @Test
    fun `cohere corrupt bundle heals dir, clears keyed pref, verdict stands`() = runTest {
        val context = createMockContext()
        val entry = BundledCatalog.byId(BuiltInBackendIds.COHERE_TRANSCRIBE)!!
        val variant = entry.variants.first()
        val corruptDir = File(context.filesDir, "${entry.storageDir}/${variant.dirName}")
            .apply { mkdirs() }
        tempDirs.add(corruptDir.parentFile!!)
        File(corruptDir, variant.files.first().name).writeBytes("corrupt bytes".toByteArray())

        every { preferencesManager.transcriptionBackend } returns
            flowOf(BuiltInBackendIds.COHERE_TRANSCRIBE)
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE) } returns
            flowOf(corruptDir.absolutePath)
        every { preferencesManager.modelPath } returns
            flowOf(File(corruptDir, variant.files.first().name).absolutePath)
        every { backendManager.hasActiveBackend() } returns false
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } returns
            Result.failure(TranscriptionException.CorruptModelFiles("corrupt bundle (test)"))

        val result = runTextRequest(context, this)

        assertTrue("expected the corrupt verdict, got: ${result.exceptionOrNull()}",
            result.exceptionOrNull() is TranscriptionException.CorruptModelFiles)
        assertFalse("the corrupt variant dir must be deleted", corruptDir.exists())
        coVerify(exactly = 1) {
            preferencesManager.clearSherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE)
        }
        // TASK-1164 slice 2: the generic slot is the GEMMA lane's and stays
        // untouched by the cohere heal (the interim's clear-it-when-the-
        // load-came-from-it branch died with the keyed-only load).
        coVerify(exactly = 0) { preferencesManager.clearModelPath() }
        coVerify(exactly = 0) { preferencesManager.saveModelPath(any()) }
    }

    /**
     * TASK-1177 review: the CROSS-LANGUAGE guard. Every Cohere variant is a
     * distinct language bundle, so a validating sibling that speaks a
     * different language must NOT take over (the silent degraded-output
     * class); the corrupt dir still heals away and the verdict stands.
     */
    @Test
    fun `cohere corrupt bundle never switches across languages`() = runTest {
        val context = createMockContext()
        val entry = BundledCatalog.byId(BuiltInBackendIds.COHERE_TRANSCRIBE)!!
        val corruptVariant = entry.variants.first { it.dirName.endsWith("nano-it") }
        val foreignSibling = entry.variants.first { it.dirName.endsWith("nano-en") }
        val storageRoot = File(context.filesDir, entry.storageDir!!).apply { mkdirs() }
        tempDirs.add(storageRoot)
        val corruptDir = File(storageRoot, corruptVariant.dirName).apply { mkdirs() }
        File(corruptDir, corruptVariant.files.first().name).writeBytes("corrupt bytes".toByteArray())
        val siblingDir = File(storageRoot, foreignSibling.dirName).apply { mkdirs() }
        File(siblingDir, foreignSibling.files.first().name).writeBytes("sibling bytes".toByteArray())

        every { preferencesManager.transcriptionBackend } returns
            flowOf(BuiltInBackendIds.COHERE_TRANSCRIBE)
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE) } returns
            flowOf(corruptDir.absolutePath)
        every { preferencesManager.modelPath } returns
            flowOf(File(corruptDir, corruptVariant.files.first().name).absolutePath)
        every { preferencesManager.inferenceProvider } returns flowOf("auto")
        every { preferencesManager.transcriptionLanguage } returns flowOf("auto")
        every { backendManager.hasActiveBackend() } returns false
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } returns
            Result.failure(TranscriptionException.CorruptModelFiles("corrupt bundle (test)"))

        val result = runTextRequest(context, this)

        assertTrue("the corrupt verdict stands (no cross-language switch)",
            result.exceptionOrNull() is TranscriptionException.CorruptModelFiles)
        assertFalse("the corrupt variant dir must be deleted", corruptDir.exists())
        assertTrue("the foreign sibling is untouched", siblingDir.exists())
        coVerify(exactly = 0) { preferencesManager.saveSherpaModelPath(any(), any()) }
        coVerify(exactly = 1) {
            preferencesManager.clearSherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE)
        }
    }

    /**
     * TASK-1177 review: the catalog GEMMA lane (entry "llm", pinned variant
     * dirs under files/models/) rides the same heal through loadLlmBackend.
     * With no sibling the corrupt dir heals away, the generic modelPath is
     * cleared, and the verdict stands.
     */
    @Test
    fun `gemma corrupt bundle heals dir, clears modelPath, verdict stands`() = runTest {
        val context = createMockContext()
        val entry = BundledCatalog.byId(LlmTranscriptionBackend.BACKEND_ID)!!
        val variant = entry.variants.first()
        val corruptDir = File(context.filesDir, "models/${variant.dirName}").apply { mkdirs() }
        tempDirs.add(corruptDir.parentFile!!)
        val bundle = File(corruptDir, variant.files.first().name).apply { writeBytes("corrupt".toByteArray()) }

        every { preferencesManager.transcriptionBackend } returns
            flowOf(LlmTranscriptionBackend.BACKEND_ID)
        every { preferencesManager.modelPath } returns flowOf(bundle.absolutePath)
        every { preferencesManager.inferenceProvider } returns flowOf("auto")
        every { preferencesManager.transcriptionLanguage } returns flowOf("auto")
        every { backendManager.hasActiveBackend() } returns false
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } returns
            Result.failure(TranscriptionException.CorruptModelFiles("corrupt bundle (test)"))

        val result = runTextRequest(context, this)

        assertTrue("expected the corrupt verdict, got: ${result.exceptionOrNull()}",
            result.exceptionOrNull() is TranscriptionException.CorruptModelFiles)
        assertFalse("the corrupt variant dir must be deleted", corruptDir.exists())
        coVerify(exactly = 1) { preferencesManager.clearModelPath() }
    }

    /**
     * TASK-1177 review: the gemma sibling arm. The llm entry's variants share
     * one language set, so a validating sibling DOES take over with exactly
     * one retry and the generic modelPath points at its bundle.
     */
    @Test
    fun `gemma corrupt bundle switches to a validating sibling`() = runTest {
        val context = createMockContext()
        val entry = BundledCatalog.byId(LlmTranscriptionBackend.BACKEND_ID)!!
        val corruptVariant = entry.variants[0]
        val siblingVariant = entry.variants[1]
        val storageRoot = File(context.filesDir, "models").apply { mkdirs() }
        tempDirs.add(storageRoot)
        val corruptDir = File(storageRoot, corruptVariant.dirName).apply { mkdirs() }
        val corruptBundle = File(corruptDir, corruptVariant.files.first().name)
            .apply { writeBytes("corrupt".toByteArray()) }
        val siblingDir = File(storageRoot, siblingVariant.dirName).apply { mkdirs() }
        File(siblingDir, siblingVariant.files.first().name).writeBytes("sibling".toByteArray())

        every { preferencesManager.transcriptionBackend } returns
            flowOf(LlmTranscriptionBackend.BACKEND_ID)
        every { preferencesManager.modelPath } returns flowOf(corruptBundle.absolutePath)
        every { preferencesManager.inferenceProvider } returns flowOf("auto")
        every { preferencesManager.transcriptionLanguage } returns flowOf("auto")
        every { preferencesManager.threadCount } returns flowOf(4)
        every { preferencesManager.keepAliveTimeout } returns flowOf(5)
        every { backendManager.hasActiveBackend() } returns false
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } answers {
            if (calls.getAndIncrement() == 0) {
                Result.failure(TranscriptionException.CorruptModelFiles("corrupt bundle (test)"))
            } else {
                Result.success(Unit)
            }
        }

        val result = runTextRequest(context, this)

        assertTrue(result.isFailure) // downstream mock text-capability failure, out of scope
        assertEquals("exactly the corrupt attempt plus one sibling retry", 2, calls.get())
        assertFalse("the corrupt variant dir must be deleted", corruptDir.exists())
        assertTrue("the sibling dir survives", siblingDir.exists())
        coVerify(exactly = 1) {
            preferencesManager.saveModelPath(
                File(siblingDir, siblingVariant.files.first().name).absolutePath)
        }
        // TASK-1339 AC#3b: the takeover produced the text, so the row must
        // say the chosen variant was not the one used (the sherpa arm has
        // stamped through onSiblingSwitch since TASK-909).
        coVerify(exactly = 1) { logDao.setSwitchedToSibling("corrupt-model-test") }
    }

    /**
     * TASK-1339 AC#3a: the COHERE sibling arm stamps the History row too.
     * The arm is the named gap of TASK-1164 slice 2 (the KDoc said so
     * verbatim): the takeover fires, the saved path moves, and the row
     * still stayed silent.
     *
     * The guard runs FOR REAL: today every Cohere variant declares exactly
     * one language and the sets are pairwise disjoint (the dormant branch
     * CohereVariantLanguages keeps on record), so the fixture seeds a
     * patched catalog where nano-en shares "it" with nano-it and restores
     * the real entries in the teardown (the ModelViewModelBundleLinkTest
     * convention; the catalog singleton caches per process). Everything
     * else in the arm is production.
     */
    @Test
    fun `cohere validating sibling stamps the History row note`() = runTest {
        val context = createMockContext()
        val entry = BundledCatalog.byId(BuiltInBackendIds.COHERE_TRANSCRIBE)!!
        val corruptVariant = entry.variants.first { it.dirName.endsWith("nano-it") }
        val siblingVariant = entry.variants.first { it.dirName.endsWith("nano-en") }
        val patchedSibling = siblingVariant.copy(languages = listOf("en", "it"))
        com.antivocale.app.data.catalog.BundledCatalog.seed(
            bundledCatalogEntriesForTest().map { seeded ->
                if (seeded.id != BuiltInBackendIds.COHERE_TRANSCRIBE) seeded
                else seeded.copy(variants = seeded.variants.map { v ->
                    if (v.dirName != patchedSibling.dirName) v else patchedSibling
                })
            })
        val storageRoot = File(context.filesDir, entry.storageDir!!).apply { mkdirs() }
        tempDirs.add(storageRoot)
        val corruptDir = File(storageRoot, corruptVariant.dirName).apply { mkdirs() }
        File(corruptDir, corruptVariant.files.first().name).writeBytes("corrupt bytes".toByteArray())
        val siblingDir = File(storageRoot, siblingVariant.dirName).apply { mkdirs() }
        File(siblingDir, siblingVariant.files.first().name).writeBytes("sibling bytes".toByteArray())

        every { preferencesManager.transcriptionBackend } returns
            flowOf(BuiltInBackendIds.COHERE_TRANSCRIBE)
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE) } returns
            flowOf(corruptDir.absolutePath)
        every { preferencesManager.modelPath } returns
            flowOf(File(corruptDir, corruptVariant.files.first().name).absolutePath)
        // The successful sibling retry reads the residency follow-ups the
        // failure arm never reaches (the gemma sibling test's stub set).
        every { preferencesManager.threadCount } returns flowOf(4)
        every { preferencesManager.keepAliveTimeout } returns flowOf(5)
        every { backendManager.hasActiveBackend() } returns false
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } answers {
            if (calls.getAndIncrement() == 0) {
                Result.failure(TranscriptionException.CorruptModelFiles("corrupt bundle (test)"))
            } else {
                Result.success(Unit)
            }
        }

        val result = runTextRequest(context, this)

        assertTrue("got ${result.exceptionOrNull()}", result.isFailure) // downstream mock text-capability failure, out of scope
        assertEquals("exactly the corrupt attempt plus one sibling retry", 2, calls.get())
        assertFalse("the corrupt variant dir must be deleted", corruptDir.exists())
        assertTrue("the sibling dir survives", siblingDir.exists())
        coVerify(exactly = 1) {
            preferencesManager.saveSherpaModelPath(
                BuiltInBackendIds.COHERE_TRANSCRIBE, siblingDir.absolutePath)
        }
        // The takeover produced the text: the row must say the chosen
        // variant was not the one used.
        coVerify(exactly = 1) { logDao.setSwitchedToSibling("corrupt-model-test") }
    }
}
