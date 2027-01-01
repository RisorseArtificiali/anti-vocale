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

    /** TASK-1409 B2-fix (rule 1): the harness Context the decode-marker
     * assertions read through [RunHeartbeat]; [CountingPrefs] answers its
     * getSharedPreferences so the marker's writes are observable and
     * countable in the JVM suite. */
    private lateinit var markerContext: android.content.Context
    private lateinit var heartbeatPrefs: CountingPrefs

    private class CountingPrefs : android.content.SharedPreferences {
        val values = mutableMapOf<String, Any?>()
        var writeCount = 0
        private inner class Editor : android.content.SharedPreferences.Editor {
            val pending = mutableMapOf<String, Any?>()
            val removed = mutableSetOf<String>()
            override fun putString(key: String?, value: String?) = apply { key?.let { pending[it] = value } }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { key?.let { pending[it] = values } }
            override fun putInt(key: String, value: Int) = apply { pending[key] = value }
            override fun putLong(key: String, value: Long) = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float) = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { pending[key] = value }
            override fun remove(key: String) = apply { removed += key }
            override fun clear() = apply { pending.clear(); removed += "\u0000all" }
            override fun commit(): Boolean { writeCount++; flush(); return true }
            override fun apply() { writeCount++; flush() }
            private fun flush() {
                if ("\u0000all" in removed) values.clear()
                removed.forEach { values.remove(it) }
                values.putAll(pending)
            }
        }
        override fun getAll(): MutableMap<String, *> = values.toMutableMap()
        override fun getString(key: String, defValue: String?): String? = values[key] as? String ?: defValue
        override fun getStringSet(key: String, defValue: MutableSet<String>?): MutableSet<String>? =
            @Suppress("UNCHECKED_CAST") (values[key] as? MutableSet<String>) ?: defValue
        override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun edit(): android.content.SharedPreferences.Editor = Editor()
        override fun registerOnSharedPreferenceChangeListener(
            l: android.content.SharedPreferences.OnSharedPreferenceChangeListener) {}
        override fun unregisterOnSharedPreferenceChangeListener(
            l: android.content.SharedPreferences.OnSharedPreferenceChangeListener) {}
    }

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
        heartbeatPrefs = CountingPrefs()
        markerContext = mockStrContext(tmp.newFolder())
        io.mockk.every { markerContext.getSharedPreferences(any<String>(), any<Int>()) } answers { heartbeatPrefs }
        backend = TinyAsrBackend(CoroutineScope(Dispatchers.Default), markerContext, engine)
    }

    private suspend fun initialized(language: String = ""): TinyAsrBackend {
        backend.initialize(mockStrContext(tmp.newFolder()), config(packDir(), language)).getOrThrow()
        return backend
    }

    // TASK-1409 B2-fix (rule 1): the decode marker is a NATIVE-CALL-SCOPED
    // section owned by the backend's wrapper, never a task-wide stamp.
    // Every assertion here reads the real RunHeartbeat store through the
    // harness Context.

    private fun markerKeys(): Pair<String?, String?> =
        (heartbeatPrefs.values["decode_backend"] as? String) to
            (heartbeatPrefs.values["decode_pack"] as? String)

    private fun markerCleared(): Boolean = markerKeys().second == null

    @Test
    fun `the load bracket stamps the pack and clears after the return`() = runBlocking {
        val dir = packDir()
        // The probe runs INSIDE the native load call (the JVM shape of
        // "died mid-load"): the marker must already name the pack.
        engine.loadProbe = {
            val (backend, pack) = markerKeys()
            backend == "tinyasr" && pack == dir.absolutePath
        }
        backend.initialize(markerContext, config(dir)) // the load bracket
        assertTrue("the probe inside the native load saw the marker", engine.loadProbeResult == true)
        assertEquals("load bracket wrote stamp+clear only", 2, heartbeatPrefs.writeCount)
        assertTrue("marker cleared after the load returned", markerCleared())
    }

    @Test
    fun `the decode bracket stamps during the native calls and clears after the return`() = runBlocking {
        val dir = packDir()
        heartbeatPrefs.writeCount = 0
        backend.initialize(markerContext, config(dir))
        heartbeatPrefs.writeCount = 0
        engine.parkInPush = CompletableDeferred()
        val job = launch { backend.transcribeAudio(FloatArray(16000 * 45), 16000, "") }
        withTimeout(10_000) { engine.enteredPush.await() }
        // INSIDE the native decode: the marker names THIS pack.
        val (backendId, pack) = markerKeys()
        assertEquals("tinyasr", backendId)
        assertEquals("marker names the decoding pack", dir.absolutePath, pack)
        engine.parkInPush?.complete(Unit)
        engine.parkInPush = null
        job.join()
        assertTrue("marker cleared after the decode returned", markerCleared())
    }

    @Test
    fun `a multi-piece decode writes the marker per call group, never per piece`() = runBlocking {
        // The tinylid detection bracket (2 writes) plus the decode
        // bracket (2 writes); the decode's push loop feeds pieces
        // INSIDE one bracket, so the count must not grow with length.
        heartbeatPrefs.writeCount = 0
        initialized()
        heartbeatPrefs.writeCount = 0
        // 75 s: three 30 s pieces through [decode]'s push loop.
        backend.transcribeAudio(FloatArray(16000 * 75), 16000, "").getOrThrow()
        assertEquals(
            "detection bracket + decode bracket, never one write per push",
            4, heartbeatPrefs.writeCount)
        heartbeatPrefs.writeCount = 0
        // 20 s: ONE piece. Same bracket count, or the marker is per-piece.
        backend.transcribeAudio(FloatArray(16000 * 20), 16000, "").getOrThrow()
        assertEquals("piece count must not change the write count", 4, heartbeatPrefs.writeCount)
    }

    @Test
    fun `an abort inside the decode finds the marker already naming the pack`() = runBlocking {
        // The panic=abort contract: NOTHING of the Kotlin caller runs
        // after the abort, so the only provable property is that the
        // marker is ALREADY in place when the native call executes.
        // The fake engine reads the store from inside pushChunk, the
        // closest JVM shape to "the process died mid-call".
        val dir = packDir()
        backend.initialize(markerContext, config(dir))
        engine.abortProbe = {
            val (backendId, pack) = markerKeys()
            backendId == "tinyasr" && pack == dir.absolutePath
        }
        backend.transcribeAudio(FloatArray(16000 * 45), 16000, "")
        assertTrue("the probe inside the native call saw the marker", engine.abortProbeResult == true)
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

    @Test
    fun `a below-threshold hearing only a set-aside pack covers refuses instead of decoding the default`() = runBlocking {
        // Code-review round (important): the among-installed detection
        // must HEAR the set-aside packs' languages too, or the refusal
        // the set-aside rule keys on is unreachable in production and
        // the note decodes in the loaded pack's default with a SUCCESS.
        val filesRoot = tmp.newFolder()
        val walkContext = mockStrContext(filesRoot)
        val walkPrefs = CountingPrefs()
        io.mockk.every { walkContext.getSharedPreferences(any<String>(), any<Int>()) } answers { walkPrefs }
        backend = TinyAsrBackend(CoroutineScope(Dispatchers.Default), walkContext, engine)
        val itDir = stageTinyasrPack(filesRoot, "en-es-it-pt")
        stageTinyasrPack(filesRoot, "fr-de")
        com.antivocale.app.transcription.TinyAsrPackQuarantine.quarantine(walkContext, itDir.absolutePath)
        backend.initialize(mockStrContext(filesRoot), config(packDir())).getOrThrow()
        // The loaded pack is Greek (the emulator shape): it covers NEITHER
        // the installed fr+de union NOR the set-aside en/es/it/pt pack.
        engine.languages = listOf("el")
        // Italian heard at 0.6: below the refusal line, covered only by
        // the SET-ASIDE pack.
        engine.detectAll = "it" to 0.6f
        engine.detectPack = "it" to 0.6f

        val failure = backend.transcribeAudio(FloatArray(16000 * 3), 16000, "").exceptionOrNull()
        assertTrue("the switchable refusal for the set-aside-only hearing, got $failure",
            failure is TranscriptionException.LanguageNotAvailable)
        assertEquals("it", (failure as TranscriptionException.LanguageNotAvailable).language)
        assertTrue(failure.belowThresholdVerdict)
        assertEquals(
            "tinylid heard over installed + set-aside, got '${engine.lastCandidates}'",
            setOf("fr", "de", "en", "es", "it", "pt"),
            engine.lastCandidates?.split(',')?.map { it.trim() }?.toSet())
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

    // ---- TASK-1409 B2-fix2 (rule B): the streak and the free bracket ----

    @Test
    fun `a successful decode clears the below-API-30 marker-death streak`() = runBlocking {
        val backend = initialized()
        // A half-pair from a previous death names THIS pack: one successful
        // decode between the two user swipes must reset it, or two kills
        // days apart set a healthy pack aside (the streak only ever died
        // at the cold-start sweep before this).
        heartbeatPrefs.values["marker_streak_dir"] = "/streak/pack"
        heartbeatPrefs.values["marker_streak"] = 1

        backend.transcribeAudio(FloatArray(16000 * 3), 16000, "").getOrThrow()

        org.junit.Assert.assertNull("the streak died with the decode",
            heartbeatPrefs.values["marker_streak_dir"])
        org.junit.Assert.assertNull(heartbeatPrefs.values["marker_streak"])
    }

    @Test
    fun `a failing engine free never escapes the drain`() = runBlocking {
        val backend = initialized()
        val dir = backend.getModelPath()!!
        var freed = 0
        // free() is a native call: a JNI-raised failure must die inside
        // the bracket, not kill the keep-alive drain thread. TASK-1409
        // close (review point 2): the free is also a MARKER section like
        // every other native call, so the marker must name the freed pack
        // while it runs and clear after the release. The release runs on
        // the app scope (/simplify round): the deferred hands the test the
        // barrier for the mid-free read, and the clear is polled after.
        var markerInsideFree: Pair<String?, String?>? = null
        val freeEntered = CompletableDeferred<Unit>()
        engine.freeHook = {
            freed++
            markerInsideFree = markerKeys()
            freeEntered.complete(Unit)
            throw UnsatisfiedLinkError("free blew up")
        }
        backend.unload()
        kotlinx.coroutines.withTimeout(2_000) { freeEntered.await() }
        org.junit.Assert.assertEquals("the free ran exactly once", 1, freed)
        org.junit.Assert.assertEquals("the marker named the freed pack inside the free",
            "tinyasr" to dir, markerInsideFree)
        kotlinx.coroutines.withTimeoutOrNull(2_000) {
            while (!markerCleared()) kotlinx.coroutines.delay(10)
        }
        org.junit.Assert.assertTrue("the marker cleared after the drain release",
            markerCleared())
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
        /** TASK-1409 B2-fix (rule 1): run INSIDE pushChunk (the closest
         * JVM shape to a panic=abort mid-call); the answer rides
         * [abortProbeResult] out, because a real abort runs no caller
         * code after it. */
        var abortProbe: (() -> Boolean)? = null
        var abortProbeResult: Boolean? = null
        /** The same probe for the load bracket's native call. */
        var loadProbe: (() -> Boolean)? = null
        var loadProbeResult: Boolean? = null
        /** TASK-1409 B2-fix2 (rule B): runs inside free() when set. */
        var freeHook: (() -> Unit)? = null

        override val available: Boolean = true

        override fun load(asrPath: String, vadPath: String): Boolean {
            calls += "load"
            loadProbeResult = loadProbe?.invoke()
            return !failLoad
        }

        override fun languages(): List<String> = languages

        override fun beginTranscription(language: String, beam: Int): String? {
            calls += "begin:$language"; return language
        }

        override fun pushChunk(pcm: FloatArray): List<TinyAsrEngine.Word>? {
            calls += "push"
            enteredPush.complete(Unit)
            abortProbeResult = abortProbe?.invoke()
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
            freeHook?.invoke()
        }

        override fun lastError(): String = "fake"
    }
}
