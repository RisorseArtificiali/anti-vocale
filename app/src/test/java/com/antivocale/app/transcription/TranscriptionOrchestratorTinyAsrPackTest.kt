package com.antivocale.app.transcription

import android.content.Context
import com.antivocale.app.audio.AudioPreprocessor
import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.testing.mockStrContext
import io.mockk.coEvery
import io.mockk.every
import io.mockk.slot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * TASK-1409 B1: pack selection with more than one TinyASR pack installed,
 * and the typed download offer for a language only a NON-installed pack
 * covers. The declared rule (TASK-1422): among the INSTALLED variants
 * covering the language, the pack the user SELECTED (the saved path) wins
 * when it is valid and not set aside; otherwise the FIRST in catalog
 * order answers (en sits in several packs, fa in two). A concrete pin
 * drives the load-time resolution; auto resolves per file through the
 * gate, and a switch between files rides the existing load path (hashes
 * verified, one load per switch).
 */
class TranscriptionOrchestratorTinyAsrPackTest : TranscriptionOrchestratorTestBase() {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var filesDir: File
    private val loadedDirs = mutableListOf<String>()

    private lateinit var tinyasrSavedPath: kotlinx.coroutines.flow.MutableStateFlow<String>

    /** The config LANGUAGE of every load, beside [loadedDirs]' dirs. */
    private val loadedLanguages = mutableListOf<String>()

    /** The resident's dir, starting stale (the load gate's driver). */
    private val lastLoadedDir = java.util.concurrent.atomic.AtomicReference<String?>("/models/tinyasr-stale-resident")

    /** The resident's configured LANGUAGE, following the load exactly like
     *  the real backend's languageIdentity (blank config -> "auto"): the
     *  residency comparison's resident side. */
    private val lastLoadedLanguage = java.util.concurrent.atomic.AtomicReference("auto")

    private val gate: RecordingGate = RecordingGate()
    private lateinit var backend: TranscriptionBackend

    /** Unpacked-name dir for one pack variant, valid to the manager. The
     *  names derive from the catalog (a file rename cannot silently
     *  invalidate the staging); the .onnx carries the protobuf first byte
     *  the structural validator accepts (the shared fixture convention). */
    private fun installPack(pack: String) {
        stageTinyasrPack(filesDir, pack)
    }

    override fun baseSetUp() {
        super.baseSetUp()
        filesDir = temporaryFolder.newFolder("files")
        context = mockStrContext(filesDir)
        // The quarantine store rides real prefs writes (TASK-1422's
        // set-aside pin): the relaxed context mock would swallow them.
        stubContextPrefs(context)
        every { preferencesManager.transcriptionBackend } returns flowOf("tinyasr")
        every { preferencesManager.threadCount } returns flowOf(4)
        every { preferencesManager.keepAliveTimeout } returns flowOf(5)
        tinyasrSavedPath = stubTinyAsrSavedPathStore()
        every { preferencesManager.vadEnabled } returns flowOf(true)
        every { preferencesManager.inferenceProvider } returns flowOf("auto")
        every { preferencesManager.defaultPrompt } returns flowOf("")
        every { preferencesManager.progressiveTranscription } returns flowOf(true)
        orchestrator.emptyChunkRecoveryEnabled = false
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } answers {
            val cfg = thirdArg<BackendConfig>()
            (cfg as? BackendConfig.TinyAsrConfig)?.let {
                loadedDirs += File(File(it.asrPath).parent).name
                loadedLanguages += it.language
                lastLoadedDir.set(File(File(it.asrPath).parent).absolutePath)
                lastLoadedLanguage.set(it.language.ifBlank { "auto" }) }
            Result.success(Unit)
        }
        // stubStreamingBackend itself re-stubs the manager WARM on its
        // resident (hasActiveBackend=true, getActiveBackend=the stub), so
        // the cold-state dance would be overwritten. The warm resident is
        // what the tests need for the decode; the load dispatch is entered
        // by making the resident's path MISMATCH the saved one (the
        // variantChanged residency rule), the same way a stale warm
        // variant triggers a reload in production.
        backend = stubStreamingBackend("tinyasr", "TinyASR")
        // The resident's model path follows the load (the in-memory
        // authority the switch site's row naming reads), and so does its
        // configured language (the residency comparison's resident side).
        every { backend.getModelPath() } answers { lastLoadedDir.get() }
        every { backend.getConfiguredLanguage() } answers { lastLoadedLanguage.get() }
        every { backend.fileLanguageGate } returns gate
        // The multi-group progressive arm drives the per-file decision and
        // the pack switch; the fixtures mirror the A2 gate test.
        every { audioPreprocessor.getAudioDuration(any()) } returns 90.0
        coEvery { transcriptionCalibrator.getEstimate(any(), any()) } returns null
        stubPreprocessing(
            chunks = listOf(FloatArray(1000) { 1f }, FloatArray(1000) { 2f }),
            totalDurationSeconds = 90.0,
            isVadSegmented = true,
        )
        // The per-call policy stub: a fabricated blank success from a
        // relaxed mock would read as a blank decode, not a transcript.
        backend.stubContentKeyedDecodes { _, _ ->
            Result.success(TranscriptionResult(text = "ciao", detectedLanguage = "it"))
        }
    }

    private suspend fun CoroutineScope.runAudio(languageOverride: String? = null): Result<String> {
        val audioFile = File(temporaryFolder.root, "audio.wav")
        audioFile.writeBytes(byteArrayOf(1, 2, 3, 4))
        return orchestrator.processRequest(
            taskId = "test-pack",
            requestType = "audio",
            filePath = audioFile.absolutePath,
            overrides = RequestOverrides(source = null, sourcePackage = null, languageOverride = languageOverride),
            queuePosition = 1,
            queueTotal = 1,
            context = context,
            cacheDir = temporaryFolder.root,
            listener = listener,
            coroutineScope = this,
        )
    }

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // ---- Load-time resolution: a pin picks the covering installed pack ----

    @Test
    fun `pin - the covering installed pack is loaded, not the first valid one`() = runTest {
        // Both packs installed; en-es-it-pt is FIRST in catalog order but
        // covers no de. The rule must pick fr-de.
        installPack("en-es-it-pt")
        installPack("fr-de")
        every { preferencesManager.transcriptionLanguage } returns flowOf("de")

        val s = scope()
        try {
            val result = s.runAudio()
            assertTrue("run failed dirs=$loadedDirs err=${result.exceptionOrNull()}", result.isSuccess)
            assertEquals("the covering installed pack loaded (dirs=$loadedDirs)",
                "tinyasr-fr-de", loadedDirs.lastOrNull())
        } finally {
            s.cancel()
        }
    }

    // ---- TASK-1422: the user's selected pack wins among the covering ones ----

    @Test
    fun `pin - the selected pack wins over catalog order when both cover the language`() = runTest {
        // The saved slot is the user's explicit pack choice. Measured reason
        // (TASK-1410, 20 English FLEURS clips in the app): en-ru-uk 7.7 WER
        // against en-es-it-pt 10.8, so routing the pin to catalog order
        // ignores a choice that changes the result.
        installPack("en-es-it-pt")
        installPack("en-ru-uk")
        val ruDir = File(filesDir, "tinyasr/tinyasr-en-ru-uk").absolutePath
        tinyasrSavedPath.value = ruDir
        every { preferencesManager.transcriptionLanguage } returns flowOf("en")

        val s = scope()
        try {
            val result = s.runAudio()
            assertTrue("run failed dirs=$loadedDirs err=${result.exceptionOrNull()}",
                result.isSuccess)
            assertEquals("the user's selected pack loaded, alone (dirs=$loadedDirs)",
                listOf("tinyasr-en-ru-uk"), loadedDirs)
            assertEquals("the selected pack stays the saved slot",
                ruDir, tinyasrSavedPath.value)
        } finally {
            s.cancel()
        }
    }

    @Test
    fun `pin - a set-aside selected pack falls back to catalog order`() = runTest {
        installPack("en-es-it-pt")
        val ruDir = File(filesDir, "tinyasr/tinyasr-en-ru-uk")
        installPack("en-ru-uk")
        TinyAsrPackQuarantine.quarantine(context, ruDir.absolutePath)
        tinyasrSavedPath.value = ruDir.absolutePath
        every { preferencesManager.transcriptionLanguage } returns flowOf("en")

        val s = scope()
        try {
            val result = s.runAudio()
            assertTrue("run failed dirs=$loadedDirs err=${result.exceptionOrNull()}",
                result.isSuccess)
            assertEquals("a set-aside pack is never chosen, catalog order answers (dirs=$loadedDirs)",
                listOf("tinyasr-en-es-it-pt"), loadedDirs)
        } finally {
            s.cancel()
        }
    }

    @Test
    fun `pin - a selected pack that does not cover the language is ignored`() = runTest {
        installPack("en-es-it-pt")
        installPack("el")
        tinyasrSavedPath.value = File(filesDir, "tinyasr/tinyasr-el").absolutePath
        every { preferencesManager.transcriptionLanguage } returns flowOf("it")

        val s = scope()
        try {
            val result = s.runAudio()
            assertTrue("run failed dirs=$loadedDirs err=${result.exceptionOrNull()}",
                result.isSuccess)
            assertEquals("the non-covering selection is ignored, catalog order answers (dirs=$loadedDirs)",
                listOf("tinyasr-en-es-it-pt"), loadedDirs)
            // The pin pins the CURRENT slot-follows-use rule (TASK-1409
            // B1-fix2 rule 3): the covering pack persists over the healthy
            // selection once its load succeeds. TASK-1425 owns the decision
            // on whether that rewrite should stop; this assert is its probe.
            assertEquals("the covering pack took the saved slot (TASK-1425's subject)",
                File(filesDir, "tinyasr/tinyasr-en-es-it-pt").absolutePath,
                tinyasrSavedPath.value)
        } finally {
            s.cancel()
        }
    }

    @Test
    fun `pin - a selected pack that is not installed is ignored`() = runTest {
        installPack("en-es-it-pt")
        // The saved slot names en-ru-uk, which COVERS en but has no files
        // on disk: only the installed-ness arm can reject it here (the
        // not-covering test owns the coverage arm).
        tinyasrSavedPath.value = File(filesDir, "tinyasr/tinyasr-en-ru-uk").absolutePath
        every { preferencesManager.transcriptionLanguage } returns flowOf("en")

        val s = scope()
        try {
            val result = s.runAudio()
            assertTrue("run failed dirs=$loadedDirs err=${result.exceptionOrNull()}",
                result.isSuccess)
            assertEquals("the not-installed selection is ignored, catalog order answers (dirs=$loadedDirs)",
                listOf("tinyasr-en-es-it-pt"), loadedDirs)
        } finally {
            s.cancel()
        }
    }

    @Test
    fun `pin - a language only a non-installed pack covers is the typed download offer`() = runTest {
        installPack("en-es-it-pt")
        // de sits only in fr-de, which is NOT installed.
        every { preferencesManager.transcriptionLanguage } returns flowOf("de")

        val s = scope()
        try {
            val result = s.runAudio()
            val error = result.exceptionOrNull()
            assertTrue("typed pack offer, got $error",
                error is TranscriptionException.LanguagePackNotInstalled)
            val offer = error as TranscriptionException.LanguagePackNotInstalled
            assertEquals("de", offer.language)
            assertEquals("fr-de", offer.variantName)
            assertEquals(37L, offer.sizeMB)
        } finally {
            s.cancel()
        }
    }

    @Test
    fun `pin - a language no catalog pack covers keeps the plain refusal`() = runTest {
        installPack("en-es-it-pt")
        every { preferencesManager.transcriptionLanguage } returns flowOf("xx")

        val s = scope()
        try {
            val result = s.runAudio()
            val error = result.exceptionOrNull()
            assertTrue("plain refusal, got $error",
                error is TranscriptionException.LanguageNotAvailable)
            assertTrue(error !is TranscriptionException.LanguagePackNotInstalled)
        } finally {
            s.cancel()
        }
    }

    // ---- Auto: the per-file decision switches pack through the load path ----

    @Test
    fun `auto - a heard language of another installed pack switches pack and re-decides`() = runTest {
        installPack("en-es-it-pt")
        installPack("zh")
        // tinylid's global echo for zh is the SCRIPT-qualified code; the
        // base-language coverage maps it into the zh pack.
        gate.decideAnswers = ArrayDeque(listOf(
            Result.failure(TranscriptionException.LanguageNotAvailable(
                "zh-Hans", listOf("en", "es", "it", "pt"))),
            Result.success("zh-Hans"),
        ))

        val s = scope()
        try {
            val result = s.runAudio()
            assertTrue("run failed: ${result.exceptionOrNull()}", result.isSuccess)
            // The switch went through the load path: the zh pack's dir.
            assertEquals("the heard language's installed pack loaded (dirs=$loadedDirs)",
                "tinyasr-zh", loadedDirs.lastOrNull())
            assertEquals("the decision ran again on the reloaded pack", 2, gate.decideCalls)
            assertEquals("every group decoded under the heard language",
                listOf("zh-Hans", "zh-Hans"), gate.groups)
        } finally {
            s.cancel()
        }
    }

    @Test
    fun `auto - a heard language only a non-installed pack covers is the typed download offer`() = runTest {
        installPack("en-es-it-pt")
        gate.decideAnswer = Result.failure(
            TranscriptionException.LanguageNotAvailable("zh-Hans", listOf("en", "es", "it", "pt")))

        val s = scope()
        try {
            val result = s.runAudio()
            val error = result.exceptionOrNull()
            assertTrue("typed pack offer, got $error",
                error is TranscriptionException.LanguagePackNotInstalled)
            val offer = error as TranscriptionException.LanguagePackNotInstalled
            assertEquals("zh-Hans", offer.language)
            assertEquals("zh", offer.variantName)
        } finally {
            s.cancel()
        }
    }

    // ---- TASK-1409 B1-fix (review rule 2): a pack change for language is
    // not a damage fallback and stamps nothing of that kind ----

    @Test
    fun `auto - a pack switch for language is not told as damage`() = runTest {
        val driftFlag = stubHealedPathDriftRoundTrip()
        installPack("en-es-it-pt")
        installPack("zh")
        // The saved path is a HEALTHY installed pack: the resolution onto
        // another pack is a language selection, not a heal off a broken dir.
        val savedEnDir = File(filesDir, "tinyasr/tinyasr-en-es-it-pt").absolutePath
        tinyasrSavedPath.value = savedEnDir
        gate.decideAnswers = ArrayDeque(listOf(
            Result.failure(TranscriptionException.LanguageNotAvailable(
                "zh-Hans", listOf("en", "es", "it", "pt"))),
            Result.success("zh-Hans"),
        ))

        val s = scope()
        try {
            val result = s.runAudio()
            assertTrue("run failed: ${result.exceptionOrNull()}", result.isSuccess)
            assertEquals("the covering pack loaded", "tinyasr-zh", loadedDirs.lastOrNull())
            io.mockk.coVerify(exactly = 0) { logDao.setSwitchedToSibling(any()) }
            assertEquals("no damage flag armed for a language switch",
                emptySet<String>(), driftFlag.get())
        } finally {
            s.cancel()
        }
    }

    @Test
    fun `pin - a covering pack load from a healthy saved pack stamps nothing`() = runTest {
        val driftFlag = stubHealedPathDriftRoundTrip()
        installPack("en-es-it-pt")
        installPack("fr-de")
        val savedEnDir = File(filesDir, "tinyasr/tinyasr-en-es-it-pt").absolutePath
        tinyasrSavedPath.value = savedEnDir
        every { preferencesManager.transcriptionLanguage } returns flowOf("de")

        val s = scope()
        try {
            val result = s.runAudio()
            assertTrue("run failed: ${result.exceptionOrNull()}", result.isSuccess)
            assertEquals("the covering pack loaded", "tinyasr-fr-de", loadedDirs.lastOrNull())
            io.mockk.coVerify(exactly = 0) { logDao.setSwitchedToSibling(any()) }
            assertEquals("no damage flag armed for a pinned pack selection",
                emptySet<String>(), driftFlag.get())
        } finally {
            s.cancel()
        }
    }

    // ---- TASK-1409 B1-fix (review rule 4): the row names the pack that
    // decoded, also after a mid-run switch ----

    @Test
    fun `auto - the row names the pack that decoded after the switch`() = runTest {
        installPack("en-es-it-pt")
        installPack("zh")
        gate.decideAnswers = ArrayDeque(listOf(
            Result.failure(TranscriptionException.LanguageNotAvailable(
                "zh-Hans", listOf("en", "es", "it", "pt"))),
            Result.success("zh-Hans"),
        ))

        val s = scope()
        try {
            val result = s.runAudio()
            assertTrue("run failed: ${result.exceptionOrNull()}", result.isSuccess)
            val names = mutableListOf<String>()
            io.mockk.coVerify(atLeast = 1) { logDao.setModelName(eq("test-pack"), capture(names)) }
            val zhTitle = context.variantTitle(
                com.antivocale.app.transcription.CatalogVariantUi.of(
                    BuiltInBackendIds.TINYASR, "zh"))
            assertTrue(
                "the row must name the decoding pack (names=$names, expected to contain '$zhTitle')",
                names.last().contains(zhTitle))
        } finally {
            s.cancel()
        }
    }

    // ---- TASK-1409 B1-fix (review rule 7a): the NotInitialized heal's
    // re-decision goes through the same switch-aware path ----

    @Test
    fun `auto - the re-decision after a NotInitialized heal can still switch pack`() = runTest {
        installPack("en-es-it-pt")
        installPack("zh")
        gate.decideAnswers = ArrayDeque(listOf(
            Result.failure(TranscriptionException.NotInitialized()),
            Result.failure(TranscriptionException.LanguageNotAvailable(
                "zh-Hans", listOf("en", "es", "it", "pt"))),
            Result.success("zh-Hans"),
        ))

        val s = scope()
        try {
            val result = s.runAudio()
            assertTrue("run failed: ${result.exceptionOrNull()}", result.isSuccess)
            assertEquals("the switch happened after the heal", "tinyasr-zh", loadedDirs.lastOrNull())
            assertEquals("decide ran three times (refused, healed, switched)",
                3, gate.decideCalls)
            assertEquals("every group decoded under the heard language",
                listOf("zh-Hans", "zh-Hans"), gate.groups)
        } finally {
            s.cancel()
        }
    }

    // ---- TASK-1409 B1-fix (review rule 7c): typed language refusals
    // reach Open Transcribe clients as UNSUPPORTED_LANGUAGE ----

    @Test
    fun `pin - a language no pack covers reaches the listener as UNSUPPORTED_LANGUAGE`() = runTest {
        installPack("en-es-it-pt")
        every { preferencesManager.transcriptionLanguage } returns flowOf("xx")

        val s = scope()
        try {
            val result = s.runAudio()
            assertTrue(result.isFailure)
            io.mockk.verify {
                listener.onError(
                    eq("test-pack"), eq("UNSUPPORTED_LANGUAGE"), any(), any<Boolean>(),
                    any(), any(), any(), any(), any(), any())
            }
        } finally {
            s.cancel()
        }
    }

    // ---- TASK-1409 B1-fix2 (review rule 3): the covering pack persists
    // only after its load succeeds; a failed switch returns to the pack
    // that worked and decodes there ----

    /** The setActiveBackend shape the rule-3 tests share: every dir loads
     *  except [failDir], which fails with [error]. */
    private fun failLoadOn(failDir: String, error: TranscriptionException) {
        coEvery { backendManager.setActiveBackend(any(), any(), any()) } coAnswers {
            val cfg = thirdArg<BackendConfig>()
            val dir = File(File((cfg as BackendConfig.TinyAsrConfig).asrPath).parent).absolutePath
            if (dir == File(failDir).absolutePath) Result.failure(error)
            else {
                loadedDirs += File(dir).name
                lastLoadedDir.set(dir)
                lastLoadedLanguage.set(cfg.language.ifBlank { "auto" })
                Result.success(Unit)
            }
        }
    }

    @Test
    fun `auto - a failed below-threshold switch returns to the previous pack and fails honestly`() = runTest {
        // TASK-1409 close (review point 5): the maintainer retracted the
        // decode-on-return instruction. A failed switch RESTORES the pack
        // the run started on (residency only) and the note ends with the
        // covering pack's typed load error; Italian audio is never decoded
        // as some other language under a SUCCESS.
        installPack("en-es-it-pt")
        installPack("zh")
        val savedEnDir = File(filesDir, "tinyasr/tinyasr-en-es-it-pt").absolutePath
        tinyasrSavedPath.value = savedEnDir
        failLoadOn(File(filesDir, "tinyasr/tinyasr-zh").absolutePath,
            TranscriptionException.ModelLoadError("switch load failed (test)"))
        gate.decideAnswer = Result.failure(
            TranscriptionException.LanguageNotAvailable(
                "zh-Hans", listOf("en", "es", "it", "pt"), belowThresholdVerdict = true))

        val s = scope()
        try {
            val result = s.runAudio()
            assertTrue("the switch failure must stand, got ${result.exceptionOrNull()}",
                result.isFailure)
            assertTrue("the covering pack's typed load error (got ${result.exceptionOrNull()})",
                result.exceptionOrNull() is TranscriptionException.ModelLoadError)
            assertEquals("the run still returned to the pack that worked",
                "tinyasr-en-es-it-pt", loadedDirs.lastOrNull())
            assertTrue("nothing decodes on the returned pack (groups=${gate.groups})",
                gate.groups.isEmpty())
            assertEquals("no re-decide after the return", 1, gate.decideCalls)
            io.mockk.coVerify(exactly = 0) {
                preferencesManager.saveSherpaModelPath("tinyasr", File(filesDir, "tinyasr/tinyasr-zh").absolutePath)
            }
        } finally {
            s.cancel()
        }
    }

    @Test
    fun `auto - a confident refusal whose switch fails keeps the honest failure`() = runTest {
        installPack("en-es-it-pt")
        installPack("zh")
        val savedEnDir = File(filesDir, "tinyasr/tinyasr-en-es-it-pt").absolutePath
        tinyasrSavedPath.value = savedEnDir
        failLoadOn(File(filesDir, "tinyasr/tinyasr-zh").absolutePath,
            TranscriptionException.ModelLoadError("switch load failed (test)"))
        // A CONFIDENT hearing (or a pin): decoding a certainly-wrong
        // language is worse than failing, so no return fires.
        gate.decideAnswer = Result.failure(
            TranscriptionException.LanguageNotAvailable(
                "zh-Hans", listOf("en", "es", "it", "pt")))

        val s = scope()
        try {
            val result = s.runAudio()
            assertTrue("the switch failure must stand, got ${result.exceptionOrNull()}",
                result.isFailure)
            assertEquals("nothing decoded", 0, gate.groups.size)
        } finally {
            s.cancel()
        }
    }

    @Test
    fun `single chunk - a failed below-threshold switch returns to the previous pack and fails honestly`() = runTest {
        // TASK-1409 close (review point 5): the one-chunk shape follows the
        // same retracted rule: restore residency, never decode, the typed
        // load error ends the note.
        installPack("en-es-it-pt")
        installPack("zh")
        val savedEnDir = File(filesDir, "tinyasr/tinyasr-en-es-it-pt").absolutePath
        tinyasrSavedPath.value = savedEnDir
        failLoadOn(File(filesDir, "tinyasr/tinyasr-zh").absolutePath,
            TranscriptionException.ModelLoadError("switch load failed (test)"))
        // The one-chunk shape: the per-call policy hears zh below
        // threshold on the whole-chunk decode; the covering pack's load
        // fails. The SAME return the multi-group arms apply must restore
        // the pack the run started on (the code-review finding: this arm
        // kept the raw failure).
        stubPreprocessing(
            chunks = listOf(FloatArray(1000) { 1f }),
            totalDurationSeconds = 6.0,
            isVadSegmented = true,
        )
        coEvery { backend.transcribeAudioStreaming(any(), any(), any(), any()) } returns Result.failure(
            TranscriptionException.LanguageNotAvailable(
                "zh-Hans", listOf("en", "es", "it", "pt"), belowThresholdVerdict = true))

        val s = scope()
        try {
            val result = s.runAudio()
            assertTrue("the switch failure must stand, got ${result.exceptionOrNull()}",
                result.isFailure)
            assertTrue("the covering pack's typed load error (got ${result.exceptionOrNull()})",
                result.exceptionOrNull() is TranscriptionException.ModelLoadError)
            assertEquals("the run still returned to the pack that works",
                "tinyasr-en-es-it-pt", loadedDirs.lastOrNull())
            assertTrue("nothing decodes on the returned pack (groups=${gate.groups})",
                gate.groups.isEmpty())
            io.mockk.coVerify(exactly = 0) {
                preferencesManager.saveSherpaModelPath("tinyasr", File(filesDir, "tinyasr/tinyasr-zh").absolutePath)
            }
        } finally {
            s.cancel()
        }
    }

    @Test
    fun `pin - a covering pack whose load fails persists nothing and the request fails`() = runTest {
        installPack("en-es-it-pt")
        installPack("fr-de")
        val savedEnDir = File(filesDir, "tinyasr/tinyasr-en-es-it-pt").absolutePath
        tinyasrSavedPath.value = savedEnDir
        every { preferencesManager.transcriptionLanguage } returns flowOf("de")
        val frDir = File(filesDir, "tinyasr/tinyasr-fr-de").absolutePath
        failLoadOn(frDir, TranscriptionException.ModelLoadError("pin load failed (test)"))

        val s = scope()
        try {
            val result = s.runAudio()
            assertTrue("the pinned load must fail honestly, got ${result.exceptionOrNull()}",
                result.isFailure)
            io.mockk.coVerify(exactly = 0) {
                preferencesManager.saveSherpaModelPath("tinyasr", frDir)
            }
        } finally {
            s.cancel()
        }
    }

    // ---- TASK-1409 B1-fix3 (review rule 5): a language switch NEVER heals
    // onto a sibling pack ----

    @Test
    fun `auto - a corrupt covering pack is removed without any sibling and the honest verdict stands`() = runTest {
        installPack("en-es-it-pt")
        installPack("zh")
        val savedEnDir = File(filesDir, "tinyasr/tinyasr-en-es-it-pt").absolutePath
        tinyasrSavedPath.value = savedEnDir
        val zhDir = File(filesDir, "tinyasr/tinyasr-zh")
        failLoadOn(zhDir.absolutePath,
            TranscriptionException.CorruptModelFiles("corrupt covering pack (test)"))
        // A CONFIDENT hearing: no below-threshold return, so the corruption
        // verdict is the honest failure.
        gate.decideAnswer = Result.failure(
            TranscriptionException.LanguageNotAvailable(
                "zh-Hans", listOf("en", "es", "it", "pt")))

        val s = scope()
        try {
            val result = s.runAudio()
            assertTrue("the corruption verdict must stand, got ${result.exceptionOrNull()}",
                result.exceptionOrNull() is TranscriptionException.CorruptModelFiles)
            assertTrue("the corrupt pack was removed for the re-download",
                !zhDir.isDirectory)
            assertEquals("only the user's own pack ever loaded, no sibling (dirs=$loadedDirs)",
                listOf("tinyasr-en-es-it-pt"), loadedDirs)
            // The saved path keeps naming the user's pack: a heal inside a
            // language switch never moves it onto a third pack.
            assertEquals(savedEnDir, tinyasrSavedPath.value)
        } finally {
            s.cancel()
        }
    }

    @Test
    fun `auto - a corrupt covering pack under a below-threshold hearing returns to the REMEMBERED pack`() = runTest {
        installPack("en-es-it-pt")
        installPack("zh")
        installPack("fr-de")
        // The run starts on fr-de (the user's pack, NOT catalog-first): the
        // old sibling heal would have "returned" through the saved path the
        // heal itself moved onto en-es-it-pt.
        val savedFrDir = File(filesDir, "tinyasr/tinyasr-fr-de").absolutePath
        tinyasrSavedPath.value = savedFrDir
        val zhDir = File(filesDir, "tinyasr/tinyasr-zh")
        failLoadOn(zhDir.absolutePath,
            TranscriptionException.CorruptModelFiles("corrupt covering pack (test)"))
        gate.decideAnswer = Result.failure(
            TranscriptionException.LanguageNotAvailable(
                "zh-Hans", listOf("en", "es", "it", "pt"), belowThresholdVerdict = true))

        val s = scope()
        try {
            val result = s.runAudio()
            // TASK-1409 close (review point 5): the return restores the
            // remembered pack's residency and the note ends with the
            // corrupt pack's typed verdict; nothing decodes anywhere.
            assertTrue("the corruption verdict must stand, got ${result.exceptionOrNull()}",
                result.exceptionOrNull() is TranscriptionException.CorruptModelFiles)
            assertEquals("the run loaded only the remembered pack (its own load and the return's reload)",
                listOf("tinyasr-fr-de", "tinyasr-fr-de"), loadedDirs)
            assertTrue("nothing decodes on the returned pack (groups=${gate.groups})",
                gate.groups.isEmpty())
            assertEquals("no re-decide after the return", 1, gate.decideCalls)
            assertTrue("the corrupt pack was removed", !zhDir.isDirectory)
            assertEquals("the saved path still names the user's pack", savedFrDir, tinyasrSavedPath.value)
            // The row names the pack the return restored.
            val names = mutableListOf<String>()
            io.mockk.coVerify(atLeast = 1) { logDao.setModelName(eq("test-pack"), capture(names)) }
            val frTitle = context.variantTitle(
                com.antivocale.app.transcription.CatalogVariantUi.of(
                    BuiltInBackendIds.TINYASR, "fr-de"))
            assertTrue("the row names the returned-to pack (names=$names)",
                names.last().contains(frTitle))
        } finally {
            s.cancel()
        }
    }

    // ---- TASK-1409 B1-fix3 (review rule 7): a switch leaves no stale
    // language identity behind (the next automatic note stays warm) ----

    @Test
    fun `auto - the note after a pack switch stays warm with no reload`() = runTest {
        installPack("en-es-it-pt")
        installPack("zh")
        gate.decideAnswers = ArrayDeque(listOf(
            Result.failure(TranscriptionException.LanguageNotAvailable(
                "zh-Hans", listOf("en", "es", "it", "pt"))),
            Result.success("zh-Hans"),
            Result.success("zh-Hans"),
        ))

        val s = scope()
        try {
            val first = s.runAudio()
            assertTrue("first run failed: ${first.exceptionOrNull()}", first.isSuccess)
            assertEquals("the switch loaded the zh pack (dirs=$loadedDirs)",
                "tinyasr-zh", loadedDirs.lastOrNull())
            val loadsAfterFirst = loadedDirs.size

            val second = s.runAudio()
            assertTrue("second run failed: ${second.exceptionOrNull()}", second.isSuccess)
            assertEquals("the second note reloaded nothing (dirs=$loadedDirs)",
                loadsAfterFirst, loadedDirs.size)
        } finally {
            s.cancel()
        }
    }

    // ---- TASK-1409 B1-fix4 (review rule 4): the switch's load carries NO
    // language identity, whatever the global preference says ----

    @Test
    fun `auto - the pack switch loads the covering pack with no identity even under a concrete global pin`() = runTest {
        installPack("en-es-it-pt")
        installPack("zh")
        // The REQUEST is auto (an auto row's re-run): its override wins the
        // initial load. The GLOBAL preference carries a concrete pin; the
        // switch used to adopt it as the covering pack's identity (the load
        // then refused naming the wrong language, or decoded the wrong one).
        every { preferencesManager.transcriptionLanguage } returns flowOf("it")
        gate.decideAnswers = ArrayDeque(listOf(
            Result.failure(TranscriptionException.LanguageNotAvailable(
                "zh-Hans", listOf("en", "es", "it", "pt"))),
            Result.success("zh-Hans"),
        ))

        val s = scope()
        try {
            val result = s.runAudio(languageOverride = TranscriptionLanguagePolicy.PREF_AUTO)
            assertTrue("run failed: ${result.exceptionOrNull()}", result.isSuccess)
            assertEquals("the switch loaded the zh pack (dirs=$loadedDirs)",
                "tinyasr-zh", loadedDirs.lastOrNull())
            assertEquals("the switch's load carries NO identity (langs=$loadedLanguages)",
                "", loadedLanguages.lastOrNull())
        } finally {
            s.cancel()
        }
    }

    // ---- TASK-1409 B1-fix4 (review rule 7): removing a corrupt pack
    // restores the saved path onto a remaining installed pack ----

    @Test
    fun `pin - removing the corrupt saved pack restores the saved path onto a remaining pack`() = runTest {
        installPack("en-es-it-pt")
        installPack("zh")
        val enDir = File(filesDir, "tinyasr/tinyasr-en-es-it-pt").absolutePath
        val zhDir = File(filesDir, "tinyasr/tinyasr-zh").absolutePath
        tinyasrSavedPath.value = enDir
        val driftFlag = stubHealedPathDriftRoundTrip()
        // The pin resolves onto the SAVED pack itself, whose load fails
        // corrupt: the no-sibling heal removes it.
        every { preferencesManager.transcriptionLanguage } returns flowOf("en")
        coEvery { preferencesManager.clearSherpaModelPath("tinyasr") } coAnswers {
            tinyasrSavedPath.value = ""
        }
        failLoadOn(enDir, TranscriptionException.CorruptModelFiles("corrupt saved pack (test)"))

        val s = scope()
        try {
            val result = s.runAudio()
            assertTrue("the honest corrupt verdict stands, got ${result.exceptionOrNull()}",
                result.exceptionOrNull() is TranscriptionException.CorruptModelFiles)
            assertTrue("the corrupt pack was removed", !File(enDir).isDirectory)
            assertEquals("the saved path falls back to the remaining installed pack",
                zhDir, tinyasrSavedPath.value)
            // The takeover is TOLD (code review F3): the slot now names a
            // pack the user never chose, so the TASK-1358 one-shot drift
            // flag arms for the entry's next row.
            assertEquals("the slot takeover armed the drift flag",
                setOf("tinyasr"), driftFlag.get())
        } finally {
            s.cancel()
        }
    }
}
