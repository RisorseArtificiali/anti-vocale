package com.antivocale.app.transcription

import com.antivocale.app.data.catalog.BundledCatalog
import io.mockk.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The wiring of the transcription-language mapping through
 * [TranscriptionOrchestrator.loadCatalogBackend] against the REAL bundled
 * catalog (seeded by the test base): the sentinels keep model-side detection
 * (TASK-457 removed the app-locale pinning the "system" default used to
 * carry), pinned codes pass through, and single-language forcing in
 * SherpaBackend still wins. The pure mapping matrix lives in
 * [TranscriptionLanguagePolicyTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TranscriptionOrchestratorLanguageTest : TranscriptionOrchestratorTestBase() {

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

    /**
     * Creates a model dir whose NAME is the catalog variant dir-name (how the
     * orchestrator and SherpaBackend detect the installed variant) carrying the
     * variant's catalog files (.onnx non-empty: the completeness check rejects
     * zero-length files).
     */
    private fun createVariantDir(variantName: String): File {
        val entry = BundledCatalog.byId(BuiltInBackendIds.WHISPER)!!
        val variant = entry.variant(variantName)!!
        val parent = File(System.getProperty("java.io.tmpdir"), "whisper-lang-${System.nanoTime()}")
        parent.mkdirs()
        tempDirs.add(parent)
        val variantDir = File(parent, variant.dirName)
        variantDir.mkdirs()
        variant.files.forEach { f -> File(variantDir, f.name).writeBytes(byteArrayOf(1)) }
        return variantDir
    }

    private fun assertLoadedLanguage(
        dir: File,
        preference: String,
        expected: String,
        /** TASK-546 AC3: the per-request override the request carries (null = none). */
        override: String? = null,
    ) = runTest {
        every { preferencesManager.transcriptionBackend } returns flowOf(BuiltInBackendIds.WHISPER)
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.WHISPER) } returns flowOf(dir.absolutePath)
        every { preferencesManager.threadCount } returns flowOf(4)
        every { preferencesManager.transcriptionLanguage } returns flowOf(preference)
        every { preferencesManager.keepAliveTimeout } returns flowOf(5)
        every { backendManager.hasActiveBackend() } returns false
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } returns Result.success(Unit)

        orchestrator.processRequest(
            taskId = "test-language-$preference-${dir.name}",
            requestType = "text",
            filePath = null,
            overrides = RequestOverrides(
                prompt = "hi",
                source = null,
                sourcePackage = null,
                languageOverride = override,
            ),
            queuePosition = 1,
            queueTotal = 1,
            context = createMockContext(),
            cacheDir = File("/cache"),
            listener = listener,
            coroutineScope = this
        )

        coVerify {
            backendManager.setActiveBackend(
                backendId = BuiltInBackendIds.WHISPER,
                context = any(),
                config = match {
                    it is BackendConfig.SherpaOnnxConfig && it.language == expected
                }
            )
        }
    }

    @Test
    fun `untouched default keeps model-side detection on the small variant`() {
        // TASK-457: the "system" default no longer follows the app locale
        // (the silent pin translated wrong-language audio, GH #84).
        assertLoadedLanguage(
            createVariantDir("small"),
            preference = TranscriptionLanguagePolicy.PREF_SYSTEM,
            expected = "",
        )
    }

    @Test
    fun `untouched default keeps model-side detection on every whisper variant`() {
        assertLoadedLanguage(
            createVariantDir("turbo"),
            preference = TranscriptionLanguagePolicy.PREF_SYSTEM,
            expected = "",
        )
    }

    @Test
    fun `explicit auto keeps model-side detection on the small variant`() {
        assertLoadedLanguage(
            createVariantDir("small"),
            preference = TranscriptionLanguagePolicy.PREF_AUTO,
            expected = "",
        )
    }

    @Test
    fun `pinned language passes through on the small variant`() {
        assertLoadedLanguage(createVariantDir("small"), preference = "it", expected = "it")
    }

    // ---- TASK-546 AC3: the per-request language override (the chip's re-run arm) ----

    @Test
    fun `language override forces its code over the persisted preference`() {
        // The re-run rides a transient override; the persisted preference
        // ("auto" here) is never consulted for THIS request.
        assertLoadedLanguage(
            createVariantDir("small"),
            preference = TranscriptionLanguagePolicy.PREF_AUTO,
            override = "de",
            expected = "de",
        )
    }

    @Test
    fun `language override auto keeps model-side detection`() {
        // The override speaks the preference vocabulary: "auto" detects even
        // when the persisted preference pins a concrete code.
        assertLoadedLanguage(
            createVariantDir("small"),
            preference = "it",
            override = TranscriptionLanguagePolicy.PREF_AUTO,
            expected = "",
        )
    }

    /**
     * The warm-backend residency matrix. The configured language is part of
     * the recognizer's identity (offline backends bake it into the config,
     * streaming reads the configured field per stream): a DIFFERENT desired
     * language must force the reconfigure path, the SAME desired language
     * must stay warm (a batch of same-language re-runs reloads once, not per
     * row), and an override language left resident must be recovered on the
     * next ordinary request (the preference wins again).
     */
    private fun warmBackend(dir: File, residentLanguage: String): TranscriptionBackend =
        mockk<TranscriptionBackend>(relaxed = true) {
                // TASK-1409 A2: a relaxed mockk fabricates a child mock for the nullable
                // gate; the interface default (no per-file gate) must hold.
                every { fileLanguageGate } returns null
            every { id } returns BuiltInBackendIds.WHISPER
            every { isReady() } returns true
            every { getModelPath() } returns dir.absolutePath
            every { getConfiguredLanguage() } returns residentLanguage
        }

    private fun stubWarmWhisper(dir: File, residentLanguage: String) {
        every { preferencesManager.transcriptionBackend } returns flowOf(BuiltInBackendIds.WHISPER)
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.WHISPER) } returns flowOf(dir.absolutePath)
        every { preferencesManager.threadCount } returns flowOf(4)
        every { preferencesManager.transcriptionLanguage } returns flowOf(TranscriptionLanguagePolicy.PREF_AUTO)
        every { preferencesManager.keepAliveTimeout } returns flowOf(5)
        every { backendManager.hasActiveBackend() } returns true
        every { backendManager.getActiveBackend() } returns warmBackend(dir, residentLanguage)
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } returns Result.success(Unit)
    }

    @Test
    fun `language override reconfigures when the warm language differs`() = runTest {
        val dir = createVariantDir("small")
        // Warm under auto-detect (the backend stores the blank resolution as "auto").
        stubWarmWhisper(dir, residentLanguage = "auto")

        orchestrator.processRequest(
            taskId = "test-language-warm-differs",
            requestType = "text",
            filePath = null,
            overrides = RequestOverrides(
                prompt = "hi",
                source = null,
                sourcePackage = null,
                languageOverride = "de",
            ),
            queuePosition = 1,
            queueTotal = 1,
            context = createMockContext(),
            cacheDir = File("/cache"),
            listener = listener,
            coroutineScope = this
        )

        verify(atLeast = 1) { backendManager.unloadActiveBackend() }
        coVerify(atLeast = 1) {
            backendManager.setActiveBackend(
                backendId = BuiltInBackendIds.WHISPER,
                context = any(),
                config = match { it is BackendConfig.SherpaOnnxConfig && it.language == "de" }
            )
        }
    }

    @Test
    fun `language override equal to the warm language stays warm`() = runTest {
        val dir = createVariantDir("small")
        // A batch of wrong-language messages: rows 2..N re-run under the same
        // language the engine already holds. Reloading would re-map hundreds
        // of MB of weights per row for an identical configuration.
        stubWarmWhisper(dir, residentLanguage = "de")

        orchestrator.processRequest(
            taskId = "test-language-warm-equal",
            requestType = "text",
            filePath = null,
            overrides = RequestOverrides(
                prompt = "hi",
                source = null,
                sourcePackage = null,
                languageOverride = "de",
            ),
            queuePosition = 1,
            queueTotal = 1,
            context = createMockContext(),
            cacheDir = File("/cache"),
            listener = listener,
            coroutineScope = this
        )

        verify(exactly = 0) { backendManager.unloadActiveBackend() }
        coVerify(exactly = 0) { backendManager.setActiveBackend(any(), any(), any()) }
    }

    @Test
    fun `an override language left warm is recovered on the next ordinary request`() = runTest {
        val dir = createVariantDir("small")
        // After an override run the engine holds "de" while the preference
        // still says auto: the next ordinary request must reconfigure back,
        // not serve the stale override while pinning the preference.
        stubWarmWhisper(dir, residentLanguage = "de")

        orchestrator.processRequest(
            taskId = "test-language-warm-recover",
            requestType = "text",
            filePath = null,
            overrides = RequestOverrides(
                prompt = "hi",
                source = null,
                sourcePackage = null,
                languageOverride = null,
            ),
            queuePosition = 1,
            queueTotal = 1,
            context = createMockContext(),
            cacheDir = File("/cache"),
            listener = listener,
            coroutineScope = this
        )

        verify(atLeast = 1) { backendManager.unloadActiveBackend() }
        coVerify(atLeast = 1) {
            backendManager.setActiveBackend(
                backendId = BuiltInBackendIds.WHISPER,
                context = any(),
                // The auto preference resolves to blank on a passLanguage entry.
                config = match { it is BackendConfig.SherpaOnnxConfig && it.language == "" }
            )
        }
    }

    /**
     * The override must land on the ROW too: languagePin records what the
     * request actually ran under, not the persisted preference (the TASK-545
     * report-time lesson). Warm-backend audio run, mirroring the
     * single-chunk success fixture of TranscriptionOrchestratorAudioTest
     * (the streaming pipeline path: maxChunkDuration != null routes there).
     */
    @Test
    fun `language override pins the row language as what actually ran`() = runTest {
        val backend = stubWhisperBackend()
        stubDefaultWhisperPreferences()
        // The override forces the reconfigure path (see the warm test below),
        // so this run must survive a REAL catalog load: give the entry a
        // variant dir the loader can resolve.
        val variantDir = createVariantDir("small")
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.WHISPER) } returns
            flowOf(variantDir.absolutePath)
        every { preferencesManager.transcriptionLanguage } returns flowOf("it")
        // The forced reload (below) reaches the real catalog load; its
        // setActiveBackend must answer like the assertLoadedLanguage fixture.
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } returns Result.success(Unit)
        stubWholeFileDecode(backend, "Hallo Welt")
        stubSingleChunkAudioStream()

        runSingleChunkAudio("lang-override-row", languageOverride = "de", scope = this)

        // The override pins as itself; the persisted "it" never ran.
        coVerify(atLeast = 1) { logDao.updateRunTerminal(any(), match { it.languagePin == "de" }) }
    }

    // ---- TASK-1230: the row records only a pin the backend conditioned on ----

    /** The single-chunk 5s STREAM the row tests decode through (the
     * whole-file half and the decode pair come from the base's
     * [stubWholeFileDecode]). */
    private fun stubSingleChunkAudioStream() {
        every {
            audioPreprocessor.prepareAudioStream(
                inputPath = any(),
                maxChunkDurationSeconds = any(),
                context = any(),
                enableVad = any(),
                availableRamBytes = any(),
                maxHeapBytes = any())
        } returns kotlinx.coroutines.flow.flow {
            emit(com.antivocale.app.audio.AudioPreprocessor.StreamEvent.Header(
                com.antivocale.app.audio.AudioPreprocessor.StreamHeader(
                    sampleRate = 16000,
                    totalDurationSeconds = 5.0,
                    expectedChunkCount = 1
                )
            ))
            emit(com.antivocale.app.audio.AudioPreprocessor.StreamEvent.Chunk(
                com.antivocale.app.audio.AudioPreprocessor.StreamChunk(
                    samples = FloatArray(3) { it.toFloat() },
                    sampleRate = 16000,
                    chunkIndex = 0,
                    isLast = true
                )
            ))
        }
    }

    private suspend fun runSingleChunkAudio(
        taskId: String,
        languageOverride: String?,
        scope: CoroutineScope,
    ) {
        val audioFile = File(
            File(System.getProperty("java.io.tmpdir"), "$taskId-${System.nanoTime()}")
                .apply { mkdirs(); tempDirs.add(this) },
            "audio.ogg").apply { writeBytes(byteArrayOf(1)) }
        coEvery { logDao.getByTaskId(taskId) } returns
            com.antivocale.app.data.local.LogEntity(
                id = "1", timestamp = 0L, taskId = taskId,
                type = "AUDIO", status = "PROCESSING", prompt = "")

        orchestrator.processRequest(
            taskId = taskId,
            requestType = "audio",
            filePath = audioFile.absolutePath,
            overrides = RequestOverrides(
                source = null,
                sourcePackage = null,
                languageOverride = languageOverride,
            ),
            queuePosition = 1,
            queueTotal = 1,
            context = createMockContext(),
            cacheDir = File("/cache"),
            listener = listener,
            coroutineScope = scope
        )
    }

    /**
     * The bug's exact shape (TASK-1230): the preference stayed pinned from a
     * Whisper session while GigaAM ran the decode, and the row recorded the
     * pin GigaAM never read (its catalog entry carries neither language
     * flag), so the History chip misattributed. The honest row says "auto".
     */
    @Test
    fun `a non conditioning backend records auto even with the preference pinned`() = runTest {
        val backend = stubStreamingBackend(BuiltInBackendIds.GIGAAM, "GigaAM")
        stubDefaultWhisperPreferences()
        every { preferencesManager.transcriptionBackend } returns flowOf(BuiltInBackendIds.GIGAAM)
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.GIGAAM) } returns
            flowOf("/models/gigaam")
        every { preferencesManager.transcriptionLanguage } returns flowOf("it")
        // The residency reload (variant identity) runs the mocked load arm.
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } returns Result.success(Unit)
        stubWholeFileDecode(backend, "ciao")
        stubSingleChunkAudioStream()

        runSingleChunkAudio("pin-gigaam-row", languageOverride = null, scope = this)

        // GigaAM never read "it": the row must not claim it did.
        coVerify(atLeast = 1) {
            logDao.updateRunTerminal(any(), match { it.languagePin == TranscriptionLanguagePolicy.PREF_AUTO })
        }
        coVerify(exactly = 0) { logDao.updateRunTerminal(any(), match { it.languagePin == "it" }) }
    }

    /**
     * The conditioning control: the SAME pinned preference on Whisper (the
     * passLanguage entry the pin was set for) still records itself.
     */
    @Test
    fun `whisper still records the pinned preference on the row`() = runTest {
        val backend = stubWhisperBackend()
        stubDefaultWhisperPreferences()
        every { preferencesManager.transcriptionLanguage } returns flowOf("it")
        stubWholeFileDecode(backend, "ciao")
        stubSingleChunkAudioStream()
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } returns Result.success(Unit)

        runSingleChunkAudio("pin-whisper-row", languageOverride = null, scope = this)

        coVerify(atLeast = 1) { logDao.updateRunTerminal(any(), match { it.languagePin == "it" }) }
    }

    /**
     * TASK-1409 B1-fix2 (review rule 1, the chip): the row records the pin
     * AFTER the destination's reduction. A pin chosen under TinyASR (whose
     * packs cover am) and then run under Nemotron decodes AUTO: the chip
     * must say auto, not claim the Amharic conditioning the engine never
     * applied.
     */
    @Test
    fun `a pin the active engine coerces away records auto on the row`() = runTest {
        val backend = stubStreamingBackend(BuiltInBackendIds.NEMOTRON, "Nemotron")
        stubDefaultWhisperPreferences()
        every { preferencesManager.transcriptionBackend } returns flowOf(BuiltInBackendIds.NEMOTRON)
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.NEMOTRON) } returns
            flowOf("/models/nemotron")
        every { preferencesManager.transcriptionLanguage } returns flowOf("am")
        stubWholeFileDecode(backend, "ciao")
        stubSingleChunkAudioStream()
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } returns Result.success(Unit)

        runSingleChunkAudio("pin-am-nemotron-row", languageOverride = null, scope = this)

        coVerify(atLeast = 1) {
            logDao.updateRunTerminal(any(), match { it.languagePin == TranscriptionLanguagePolicy.PREF_AUTO })
        }
        coVerify(exactly = 0) { logDao.updateRunTerminal(any(), match { it.languagePin == "am" }) }
    }

    /**
     * TASK-1409 B1-fix2 (review rule 1, the chip): a pin the destination
     * REDUCES records the reduced spelling (the Bokmal phone shows the
     * code the whisper table actually runs), never the raw preference.
     */
    @Test
    fun `a reduced pin records the reduced code on the row`() = runTest {
        val backend = stubWhisperBackend()
        stubDefaultWhisperPreferences()
        every { preferencesManager.transcriptionLanguage } returns flowOf("nb")
        stubWholeFileDecode(backend, "ciao")
        stubSingleChunkAudioStream()
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } returns Result.success(Unit)

        runSingleChunkAudio("pin-nb-whisper-row", languageOverride = null, scope = this)

        coVerify(atLeast = 1) { logDao.updateRunTerminal(any(), match { it.languagePin == "no" }) }
        coVerify(exactly = 0) { logDao.updateRunTerminal(any(), match { it.languagePin == "nb" }) }
    }

    // ---- TASK-1409 B1-fix4 (review rule 3): the row records a pin only
    // when the user's pin was APPLIED; the record's own default answering
    // records auto (the "Identify speakers" re-run must not force the
    // record's language over foreign audio) ----

    /** A german-whisper-shaped external record (single declared language,
     *  explicit option): the shipped catalog's german-whisper.json shape. */
    private suspend fun stageGermanWhisperExternal(): String {
        val rec = com.antivocale.app.data.ExternalModelRecord(
            id = "gw", displayName = "German Whisper", dir = "/models/gw",
            family = com.antivocale.app.data.ModelFamily.WHISPER,
            modelType = "whisper",
            languages = listOf("de"),
            source = com.antivocale.app.data.ExternalModelSource.LOCAL,
            sourceUrl = null, files = emptyMap(), sizeBytes = 1,
            importedAt = 0,
            options = mapOf("whisper.language" to "de"))
        fakeStore.add(rec)
        return "external:gw"
    }

    private suspend fun runExternalGermanWhisperRow(
        taskId: String,
        preference: String,
        scope: CoroutineScope,
    ) {
        val backendId = stageGermanWhisperExternal()
        val backend = stubStreamingBackend(backendId, "German Whisper")
        stubDefaultWhisperPreferences()
        every { preferencesManager.transcriptionBackend } returns flowOf(backendId)
        every { preferencesManager.transcriptionLanguage } returns flowOf(preference)
        stubWholeFileDecode(backend, "Hallo Welt")
        stubSingleChunkAudioStream()
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } returns Result.success(Unit)
        runSingleChunkAudio(taskId, languageOverride = null, scope = scope)
    }

    @Test
    fun `an external record answering its own default records auto on the row`() = runTest {
        // The global pin is it; german-whisper cannot serve it and decodes
        // German through its own default. The row must say auto, not "de"
        // (the re-run would force German over Italian audio).
        runExternalGermanWhisperRow("pin-external-default-row", preference = "it", scope = this)

        coVerify(atLeast = 1) {
            logDao.updateRunTerminal(any(), match { it.languagePin == TranscriptionLanguagePolicy.PREF_AUTO })
        }
        coVerify(exactly = 0) { logDao.updateRunTerminal(any(), match { it.languagePin == "de" }) }
    }

    @Test
    fun `the auto sentinel records auto on the row like system and blank`() = runTest {
        // resolveRawPin used to map only blank and "system": the "auto"
        // spelling leaked through as a concrete pin and the fold answered
        // the record default "de" for it.
        runExternalGermanWhisperRow("pin-external-auto-row", preference = TranscriptionLanguagePolicy.PREF_AUTO, scope = this)

        coVerify(atLeast = 1) {
            logDao.updateRunTerminal(any(), match { it.languagePin == TranscriptionLanguagePolicy.PREF_AUTO })
        }
        coVerify(exactly = 0) { logDao.updateRunTerminal(any(), match { it.languagePin == "de" }) }
    }

    @Test
    fun `an applied external pin still records itself on the row`() = runTest {
        // The control: pin de over the German record decodes German THROUGH
        // the pin; the row keeps saying de (the re-run reproduces it).
        runExternalGermanWhisperRow("pin-external-applied-row", preference = "de", scope = this)

        coVerify(atLeast = 1) { logDao.updateRunTerminal(any(), match { it.languagePin == "de" }) }
    }

    /**
     * TASK-1409 B1-fix3 (review rule 3): the row's model credit keys on the
     * REQUESTED backend id, never on the resident instance's. Cohere loads
     * through the shared "llm" engine lane, so the B1-fix2 "derive the name
     * from the resident backend" credit named the GEMMA lane on every
     * successful Cohere run (and the TASK-842 duplicate guard's hash+name
     * key stopped recognizing Cohere rows).
     */
    @Test
    fun `a successful cohere load credits the cohere name not the llm lane's`() = runTest {
        // A STRING-resolving context (variantTitle reads real resources; a
        // relaxed context would answer blanks and void the assertion).
        val filesRoot = File(System.getProperty("java.io.tmpdir"), "cohere-credit-${System.nanoTime()}")
            .apply { mkdirs(); tempDirs.add(this) }
        val context = com.antivocale.app.testing.mockStrContext(filesRoot)
        val entry = BundledCatalog.byId(BuiltInBackendIds.COHERE_TRANSCRIBE)!!
        val variant = entry.variant("nano-it")!!
        val storageRoot = File(context.filesDir, entry.storageDir ?: BuiltInBackendIds.COHERE_TRANSCRIBE)
            .apply { mkdirs() }
        tempDirs.add(storageRoot)
        val dir = File(storageRoot, variant.dirName).apply { mkdirs() }
        variant.files.forEach { File(dir, it.name).writeBytes(byteArrayOf(1)) }

        every { preferencesManager.transcriptionBackend } returns
            flowOf(BuiltInBackendIds.COHERE_TRANSCRIBE)
        every { preferencesManager.sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE) } returns
            flowOf(dir.absolutePath)
        every { preferencesManager.keepAliveTimeout } returns flowOf(5)
        every { preferencesManager.threadCount } returns flowOf(4)
        every { preferencesManager.healedPathDrift } returns flowOf(emptySet<String>())
        every { backendManager.hasActiveBackend() } returns false
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } returns Result.success(Unit)
        // The resident after the cohere load is the shared llm engine: its
        // INSTANCE id is the lane's, and the credit must not follow it.
        // The residency pre-checks read the resident's path and configured
        // language, so both answer (blank = no claim, stays warm).
        every { backendManager.getActiveBackend() } returns mockk<TranscriptionBackend> {
            every { id } returns LlmTranscriptionBackend.BACKEND_ID
            every { displayName } returns "Gemma"
            every { supportsText } returns true
            every { isReady() } returns true
            every { getModelPath() } returns ""
            every { getConfiguredLanguage() } returns ""
            coEvery { generateText(any()) } returns Result.success("ok")
        }

        orchestrator.processRequest(
            taskId = "cohere-credit",
            requestType = "text",
            filePath = null,
            overrides = RequestOverrides(prompt = "hi", source = null, sourcePackage = null),
            queuePosition = 1,
            queueTotal = 1,
            context = context,
            cacheDir = File("/cache"),
            listener = listener,
            coroutineScope = this
        )

        val names = mutableListOf<String>()
        coVerify(atLeast = 1) { logDao.setModelName(eq("cohere-credit"), capture(names)) }
        val cohereTitle = context.variantTitle(
            com.antivocale.app.transcription.CatalogVariantUi.of(
                BuiltInBackendIds.COHERE_TRANSCRIBE, "nano-it"))
        assertTrue("the credit names the Cohere variant (names=$names)",
            names.last().contains(cohereTitle))
        assertTrue("never the llm lane's Gemma name (names=$names)",
            names.none { it.contains("Gemma") })
    }

    /**
     * Matrix 4: forcedLanguage (SherpaBackend, untouched) wins over anything
     * the policy resolves for the single-language Distil-IT variant.
     */
    @Test
    fun `single-language distil variant forces italian regardless of the resolved language`() {
        val entry = BundledCatalog.byId(BuiltInBackendIds.WHISPER)!!
        val distil = entry.variant("distil-large-v3-it")!!
        val backend = SherpaBackend(BuiltInBackendIds.WHISPER, io.mockk.mockk(relaxed = true))
        // Whatever the orchestrator resolved ("" on the system default, a code
        // when pinned): the distil load always forces "it".
        assertEquals("it", backend.forcedLanguage(entry, distil, ""))
        assertEquals("it", backend.forcedLanguage(entry, distil, "de"))
        assertEquals("it", backend.forcedLanguage(entry, distil, "it"))
    }
}
