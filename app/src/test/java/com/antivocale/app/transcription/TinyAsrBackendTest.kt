package com.antivocale.app.transcription

import com.antivocale.app.testing.mockStrContext
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * TASK-1409: the backend's discipline against a FAKE engine (the JVM
 * suite runs with the real engine absent, TASK-1408's proven shape):
 *
 *  - the single-flight bracket and the close ordering: a decode always
 *    closes its transcription in its finally, an unload while a decode
 *    is open frees the engine only AFTER the decode closed its file
 *    (the bridge's file-before-models rule made observable), and no
 *    call sequence leaves a dangling open file;
 *  - the language rules through the real [TinyAsrLanguageChoice]
 *    (pin-not-covered and confident-heard typed failures, the used
 *    language on the row);
 *  - the empty decode as the typed check-language error, never "no
 *    speech".
 */
class TinyAsrBackendTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var engine: FakeEngine
    private lateinit var backend: TinyAsrBackend

    /** Load-ready pack dir: a dir name matching NO catalog variant (the
     * sherpa test convention: the gate hashes nothing, structural only). */
    private fun packDir(): File {
        val dir = File(tmp.newFolder(), "not-a-catalog-variant")
        dir.mkdirs()
        // .onnx gets the protobuf first byte so the structural pass accepts it.
        File(dir, "vad.onnx").writeBytes(ByteArray(2048).also { it[0] = 0x08 })
        File(dir, "pack.tzf").writeBytes(ByteArray(64))
        File(dir, "lid.bin").writeBytes(ByteArray(64))
        return dir
    }

    private fun config(dir: File, language: String = "") = BackendConfig.TinyAsrConfig(
        asrPath = File(dir, "pack.tzf").absolutePath,
        vadPath = File(dir, "vad.onnx").absolutePath,
        lidPath = File(dir, "lid.bin").absolutePath,
        threads = 2,
        language = language,
    )

    @Before
    fun setUp() {
        seedCatalogForTest()
        engine = FakeEngine()
        backend = TinyAsrBackend(CoroutineScope(Dispatchers.Default), mockStrContext(tmp.newFolder()), engine)
    }

    private suspend fun initialized(language: String = ""): TinyAsrBackend {
        backend.initialize(mockStrContext(tmp.newFolder()), config(packDir(), language)).getOrThrow()
        return backend
    }

    @Test
    fun `a decode closes its transcription even when the caller is cancelled mid-run`() = runBlocking {
        initialized()
        // The fake parks INSIDE the second piece: cancellation lands there.
        engine.parkInPush = CompletableDeferred()

        val job = launch {
            backend.transcribeAudio(FloatArray(16000 * 45), 16000, "")
        }
        withTimeout(10_000) { engine.enteredPush.await() }
        job.cancelAndJoin()

        assertTrue(
            "the cancelled decode must still close its transcription",
            engine.calls.contains("close"))
        val closeAt = engine.calls.indexOf("close")
        val freeAt = engine.calls.indexOf("free")
        assertTrue(
            "no free while the file was open (file-before-models)",
            freeAt < 0 || closeAt < freeAt)
    }

    @Test
    fun `an unload while a decode is open frees the engine only after the file closed`() = runBlocking {
        initialized()
        engine.parkInPush = CompletableDeferred()

        val job = launch {
            backend.transcribeAudio(FloatArray(16000 * 45), 16000, "")
        }
        withTimeout(10_000) { engine.enteredPush.await() }
        backend.unload()
        // The drain design: free is deferred until the decode's bracket
        // drains; the decode itself closes the file in its finally.
        engine.parkInPush?.complete(Unit)
        engine.parkInPush = null
        job.join()

        val closeAt = engine.calls.indexOf("close")
        val freeAt = engine.calls.indexOf("free")
        assertTrue("decode closed its file", closeAt >= 0)
        assertTrue("engine freed after the close (file before models)", freeAt < 0 || closeAt < freeAt)
    }

    @Test
    fun `a second decode waits for the first to finish`() = runBlocking {
        initialized()
        engine.parkInPush = CompletableDeferred()

        val first = launch { backend.transcribeAudio(FloatArray(16000 * 45), 16000, "") }
        withTimeout(10_000) { engine.enteredPush.await() }
        val second = launch { backend.transcribeAudio(FloatArray(16000 * 5), 16000, "") }
        Thread.sleep(150)
        assertEquals(
            "one begin while the first decode is open",
            1, engine.calls.count { it.startsWith("begin") })
        engine.parkInPush?.complete(Unit)
        engine.parkInPush = null
        first.join()
        second.join()
        assertEquals("two begins after serialization", 2, engine.calls.count { it.startsWith("begin") })
        assertEquals("each decode closed its file", 2, engine.calls.count { it == "close" })
    }

    @Test
    fun `a pin the pack does not cover is the typed decode error`() = runBlocking {
        // The loader refuses an uncovered pin BEFORE any load (the
        // orchestrator's arm); when one reaches the backend anyway, the
        // decode itself answers the same typed error (defense in depth
        // through TinyAsrLanguageChoice).
        initialized(language = "de")
        engine.languages = listOf("en", "es", "it", "pt")
        val failure = backend.transcribeAudio(FloatArray(16000 * 3), 16000, "").exceptionOrNull()
        assertTrue("typed failure, got $failure",
            failure is TranscriptionException.LanguageNotAvailable)
        assertEquals("de", (failure as TranscriptionException.LanguageNotAvailable).language)
        assertEquals("no transcription opened", 0, engine.calls.count { it.startsWith("begin") })
    }

    @Test
    fun `auto picks the pack language tinylid heard and puts it on the row`() = runBlocking {
        initialized()
        engine.languages = listOf("en", "es", "it", "pt")
        engine.detectAll = "it" to 0.82f
        engine.detectPack = "it" to 0.82f
        engine.words = listOf(TinyAsrEngine.Word("Ciao,", 0.1, 0.4))

        val result = backend.transcribeAudio(FloatArray(16000 * 3), 16000, "").getOrThrow()
        assertEquals("Ciao,", result.text)
        assertEquals("it", result.detectedLanguage)
        assertEquals(1, result.tokens.size)
        assertEquals(100L, result.tokens.single().startMs)
    }

    @Test
    fun `a confident heard language outside the pack refuses with the language`() = runBlocking {
        initialized()
        engine.languages = listOf("en", "es", "it", "pt")
        engine.detectAll = "ru" to 0.9f
        engine.detectPack = "en" to 0.3f

        val failure = backend.transcribeAudio(FloatArray(16000 * 3), 16000, "").exceptionOrNull()
        assertTrue(failure is TranscriptionException.LanguageNotAvailable)
        assertEquals("ru", (failure as TranscriptionException.LanguageNotAvailable).language)
        // tinylid RAN (auto), but no transcription opened.
        
    }

    @Test
    fun `an empty decode is the check-language error, never no-speech`() = runBlocking {
        initialized()
        engine.languages = listOf("en", "es", "it", "pt")
        engine.detectAll = "en" to 0.2f
        engine.detectPack = "en" to 0.3f
        engine.words = emptyList()

        val failure = backend.transcribeAudio(FloatArray(16000 * 3), 16000, "").exceptionOrNull()
        assertTrue(failure is TranscriptionException.EmptyTranscriptLanguageSuspect)
    }

    @Test
    fun `a pinned decode never runs tinylid`() = runBlocking {
        initialized(language = "pt")
        engine.languages = listOf("en", "es", "it", "pt")

        backend.transcribeAudio(FloatArray(16000 * 3), 16000, "").getOrThrow()
        assertEquals(0, engine.calls.count { it.startsWith("detect") })
        assertEquals(1, engine.calls.count { it == "begin:pt" })
    }

    // TASK-1409 B1-fix (review rule 5): a pack switch whose load FAILS
    // after the hash gate must not leave the OLD pack claiming residency
    // (packDir naming the previous pack with isReady true while the native
    // engine was freed).
    @Test
    fun `a failed initialize over another pack leaves the backend honestly not ready`() = runBlocking {
        val first = packDir()
        backend.initialize(mockStrContext(tmp.newFolder()), config(first)).getOrThrow()
        assertTrue("the first pack is resident", backend.isReady())
        assertEquals(first.absolutePath, backend.getModelPath())

        val second = packDir()
        engine.failLoad = true
        val failure = backend.initialize(mockStrContext(tmp.newFolder()), config(second))
        assertTrue("the second load fails", failure.isFailure)
        assertTrue(
            "a failed switch must not keep claiming the old pack (isReady=${backend.isReady()} path=${backend.getModelPath()})",
            !backend.isReady())
        assertEquals(null, backend.getModelPath())
    }

    // TASK-1409 B1-fix (review rule 3 + 7b): below the confidence threshold
    // the choice runs among the languages of EVERY installed pack (the
    // loaded pack's tinylid candidates widen to the installed union), and a
    // verdict another pack covers is the typed refusal carrying the
    // INSTALLED union, so the orchestrator's pack switch can serve it.
    @Test
    fun `below the threshold an installed-but-not-loaded language refuses with the installed union`() = runBlocking {
        val filesRoot = tmp.newFolder()
        // The backend's CONSTRUCTOR context owns the installed-union walk;
        // the fr-de pack must sit under ITS storage root.
        backend = TinyAsrBackend(CoroutineScope(Dispatchers.Default), mockStrContext(filesRoot), engine)
        // A REAL catalog pack staged under the storage root: fr-de installed,
        // while the RESIDENT pack is the non-catalog fixture (en, es, it, pt).
        stageTinyasrPack(filesRoot, "fr-de")
        backend.initialize(mockStrContext(filesRoot), config(packDir())).getOrThrow()
        engine.languages = listOf("en", "es", "it", "pt")
        // French heard at 0.6: above nothing, below the 0.7 refusal line.
        engine.detectAll = "fr" to 0.6f
        engine.detectPack = "fr" to 0.6f

        val failure = backend.transcribeAudio(FloatArray(16000 * 3), 16000, "").exceptionOrNull()
        assertTrue("typed refusal for the installed-but-not-loaded language, got $failure",
            failure is TranscriptionException.LanguageNotAvailable)
        val refusal = failure as TranscriptionException.LanguageNotAvailable
        assertEquals("fr", refusal.language)
        assertEquals(
            "the refusal payload names every installed pack's languages",
            setOf("fr", "de"), refusal.packLanguages.toSet())
        // The among-candidates detection ran over the INSTALLED union, not
        // the loaded pack's codes.
        assertEquals(
            "tinylid candidates = the installed union, got '${engine.lastCandidates}'",
            setOf("fr", "de"), engine.lastCandidates?.split(',')?.map { it.trim() }?.toSet())
        assertEquals("no transcription opened", 0, engine.calls.count { it.startsWith("begin") })
    }

    // ---- TASK-1409 A2 (review): the per-file language gate ----

    @Test
    fun `the gate decides the file language without opening a transcription`() = runBlocking {
        initialized()
        engine.languages = listOf("en", "es", "it", "pt")
        engine.detectAll = "it" to 0.82f
        engine.detectPack = "it" to 0.82f

        val decided = backend.fileLanguageGate.decide(FloatArray(16000 * 3), 16000).getOrThrow()
        assertEquals("it", decided)
        assertEquals("no transcription opened by the decision", 0, engine.calls.count { it.startsWith("begin") })
    }

    @Test
    fun `the gate's decision refuses typed on an uncovered pin`() = runBlocking {
        initialized(language = "de")
        engine.languages = listOf("en", "es", "it", "pt")

        val failure = backend.fileLanguageGate.decide(FloatArray(16000 * 3), 16000).exceptionOrNull()
        assertTrue("typed refusal, got $failure",
            failure is TranscriptionException.LanguageNotAvailable)
        assertEquals("de", (failure as TranscriptionException.LanguageNotAvailable).language)
    }

    @Test
    fun `a decided group decodes without tinylid and answers a blank success on empty words`() = runBlocking {
        initialized()
        engine.languages = listOf("en", "es", "it", "pt")
        engine.words = emptyList()

        val result = backend.fileLanguageGate.transcribeGroup(
            FloatArray(16000 * 3), 16000, "", "it").getOrThrow()
        assertEquals("a blank group, not the suspect failure", "", result.text)
        assertEquals("it", result.detectedLanguage)
        assertEquals("the decision stands: no tinylid", 0, engine.calls.count { it.startsWith("detect") })
        assertEquals(1, engine.calls.count { it == "begin:it" })
    }

    /** Records the call sequence; parks inside push when asked. */
    private class FakeEngine : TinyAsrEngine {
        val calls = CopyOnWriteArrayList<String>()
        var parkInPush: CompletableDeferred<Unit>? = null
        val enteredPush = CompletableDeferred<Unit>()
        var languages = listOf("en", "es", "it", "pt")
        var detectAll: Pair<String, Float>? = null
        var detectPack: Pair<String, Float>? = null
        /** TASK-1409 B1-fix: the last non-blank candidates CSV tinylid ran with. */
        var lastCandidates: String? = null
        /** TASK-1409 B1-fix: the next load refuses (the half-failed switch). */
        var failLoad = false
        var words: List<TinyAsrEngine.Word> = listOf(TinyAsrEngine.Word("hello", 0.0, 0.5))

        override val available: Boolean = true

        override fun load(asrPath: String, vadPath: String): Boolean {
            calls += "load"; return !failLoad
        }

        override fun languages(): List<String> = languages

        override fun beginTranscription(language: String, beam: Int): String? {
            calls += "begin:$language"; return language
        }

        override fun pushChunk(pcm: FloatArray): List<TinyAsrEngine.Word>? {
            calls += "push"
            enteredPush.complete(Unit)
            // Bounded park: a cancelled caller cannot interrupt a blocked
            // native call, so the fake releases on its own and the decode
            // reaches its cancellation check (mirrors a real piece's
            // finite decode time).
            runBlocking { withTimeoutOrNull(10_000) { parkInPush?.await() } }
            return if (calls.count { it == "push" } == 1) emptyList() else words
        }

        override fun finishTranscription(): List<TinyAsrEngine.Word>? {
            calls += "finish"; return words
        }

        override fun closeTranscription() {
            calls += "close"
        }

        override fun setThreads(threads: Int) {
            calls += "threads:$threads"
        }

        override fun loadLanguageId(lidPath: String, vadPath: String?): Boolean {
            calls += "lid"; return true
        }

        override fun detectLanguage(
            pcm: FloatArray,
            candidates: String,
        ): TinyAsrLanguageChoice.Verdict? {
            calls += if (candidates.isBlank()) "detectAll" else "detectPack"
            if (candidates.isNotBlank()) lastCandidates = candidates
            return (if (candidates.isBlank()) detectAll else detectPack)
                ?.let { (lang, p) -> TinyAsrLanguageChoice.Verdict(lang, p) }
                ?: TinyAsrLanguageChoice.Verdict("", 0f)
        }

        override fun free() {
            calls += "free"
        }

        override fun lastError(): String = "fake"
    }
}
