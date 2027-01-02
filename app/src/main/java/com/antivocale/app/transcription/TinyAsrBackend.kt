package com.antivocale.app.transcription

import android.content.Context
import android.util.Log
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.data.download.CatalogGunzip
import com.antivocale.app.data.download.CatalogModelValidator
import com.antivocale.app.di.ApplicationScope
import com.antivocale.app.util.NativeKeepAlive
import com.antivocale.app.service.RunHeartbeat
import com.antivocale.app.util.onFailureRethrowingCancel
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * TASK-1409: the TinyASR backend (Telegram's engine, source-built
 * libtinyasr through [TinyAsrNative]). The whistle shape (own engine,
 * process-global, single instance): keyed saved path, keep-alive idle
 * unload, epoch-guarded deferred reset.
 *
 * AUDIO: the engine windows long input itself (~2-3 MiB sliding
 * window), so [maxChunkDurationSeconds] is null and the orchestrator's
 * whole-file path hands the WHOLE clip; the backend then feeds it to
 * the bridge in [PUSH_SAMPLES] pieces with a cancellation check between
 * pieces (the 1408 note: an hour of audio in one uninterrupted call
 * could not be cancelled; per-piece mutex holds bound the wait to one
 * piece's decode).
 *
 * ONE transcription at a time: [transcribeMutex] serializes decodes on
 * this backend, and the bridge's begin-replaces-any-open-file rule is
 * the second wall (a stray concurrent begin would close the previous
 * file, whose next piece then fails cleanly in [TinyAsrEngine.lastError]
 * instead of touching a dangling pointer).
 *
 * LANGUAGE: one per recognition, chosen by [TinyAsrLanguageChoice]
 * (pin wins; auto runs tinylid twice, over every language it knows and
 * over the INSTALLED packs' union, ~40ms per run on 30s of speech,
 * measured in the tinylid header's cost note). The used language rides
 * the result like Whisper's, and an EMPTY decode is the typed
 * [TranscriptionException.EmptyTranscriptLanguageSuspect] (a wrong
 * language looks like silence to this engine, never "no speech").
 *
 * Threads: the app's preference ([BackendConfig.TinyAsrConfig.threads]);
 * no core pinning in this tranche (the header's recommendation stays a
 * follow-up).
 */
@Singleton
class TinyAsrBackend @Inject internal constructor(
    @ApplicationScope private val appScope: CoroutineScope,
    @dagger.hilt.android.qualifiers.ApplicationContext private val appContext: Context,
    private val engine: TinyAsrEngine,
) : TranscriptionBackend {

    /** The loaded pack DIR: the backend's residency identity (getModelPath). */
    /** TASK-1409 A3: written by load/unload outside the decode mutex; the
     *  gate/decode reads inside the bracket must observe the reset. */
    @Volatile private var packDir: String? = null

    /** Non-empty identity for the residency comparison: "auto" for detect. */
    /** TASK-1409 A3: see [packDir]; cleared and re-set beside it. */
    @Volatile private var languageIdentity: String = TranscriptionLanguagePolicy.PREF_AUTO

    /** The manager's bookkeeping hook, fired from unload (the sherpa shape). */
    @Volatile
    private var autoUnloadCallback: (() -> Unit)? = null

    /**
     * Bumped at every load ATTEMPT (the whistle discipline): a
     * drain-release captured at an older epoch is retired instead of
     * freeing the engine under a fresh load (unload -> immediate
     * re-initialize is the orchestrator's standard reload sequence).
     */
    private val loadEpoch = AtomicLong(0)

    /** ONE decode at a time: the engine holds one open transcription. */
    private val transcribeMutex = Mutex()

    /**
     * TASK-1409 B2-fix (rule 1): THE owner of the decode marker. The
     * engine is Rust with panic=abort: a defect inside ANY TinyASR native
     * call kills the PROCESS, so the only honest crash-attribution
     * evidence is a persistent marker written immediately BEFORE the
     * call and cleared immediately AFTER its return, around EVERY native
     * call group: the load bracket (pack load, lid load, threads, the
     * language-agreement gate), the tinylid detection bracket, and the
     * decode bracket (begin through the finally's close). One wrapper,
     * not a scatter: an abort INSIDE a call leaves the marker naming
     * {engine, pack} the call was executing (the cold-start set-aside
     * arm's input); a death BETWEEN calls or on ANOTHER engine finds the
     * marker cleared, so a sherpa speaker pass or a Gemma load running
     * after this backend's last call is never misattributed, and a
     * second note on a hot engine re-stamps through the same wrapper.
     * [packDir] null (never loaded) stamps nothing.
     *
     * Write cost: ONE stamp and ONE clear per call group, never per
     * audio piece. A whole-file decode is one bracket regardless of how
     * many [PUSH_SAMPLES] pieces the push loop feeds (the bracket
     * covers begin through finish), so a 2-hour note pays the same two
     * commit() writes as a 10-second one; a load pays two more. The
     * commit() (not apply()) is the B2 rule: panic=abort runs no
     * cleanup, so a queued write would be lost by exactly the crash the
     * stamp exists to evidence.
     *
     * Below API 30 the marker alone cannot separate an abort from a
     * user swipe (ApplicationExitInfo needs R): there the cold-start
     * arm demands TWO consecutive deaths with the marker naming the
     * SAME pack ([com.antivocale.app.transcription.TinyAsrPackQuarantine.noteMarkerDeathAtColdStart]).
     */
    private suspend fun <T> withNativeMarker(packDirAtCall: String?, block: suspend () -> T): T {
        if (packDirAtCall == null) return block()
        RunHeartbeat.stampDecodeIdentity(appContext, BuiltInBackendIds.TINYASR, packDirAtCall)
        try {
            return block()
        } finally {
            RunHeartbeat.clearDecodeIdentity(appContext)
        }
    }

    /**
     * ONE monitor for the instance lifetime (never nulled): workInFlight
     * stays truthful through the drain window, so isBusy cannot answer
     * false while a native decode is still in flight.
     */
    private val keepAlive = NativeKeepAlive(
        scope = appScope,
        tag = TAG,
        defaultTimeoutMinutes = PreferencesManager.DEFAULT_KEEP_ALIVE_TIMEOUT,
        // The sherpa shape: the idle fire runs the FULL unload (state
        // flip + callback + re-armable), not a bare reset.
        onIdleUnload = { runCatching { unload() } },
    )

    override val id: String = BuiltInBackendIds.TINYASR
    override val displayName: String = "TinyASR"
    override val supportsAudio: Boolean = true
    override val supportsText: Boolean = false

    /** Whole-clip: the engine windows past 30 s itself. */
    override val maxChunkDurationSeconds: Int? = null
    override val requiresVadAlignedChunking: Boolean = false
    override val transcribesWholeContainer: Boolean = false
    override val trimsDegenerateRepetition: Boolean = false

    override suspend fun initialize(context: Context, config: BackendConfig): Result<Unit> {
        val cfg = (config as? BackendConfig.TinyAsrConfig)
            ?: return Result.failure(IllegalArgumentException(
                "TinyAsrBackend requires BackendConfig.TinyAsrConfig (got ${config.javaClass.simpleName})"))
        val dir = File(cfg.asrPath).parent
            ?: return Result.failure(TranscriptionException.ModelLoadError(
                "TinyASR pack path has no directory: ${cfg.asrPath}"))
        if (!engine.available) {
            return Result.failure(TranscriptionException.ModelLoadError(
                "TinyASR engine unavailable on this ABI: " + engine.lastError()))
        }
        // The already-loaded guard (the sherpa shape): a redundant
        // initialize must not re-load the pack. TASK-1409 B1 (review): the
        // configured LANGUAGE is part of the identity (a same-dir initialize
        // under a different pin would silently keep decoding in the old
        // one; unreachable through today's orchestrator, which unloads on
        // languageMismatch first, but the guard must not lie).
        if (isReady() && packDir == dir &&
            languageIdentity == cfg.language.ifBlank { TranscriptionLanguagePolicy.PREF_AUTO }
        ) {
            return Result.success(Unit)
        }
        // TASK-1409 B1-fix (review rule 5): the residency claim dies BEFORE
        // the native load. A switch whose load fails after this point frees
        // the engine at drain while the old pack would still answer
        // isReady()/getModelPath, so a failed switch must leave the backend
        // honestly not-ready (the orchestrator's residency check reloads).
        packDir = null
        languageIdentity = TranscriptionLanguagePolicy.PREF_AUTO
        // TASK-1409 AC2: the pre-native gate. A damaged pack can load
        // and decode wrong text with no error (the 1408 spike), so the
        // UNPACKED bytes are pinned-checked BEFORE any engine call; a
        // typed corruption/missing verdict lets the orchestrator's heal
        // delete and re-offer the download.
        withContext(Dispatchers.IO) { gatePackBytes(cfg) }?.let { return it }
        return runCatching<Unit> {
            keepAlive.withWork {
                val epochAtLoad = loadEpoch.incrementAndGet()
                try {
                    // Code-review round: the marker brackets serialize on
                    // the decode mutex (the lid/decode brackets already
                    // hold it), so a concurrent load can never stamp its
                    // pack and clear the marker while another coroutine's
                    // decode is still inside its bracket (the wipe left a
                    // real in-call abort unattributed).
                    transcribeMutex.withLock {
                    withNativeMarker(dir) {
                    withContext(Dispatchers.IO) {
                        if (!engine.load(cfg.asrPath, cfg.vadPath)) {
                            throw TranscriptionException.ModelLoadError(
                                "TinyASR load failed: " + engine.lastError())
                        }
                        // The lid model ships with the pack and auto mode
                        // needs it; a pack whose lid cannot load is a
                        // broken install, not a degraded mode (the pin
                        // above already passed, so this is an engine
                        // refusal).
                        if (!engine.loadLanguageId(cfg.lidPath, cfg.vadPath)) {
                            throw TranscriptionException.ModelLoadError(
                                "TinyASR language-id load failed: " + engine.lastError())
                        }
                        engine.setThreads(cfg.threads)
                        // The TWO language-coverage sources must agree:
                        // the loader's pre-native pin check reads the
                        // catalog, the decode-time defense reads the
                        // engine; a drift between them would let one arm
                        // pass a pin the other refuses. Fail the load
                        // loudly instead (review nit: one-time assert).
                        gateLanguageAgreement(dir)
                    }
                    }
                    }
                } catch (t: Throwable) {
                    // TASK-1409 close (review point 2): the free this
                    // failure defers is a native call on the pack this
                    // load TRIED, so the drain brackets that pack.
                    requestGuardedResetAtDrain(epochAtLoad, dir)
                    throw t
                }
            }
            packDir = dir
            languageIdentity = cfg.language.ifBlank { TranscriptionLanguagePolicy.PREF_AUTO }
            keepAlive.start()
            Log.i(TAG, "loaded pack $dir threads=${cfg.threads}")
        }.onFailureRethrowingCancel()
    }

    override suspend fun transcribeAudio(
        samples: FloatArray,
        sampleRate: Int,
        prompt: String,
    ): Result<TranscriptionResult> = transcribeWithLanguage(samples, sampleRate, prompt, null)

    /**
     * TASK-1409 A2 (review): the per-file language contract. [decide] runs
     * the ONE per-file policy on the first group's samples and answers the
     * engine language (or the typed refusal, terminal for the whole file);
     * [transcribeGroup] decodes a group under the already-decided language
     * (no tinylid) and answers a BLANK success on an empty decode, the same
     * convention every other engine's blank group carries.
     */
    override val fileLanguageGate: TranscriptionBackend.FileLanguageGate =
        object : TranscriptionBackend.FileLanguageGate {
            override suspend fun decide(
                samples: FloatArray,
                sampleRate: Int,
            ): Result<String> = transcribeMutex.withLock {
                keepAlive.withWork {
                    // The owner discipline: readiness and the language
                    // identity read INSIDE the bracket (the whistle rule;
                    // an unload landing after these reads waits here).
                    if (packDir == null) {
                        return@withWork Result.failure(TranscriptionException.NotInitialized())
                    }
                    // TASK-1409 B2-fix2 (rule B): the pack dir is captured
                    // BESIDE the identity, before the dispatcher hop into
                    // the native section: unload() clears both fields
                    // without this mutex, so a read after the hop could
                    // observe the reset and stamp a marker for no pack (or
                    // none for a live call).
                    val callPackDir = packDir
                    val identity = languageIdentity
                    val decision = withContext(Dispatchers.IO) {
                        withNativeMarker(callPackDir) { chooseLanguage(samples, identity) }
                    }
                    when (decision) {
                        is TinyAsrLanguageChoice.Decision.NotAvailable ->
                            Result.failure(decision.toTypedException())
                        is TinyAsrLanguageChoice.Decision.Use -> Result.success(decision.language)
                    }
                }
            }

            override suspend fun transcribeGroup(
                samples: FloatArray,
                sampleRate: Int,
                prompt: String,
                decidedLanguage: String,
            ): Result<TranscriptionResult> =
                transcribeWithLanguage(samples, sampleRate, prompt, decidedLanguage)
        }

    /**
     * TASK-1409 B1-fix2 (/simplify round): the ONE Decision-to-exception
     * translation (both the gate and the per-call policy answered it in
     * lockstep before); the arm marker rides along under the same name as
     * the exception's field.
     */
    private fun TinyAsrLanguageChoice.Decision.NotAvailable.toTypedException() =
        TranscriptionException.LanguageNotAvailable(
            language, packLanguages, belowThresholdVerdict)

    /**
     * The ONE decode body behind [transcribeAudio] and the gate's
     * [fileLanguageGate]. [decidedLanguage] null = the per-call policy
     * (identity read beside the packDir check, the whistle rule; an empty
     * decode is the typed suspect); non-null = the file's decided language
     * (no tinylid; an empty decode is a blank success).
     */
    private suspend fun transcribeWithLanguage(
        samples: FloatArray,
        sampleRate: Int,
        prompt: String,
        decidedLanguage: String?,
    ): Result<TranscriptionResult> = transcribeMutex.withLock {
        keepAlive.withWork {
            // The owner discipline: the readiness gate and the language
            // read belong INSIDE the bracket (the whistle review's rule);
            // an unload landing after this read waits for THIS bracket.
            // The identity is captured HERE, before the dispatcher hops
            // below: unload() clears it without this mutex, and a read
            // after the hop could observe the reset (the whistle shape).
            if (packDir == null) {
                return@withWork Result.failure(TranscriptionException.NotInitialized())
            }
            // TASK-1409 B2-fix2 (rule B): the pack dir is captured TOGETHER
            // with the identity (the same unload race the identity's
            // capture documents) and handed down to the decode bracket, so
            // the marker stamps the pack THIS call started under even if an
            // unload resets the field mid-flight.
            val callPackDir = packDir
            val identity = languageIdentity
            val language: String
            if (decidedLanguage != null) {
                // The file's decision stands: no per-call policy, no tinylid.
                language = decidedLanguage
            } else {
                val decision = withContext(Dispatchers.IO) {
                    withNativeMarker(callPackDir) { chooseLanguage(samples, identity) }
                }
                language = when (decision) {
                    is TinyAsrLanguageChoice.Decision.NotAvailable ->
                        return@withWork Result.failure(decision.toTypedException())
                    is TinyAsrLanguageChoice.Decision.Use -> decision.language
                }
            }
            val words = withContext(Dispatchers.IO) { decode(samples, language, callPackDir) }
            return@withWork words.fold(
                onSuccess = { result ->
                    if (result.words.isEmpty()) {
                        if (decidedLanguage != null) {
                            // The language was decided per file: an empty
                            // group is a blank group like any other engine's,
                            // never the language-suspect error (A2 rule).
                            Result.success(TranscriptionResult(
                                text = "",
                                detectedLanguage = TranscriptionResult
                                    .normalizedDetectedLanguage(language)))
                        } else {
                            // Wrong language looks like silence to this
                            // engine: never report "no speech" (the 1408
                            // spike's rule).
                            Result.failure(TranscriptionException.EmptyTranscriptLanguageSuspect())
                        }
                    } else {
                        Log.i(TAG, "decoded ${samples.size / sampleRate}s lang=${result.language} " +
                            "words=${result.words.size}")
                        Result.success(TranscriptionResult(
                            text = result.words.joinToString(" ") { it.text }.trim(),
                            tokens = result.words.map {
                                TimedToken(
                                    text = it.text,
                                    startMs = (it.startSec * 1000).toLong(),
                                    endMs = (it.endSec * 1000).toLong())
                            },
                            // The used language on the row, through the ONE
                            // normalization every backend's chip flows
                            // through (the engine's own code is already
                            // bare; the normalizer keeps the contract).
                            detectedLanguage = TranscriptionResult
                                .normalizedDetectedLanguage(result.language),
                        ))
                    }
                },
                onFailure = { Result.failure(it) })
        }
    }

    override suspend fun generateText(prompt: String): Result<String> =
        Result.failure(UnsupportedOperationException("TinyASR is audio-only"))

    /** Residency by Kotlin state (a JNI isReady would block behind a decode). */
    override fun isReady(): Boolean = packDir != null

    override fun isAudioSupported(): Boolean = engine.available && isReady()

    override fun unload() {
        keepAlive.stop()
        // TASK-1409 close (review point 2): the pack is captured BEFORE
        // the reset below (unload used to zero it first, so the deferred
        // free ran with nothing to bracket).
        val dirAtUnload = packDir
        packDir = null
        languageIdentity = TranscriptionLanguagePolicy.PREF_AUTO
        // The engine is process-global and SINGLE: a deferred free from a
        // previous life must never destroy a FRESH load, and the free
        // itself closes any open transcription BEFORE the models (the
        // bridge's file-before-models rule).
        requestGuardedResetAtDrain(loadEpoch.get(), dirAtUnload)
        autoUnloadCallback?.invoke()
        Log.i(TAG, "unloaded")
    }

    override fun setOnAutoUnloadCallback(callback: (() -> Unit)?) {
        autoUnloadCallback = callback
    }

    override fun setKeepAliveTimeout(minutes: Int) {
        keepAlive.setTimeoutSystemSync(minutes)
    }

    override fun isBusy(): Boolean = keepAlive.workInFlightCount() > 0

    /** The pack DIR (the saved-path convention every surface assumes). */
    override fun getModelPath(): String? = packDir

    override fun getConfiguredLanguage(): String = languageIdentity

    /**
     * TASK-1409 (review): the loaded engine's language codes must match
     * the catalog variant's list (case-insensitive, order-free); the
     * typed pin refusal answers one coverage vocabulary either way.
     * Skipped for a dir naming no catalog variant (no claim to check).
     */
    private fun gateLanguageAgreement(dir: String) {
        val variant = BundledCatalog.byId(BuiltInBackendIds.TINYASR)
            ?.recognizedVariantForSavedPath(File(dir).absolutePath) ?: return
        val catalog = variant.languages
            .ifEmpty { BundledCatalog.byId(BuiltInBackendIds.TINYASR)?.languages.orEmpty() }
            .map { it.lowercase() }.toSet()
        val engineSet = engine.languages().map { it.lowercase() }.toSet()
        check(catalog == engineSet) {
            "TinyASR pack languages disagree with the catalog " +
                "(catalog=$catalog engine=$engineSet): the pin check and the " +
                "decode-time defense would answer different coverage"
        }
    }

    /**
     * TASK-1409 AC2: the pre-native content gate. The three config paths
     * must exist (typed missing verdict), the dir passes the shared
     * structural checks, and when the dir name matches a catalog variant
     * (every production load: the loader derives the paths from the
     * catalog) the UNPACKED bytes are pinned-checked before any engine
     * call. A dir name matching no variant hashes NOTHING (the sherpa
     * gate's convention for path-configured loads): structural checks
     * only.
     */
    private fun gatePackBytes(cfg: BackendConfig.TinyAsrConfig): Result<Unit>? {
        val d = File(cfg.asrPath).parentFile
        if (d == null || !d.isDirectory) {
            return Result.failure(TranscriptionException.MissingModelFiles(
                "pack dir gone: ${cfg.asrPath}"))
        }
        val missing = listOf("pack" to cfg.asrPath, "vad" to cfg.vadPath, "lid" to cfg.lidPath)
            .filter { !File(it.second).isFile }
            .map { it.first }
        if (missing.isNotEmpty()) {
            return Result.failure(TranscriptionException.MissingModelFiles(
                "missing pack files: ${missing.joinToString()}"))
        }
        // The strict dirName lookup (the TASK-1384 twin the registry and
        // isValidModelDir use): an unrecognized dir claims no variant, so
        // no pins hash (the sherpa gate's convention for path loads).
        val variant = BundledCatalog.byId(BuiltInBackendIds.TINYASR)
            ?.recognizedVariantForSavedPath(d.absolutePath)
        // A gunzip target carries exactly ONE sha by construction (no
        // history), so the single-sha adapter is the correct gate here
        // (its KDoc warns CATALOG file pins, which must compose the
        // healed acceptance sets instead).
        val pins = variant?.let { v ->
            CatalogGunzip.targets(v).associate { (_, target) -> target.name to target.sha256 }
        } ?: emptyMap()
        val verdict = ModelDirIntegrity.split(ModelDirIntegrity.verify(d, pins))
        if (verdict.anyFailure) {
            // The shared readability semantics (the TASK-482 rule): an
            // unreadable dir is a transient IO failure, never corruption,
            // so it never routes into a heal that deletes files.
            return Result.failure(
                if (verdict.unreadable.isNotEmpty()) TranscriptionException.UnreadableModelLoad(
                    "pack dir unreadable: " +
                        verdict.unreadable.joinToString { it.reason })
                else TranscriptionException.CorruptModelFiles(
                    verdict.corrupt.joinToString { "${it.file.name}: ${it.reason}" }))
        }
        return null
    }

    /**
     * The measured language policy, on the IO dispatcher (two tinylid runs
     * in auto). TASK-1409 B1-fix (review rule 3): the second run's
     * candidates are the languages of EVERY INSTALLED pack (a stats-only
     * disk walk of the installed-union helper, measured on the host JVM at
     * a 133-148 us median with three packs and 621-645 us with all 38
     * variants installed, TASK-1415 two-run medians; not measured on the
     * phone; beside tinylid's own ~40 ms per run), so below the confidence
     * threshold a language another
     * installed pack covers becomes the switchable refusal instead of a
     * wrong-language decode inside the loaded pack. runCatching keeps the
     * decision total on an unreadable filesDir (the empty union degrades
     * to the loaded pack's own codes, the B1 shape).
     */
    private fun chooseLanguage(
        samples: FloatArray,
        // TASK-1409 A2 (review): the identity is a PARAMETER, captured by
        // the caller beside the packDir check inside the bracket (unload()
        // clears the field without this mutex; a read after the dispatcher
        // hop could observe the reset).
        languageIdentity: String,
    ): TinyAsrLanguageChoice.Decision {
        val pack = engine.languages()
        // The pin is the raw identity minus the auto sentinel (no engine
        // mapping happens for this backend, so the identity IS the pin).
        val pinned = languageIdentity.takeIf { it != TranscriptionLanguagePolicy.PREF_AUTO }
        if (pinned != null) {
            // Design point 1: the pin wins and tinylid never runs.
            return TinyAsrLanguageChoice.choose(pinned, pack, null, null, pack)
        }
        // tinylid hears only the first 30 s of SPEECH and its header says
        // "a minute from the start of a recording is enough": capping the
        // input keeps the JNI boundary copy bounded on hour-long clips
        // (the whole-array churn this tranche exists to remove) and stops
        // the VAD walking minutes of leading silence.
        val lidInput = if (samples.size > LID_SAMPLES) {
            samples.copyOfRange(0, LID_SAMPLES)
        } else {
            samples
        }
        val installed = runCatching {
            SherpaModelManager.tinyasrInstalledLanguages(appContext).toList()
        }.getOrDefault(emptyList())
        val setAside = runCatching {
            SherpaModelManager.tinyasrSetAsideLanguages(appContext)
        }.getOrDefault(emptySet())
        // Code-review round (important): tinylid answers only INSIDE the
        // candidate list it is handed, so the among-installed detection
        // must hear the set-aside packs' languages too, or a below-
        // threshold verdict could never NAME one and the set-aside
        // refusal would be unreachable in production (the pure test
        // hand-fed a verdict the restricted run cannot produce). The
        // COVERAGE vocabulary below stays the non-quarantined union: a
        // set-aside-only hearing routes to the refusal, never to a load.
        val detectionCandidates = (installed + setAside).distinct()
            .ifEmpty { pack }
        return TinyAsrLanguageChoice.choose(
            pinned = null,
            packLanguages = pack,
            detectedEveryLanguage = engine.detectLanguage(lidInput, ""),
            detectedAmongInstalled = engine.detectLanguage(
                lidInput, detectionCandidates.joinToString(",")),
            installedLanguages = installed.ifEmpty { pack },
            setAsideLanguages = setAside,
        )
    }

    /**
     * The piecewise decode: begin, [PUSH_SAMPLES] pieces with a
     * cancellation check between them, finish; the finally ALWAYS closes
     * the transcription (a cancelled or failed decode leaves no open
     * file for the next one to trip on).
     *
     * TASK-1409 B2-fix2 (rule B): [packDirAtCall] is the caller's
     * pre-section capture (unload can reset the field without the decode
     * mutex), and a SUCCESSFUL decode clears the below-API-30
     * marker-death streak: two user swipes days apart must not
     * accumulate into a set-aside of a healthy pack, and a decode that
     * completed between them is the proof the pack was serving fine (the
     * cold-start sweep alone could wipe the streak only at the next
     * cold start, when the second swipe's half-pair was already armed).
     */
    private suspend fun decode(
        samples: FloatArray,
        language: String,
        packDirAtCall: String?,
    ): Result<DecodeOutcome> = withNativeMarker(packDirAtCall) {
        try {
        withContext(Dispatchers.IO) {
            val fileLanguage = engine.beginTranscription(language, BEAM)
                ?: return@withContext Result.failure<DecodeOutcome>(
                    TranscriptionException.NativeError(
                        "TinyASR begin failed: " + engine.lastError()))
            val words = mutableListOf<TinyAsrEngine.Word>()
            var off = 0
            while (off < samples.size) {
                val end = minOf(off + PUSH_SAMPLES, samples.size)
                val pushed = engine.pushChunk(samples.copyOfRange(off, end))
                    ?: return@withContext Result.failure<DecodeOutcome>(
                        TranscriptionException.NativeError(
                            "TinyASR decode failed: " + engine.lastError()))
                words += pushed
                off = end
                // The cancellation point: one piece's decode is the bound.
                currentCoroutineContext().ensureActive()
            }
            words += engine.finishTranscription()
                ?: return@withContext Result.failure<DecodeOutcome>(
                    TranscriptionException.NativeError(
                        "TinyASR finish failed: " + engine.lastError()))
            TinyAsrPackQuarantine.clearMarkerStreak(appContext)
            Result.success(DecodeOutcome(words, fileLanguage))
        }
        } finally {
            withContext(Dispatchers.IO + NonCancellable) {
                engine.closeTranscription()
            }
        }
    }

    private data class DecodeOutcome(
        val words: List<TinyAsrEngine.Word>,
        val language: String,
    )

    /**
     * The ONE guarded deferred reset: a release captured at epoch X frees
     * the engine only while X is still the current load generation (the
     * whistle discipline; the bridge closes any open transcription
     * before the models). TASK-1409 B2-fix2 (rule B): the free itself is
     * a native call, so it rides inside a bracket like every other one;
     * a JNI-raised failure must not kill the keep-alive drain. TASK-1409
     * close (review point 2): the bracket names the pack the free
     * unloads ([packDirAtCall], captured by the callers before any state
     * reset), so an abort inside the free leaves the marker attributing
     * the death to {engine, pack}. /simplify round: the release
     * TRAMPOLINES onto the app scope instead of running under the
     * keep-alive monitor: a deferred drain fires inside endWork, which
     * the decode path runs INSIDE the decode mutex, so waiting for the
     * mutex there would self-deadlock (and the request was already
     * dequeued: the free would be silently dropped). Off the monitor the
     * release takes the mutex like every marker section and re-checks
     * the epoch under it.
     */
    private fun requestGuardedResetAtDrain(capturedEpoch: Long, packDirAtCall: String?) {
        keepAlive.requestDrainRelease {
            appScope.launch(Dispatchers.IO) {
                transcribeMutex.withLock {
                    // Re-checked UNDER the mutex: a fresh load that won it
                    // first owns the engine (its epoch increment already
                    // happened) and its own lifecycle frees it.
                    if (loadEpoch.get() != capturedEpoch) return@withLock
                    withNativeMarker(packDirAtCall) {
                        runCatching { engine.free() }
                            .onFailure { Log.w(TAG, "TinyASR engine free failed", it) }
                    }
                }
            }
        }
    }

    private companion object {
        const val TAG = "TinyAsrBackend"
        /** The engine's own default beam (quality; the 1408 phone probe:
         * beam 4 is 1.70s vs beam 1's 1.31s for 81s of audio). */
        const val BEAM = 4
        /** 30 s of 16 kHz mono float per piece: the header's chunk cadence. */
        const val PUSH_SAMPLES = 16000 * 30
        /** The lid input cap: the first minute covers the 30 s of speech
         * tinylid actually hears (its header's own guidance). */
        const val LID_SAMPLES = 16000 * 60
    }
}
