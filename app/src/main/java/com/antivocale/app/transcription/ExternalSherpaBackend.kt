package com.antivocale.app.transcription

import android.content.Context
import android.util.Log
import com.antivocale.app.data.ExternalModelRecord
import com.antivocale.app.data.ModelFamily
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineStream
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.util.CrashReporter
import com.antivocale.app.util.NativeKeepAlive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The single configurable engine for imported external models (spec: external models
 * platform v2a). One [ExternalModelRecord] is configured per [initialize] via
 * [BackendConfig.ExternalConfig]; file names and the sherpa model config come
 * from [ModelFamilySupport.forFamily] (the per-family table the importer also
 * uses, so the two cannot drift).
 *
 * Identity contract: [id] returns the placeholder "external" before the first
 * successful initialize and after [unload]; the backend manager routes the
 * "external:" prefix to this singleton and never registers it under the placeholder,
 * so no consumer can address a half-configured engine. The [configureForTest]
 * seam writes the full snapshot, so through it [id] reflects the configured
 * record; the seam has no production caller.
 */
@Singleton
class ExternalSherpaBackend @Inject constructor(
    /** TASK-994: the personal dictionary, for transducer-family biasing
     *  when the imported model ships a bpe.vocab (Daniel's Fritter does). */
    private val preferences: PreferencesManager,
) : TranscriptionBackend {

    companion object {
        private const val TAG = "ExternalSherpaBackend"
        private const val PLACEHOLDER_ID = "external"

        /** TASK-1143: the pre-init / post-unload snapshot (placeholder identity, no family, no cap). */
        private val UNCONFIGURED = Configured(
            id = PLACEHOLDER_ID,
            family = null,
            streaming = false,
            chunkCapSeconds = null,
            lowercaseOutput = false,
        )

        /** TASK-1143: the ONE record-to-snapshot derivation, shared by both
         *  initialize arms and the test seam so the derived fields cannot
         *  drift from each other. */
        private fun configuredFrom(record: ExternalModelRecord) = Configured(
            id = record.backendId,
            family = record.family,
            streaming = record.streaming,
            chunkCapSeconds = familyChunkCapSeconds(record),
            lowercaseOutput = isLowercaseOutput(record),
        )

        /**
         * Mel-band count the streaming arm's FeatureConfig carries: the family
         * table's answer ([ModelFamilySupport.featureDim]), single definition
         * shared with the offline arm so the two config paths cannot drift
         * (TASK-1119; the streaming arm used to hardcode 80).
         */
        internal fun streamingFeatureDim(family: ModelFamily): Int =
            ModelFamilySupport.forFamily(family).featureDim

        /**
         * TASK-1082 note iii (the M2 handoff, verified 2026-12-09): a catalog
         * entry may TIGHTEN its family's chunk cap via the record option
         * [ModelFamilySupport.OPTION_CHUNK_SECONDS] (the GigaAM Multilingual
         * e2e exports carry a 30s training window; the offline TRANSDUCER
         * family default is Parakeet's 60). The override can only lower or
         * match the family value, never raise it, and an unparseable value is
         * ignored: the entry states a constraint, the family stays the
         * ceiling.
         */
        fun familyChunkCapSeconds(record: ExternalModelRecord): Int? {
            val familyCap = familyChunkCapSeconds(record.family, record.streaming)
            val declared = record.options[ModelFamilySupport.OPTION_CHUNK_SECONDS]
                ?.trim()?.toIntOrNull()?.takeIf { it > 0 } ?: return familyCap
            return minOf(familyCap ?: declared, declared)
        }

        /**
         * Family-declared chunk cap (TASK-402 whisper 30s, TASK-408 canary 10s).
         * TASK-1118: every family now carries a cap keyed on the record's
         * streaming flag (the importer's persisted boolean drives family
         * selection at request time, so the lookup must key on it too; the
         * parameter is deliberately NOT defaulted, a two-value key a caller
         * may not silently drop). Shared by the engine property and the
         * backend manager's cold gate query (TASK-432) so a record's
         * predicted path can never drift from the loaded engine's behavior.
         *
         * The catalog-mirror numbers, one home (simplify round): offline
         * TRANSDUCER 60 mirrors the built-in Parakeet entry (models_catalog.json
         * id "sherpa-onnx", flags.chunkDurationSeconds 60), the precedent the
         * old null else-branch silently departed from; CTC 30 mirrors the
         * built-in GigaAM v3 (id "gigaam", pinned by BundledModelCatalogTest);
         * SENSE_VOICE and DOLPHIN take the same conservative 30s single-pass
         * band; a streaming-flagged TRANSDUCER routes through
         * [routesStreamingArm] and mirrors the built-in online entry
         * (id "nemotron-streaming"), which carries NO chunkDurationSeconds
         * flag: the built-in streaming arm takes the whole clip in one
         * streaming pass, so the external arm mirrors null rather than
         * inventing an offline-style number.
         */
        fun familyChunkCapSeconds(family: ModelFamily, streaming: Boolean): Int? {
            // TASK-1118 CORRECTION (2026-12-08 device proof, fable review):
            // a streaming TRANSDUCER has no TOTAL-duration ceiling, but the
            // streaming pipeline IS chunked. Returning null here made the
            // orchestrator read "no chunk capability" and fall back to the
            // whole-file path, whose heap ceiling refused audio past ~17
            // minutes (the 40-minute streaming EN zipformer rejection on
            // device). 30 is the conservative batching granularity (more
            // chunks means more fixed-position seams; an online recognizer's
            // memory does not grow with chunk length); the orchestrator's
            // TranscriptionMemoryPolicy tightens it at request time.
            if (routesStreamingArm(family, streaming)) return 30
            return when (family) {
                ModelFamily.TRANSDUCER -> 60
                // TASK-718: 29, under sherpa's whisper decode cap (2950 frames =
                // 29.5s); a 30s window silently drops its final ~0.48s, and this
                // path appends a 1s pad per chunk on top (the 31s case).
                ModelFamily.WHISPER -> 29
                ModelFamily.CANARY -> 10
                // Moonshine (GH #89, TASK-621 closed as moot): the 8s cap
                // existed for the 2026-02-27 v2 .ort exports' 384-frame ceiling,
                // which was SHERPA'S mask-length bug (k2-fsa/sherpa-onnx#3975,
                // fix PR #3976 merged 2026-09-22), not a model defect. The pin
                // is now v2.0.0, which carries the fix (verified at the tag in
                // offline-moonshine-model-v2.cc) and empirically on the harness
                // (2026-10-24, recorded in eval/smallclass/RESULTS.md): uk_008
                // (20.4s, the 3976 verification clip) and 21s/30s tiled probes
                // decode to full text in ONE uncapped pass where wheel 1.13.8
                // returned empty. The post-fix graphs are contract-correct at
                // any length (the moonshine impl feeds all frames; no
                // whisper-style decode cap on this path), so the whisper-class
                // 30s window applies as TASK-621 prescribed. If a v3 shape
                // arrives, re-measure.
                ModelFamily.MOONSHINE -> 30
                ModelFamily.CTC, ModelFamily.SENSE_VOICE, ModelFamily.DOLPHIN -> 30
            }
        }

        /**
         * TASK-1118: the ONE streaming-arm routing key. initialize builds the
         * OnlineRecognizer exactly when this answers true, transcribeAudio
         * dispatches on the recognizer field, and the cap table keys its
         * streaming-null arm on it. initialize's TRANSDUCER rejection gate
         * keeps the LITERAL family check deliberately (code review
         * 2026-12-07): it is a defensive echo of the import-time rule, and
         * widening this predicate to a new streaming family must not
         * silently flip that rejection gate with it.
         */
        internal fun routesStreamingArm(family: ModelFamily, streaming: Boolean): Boolean =
            streaming && family == ModelFamily.TRANSDUCER

        /** TASK-719: option consumed, "true"/"1" enable (the sensevoice.itn
         *  convention for boolean options). */
        fun isLowercaseOutput(record: ExternalModelRecord): Boolean =
            record.options[ModelFamilySupport.OPTION_LOWERCASE_OUTPUT]
                ?.let { it == "true" || it == "1" } == true

        /**
         * Locale.ROOT deliberately: lowercase() with the default locale is
         * wrong under Turkish/Azerbaijani locales (dotless-i), and the flag
         * describes MODEL output, never the user's locale.
         */
        fun applyTextCase(text: String, lowercase: Boolean): String =
            if (lowercase) text.lowercase(java.util.Locale.ROOT) else text

        /** The token channel of the SAME transform (review round: tokens are a
         *  second output surface; the cue pipeline and empty-chunk recovery
         *  rebuild text from them, and SentenceCueBuilder.alignToText demands
         *  exact char equality, so text and tokens must share one case). */
        fun casedTokens(tokens: Array<String>, lowercase: Boolean): Array<String> =
            if (!lowercase) tokens else Array(tokens.size) { applyTextCase(tokens[it], true) }

        /** CANARY (TASK-408) degrades past ~10s (superlinear decode plus
         *  repetition) and alone demands VAD-aligned cuts: fixed-position cuts
         *  leave half its chunks decoding empty. */
        fun familyForcesVadAlignedChunking(family: ModelFamily): Boolean =
            family == ModelFamily.CANARY

        /** TASK-816: the whisper family's loop-guard key, ONE home shared by
         *  the capability property and the transcribe-time snapshot capture
         *  (the [familyForcesVadAlignedChunking] shape) so the gate cannot
         *  drift between its two readers. */
        private fun familyTrimsDegenerateRepetition(family: ModelFamily?): Boolean =
            family == ModelFamily.WHISPER
    }

    /**
     * TASK-1143: the ONE record-derived config snapshot. Everything the loaded
     * [ExternalModelRecord] implies (identity, family, streaming routing,
     * effective chunk cap, text-case policy) lands here together, written by a
     * single assignment at each boundary (both [initialize] arms,
     * [configureForTest], and unload's [releaseBackendState]), so a concurrent
     * reader can never observe a half-configured snapshot: the per-field
     * @Volatile scalars this replaces could pair e.g. a reset streaming flag
     * with the stale streaming cap mid-unload. Membership rule: a PURE
     * function of the record belongs in [configuredFrom]; anything needing
     * environment state (the dictionary-gated biasing arming, the language
     * pin derived from modelConfig) stays a sibling field. The next
     * record-derived flag then costs one field here plus one line there, not
     * another synchronized edit at every boundary.
     *
     * The streaming flag is snapshot state, deliberately NOT a recognizer
     * probe: unload nulls the recognizer fields BEFORE this snapshot resets.
     * Nothing reads it yet (routing dispatches on the recognizer fields and
     * the cap folds the flag at derivation time); it rides as paired state
     * for the next streaming-keyed consumer.
     */
    private data class Configured(
        val id: String,
        val family: ModelFamily?,
        val streaming: Boolean,
        /** The record's effective cap (the family ceiling; an entry override may only lower it); see [familyChunkCapSeconds]. */
        val chunkCapSeconds: Int?,
        /** TASK-719: the record's text.lowercase option (models trained on
         *  uppercase labels, e.g. the Vietnamese zipformer, otherwise ship
         *  shouting-case transcripts). Read once at init; applied at the result
         *  boundary so every downstream surface (History, exports,
         *  notifications, auto-copy) sees the lowered text with no per-site
         *  edits. */
        val lowercaseOutput: Boolean,
    )

    @Volatile private var configured: Configured = UNCONFIGURED

    override val id: String get() = configured.id

    /** TASK-1007: streaming biasing gate (vocab presence at construction, the
     *  SherpaBackend.initOnline shape); the per-request hotwords read THIS,
     *  never a fresh file stat (hotwords on a recognizer built without
     *  bpeVocab is the native exit-255 class). */
    @Volatile private var streamingBiasingArmed = false

    /** The loaded external record's family, for memory-policy dispatch (TASK-475). */
    val memoryFamily: ModelFamily? get() = configured.family

    /** Test seam: configures the snapshot without the full native init path. */
    @androidx.annotation.VisibleForTesting
    fun configureForTest(record: ExternalModelRecord) {
        configured = configuredFrom(record)
    }

    override val displayName: String get() = "External model"
    override val supportsAudio: Boolean = true
    override val supportsText: Boolean = false

    override val maxChunkDurationSeconds: Int?
        get() = configured.chunkCapSeconds

    override val requiresVadAlignedChunking: Boolean
        get() = configured.family?.let(::familyForcesVadAlignedChunking) == true

    /** TASK-816: the whisper family's loop guard (see SherpaBackend's twin). */
    override val trimsDegenerateRepetition: Boolean
        get() = familyTrimsDegenerateRepetition(configured.family)

    // @Volatile: a concurrent transcribeAudio on another thread must not read a stale
    // null recognizer after initialize completes (the unload-during-transcription window
    // is inherited from the sibling backends and unchanged).
    @Volatile private var recognizer: OfflineRecognizer? = null
    /** TASK-368: set for streaming records (zipformer transducers); decoded batch-wise. */
    @Volatile private var onlineRecognizer: OnlineRecognizer? = null
    private var modelDir: String? = null
    @Volatile private var isInitialized = false

    /** Idle-unload timer, same rationale as SherpaBackend (TASK-344 / issue #42). */
    private val keepAliveScope =
        // Deliberately hand-built (its Job must be cancellable independently of
        // the shared @ApplicationScope), but carries the CrashReporter handler
        // like every process-lifetime scope (code review 2026-09-03: the keep-alive
        // timer body is uncaught otherwise, and OOM/kill investigations lost these
        // reports). Never cancelled: the timer Job is, resetKeepAliveTimer().
        CoroutineScope(SupervisorJob() + Dispatchers.Default + CrashReporter.handler)
    private val keepAlive = NativeKeepAlive(
        scope = keepAliveScope,
        tag = TAG,
        defaultTimeoutMinutes = PreferencesManager.DEFAULT_KEEP_ALIVE_TIMEOUT,
        onIdleUnload = { runCatching { unload() } },
    )
    private val onAutoUnloadCallback = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>(null)

    /** TASK-462: the language the warm engine was configured with ("" when
     *  detection), for the residency check a preference change triggers. */
    override fun getConfiguredLanguage(): String = configuredLanguage

    private var configuredLanguage: String = ""

    override suspend fun initialize(context: Context, config: BackendConfig): Result<Unit> {
        val externalConfig = config as? BackendConfig.ExternalConfig
            ?: return Result.failure(IllegalArgumentException(
                "Invalid config type for ExternalSherpaBackend (expected ExternalConfig)"))

        if (isInitialized) {
            Log.w(TAG, "Already initialized as ${configured.id}, returning success")
            return Result.success(Unit)
        }

        val record = externalConfig.record
        val dir = File(record.dir)
        if (!dir.exists() || !dir.isDirectory) {
            return Result.failure(TranscriptionException.ModelLoadError("directory not found: ${record.dir}"))
        }

        // Pre-native validation (inside IO dispatcher): sherpa-onnx calls exit(255)
        // when the family's model file is missing critical metadata, killing the app silently.
        val support = ModelFamilySupport.forFamily(record.family)
        return withContext(Dispatchers.IO) {
            // record.files.keys: the canonical names the import wrote (the
            // generation truth), re-verified against the directory itself so
            // a deleted file still fails loudly.
            val missing = support.requiredRolesFor(record.files.keys.toList())
                .filterNot { File(dir, it).exists() }
            if (missing.isNotEmpty()) {
                return@withContext Result.failure(TranscriptionException.ModelLoadError(
                    "missing files in ${record.dir}: $missing"))
            }

            // Family validation shared with the importer (single definition):
            // [ModelFamilySupport.metadataKeys] plus value-aware discriminators.
            val metadataFile = File(dir, support.metadataFileRole())
            val (missingMeta, metadataValue) = SherpaBackend.missingOnnxMetadataAndValue(
                metadataFile, support.metadataKeys(record.modelType), support.valueMetadataKey())
            if (missingMeta.isNotEmpty()) {
                Log.e(TAG, "${support.metadataFileRole()} missing required ONNX metadata: $missingMeta")
                val guidance = support.metadataFailureGuidance()?.let { " $it." } ?: ""
                return@withContext Result.failure(TranscriptionException.ModelLoadError(
                    "model file is missing required metadata ($missingMeta). " +
                        "The model may be corrupt, an incompatible export, or the wrong family." +
                        guidance + " Try re-importing it or correcting its family."))
            }
            try {
                support.validateImportedModel(metadataValue)
            } catch (e: IllegalArgumentException) {
                Log.e(TAG, "Family validation failed for ${record.backendId}: ${e.message}")
                return@withContext Result.failure(TranscriptionException.ModelLoadError(
                    "family validation failed for ${record.backendId}: ${e.message ?: "no detail provided"}", e))
            }

            // TASK-304/482: the ONE shared load gate before the native
            // recognizer is constructed: structural header/magic/size checks
            // for every file (milliseconds, ~10 8-byte reads) plus the
            // import-time SHA pins (server pin or trust-on-first-use). The
            // structural half alone cannot see corruption AFTER import that
            // keeps a valid ONNX first byte (rewritten graph,
            // truncated-then-refilled); the pin catches it before the native
            // loader aborts (the GH #88 death class, on the import path).
            // The verdict is typed ExternalModelCorruptFiles: there is no
            // catalog re-download for an import, so the orchestrator's
            // CorruptModelFiles heal must not fire (delete + re-import from
            // the Models tab is the external heal). ACCEPTED COST: the first
            // load of each process hashes the whole import (1-2 s/GB,
            // matching the built-in path's TASK-479 behavior); re-initializes
            // then cost nothing (verdicts cached per path, stats and pin). A
            // persisted marker sidecar was weighed and rejected: it widens
            // the stale-verdict window across boots and lives in dirs the
            // completeness layer and orphan cleaner watch.
            val integrityFailures = ModelDirIntegrity.verify(
                dir, record.files.mapValues { it.value.sha256 })
            // TASK-482 review: a READ failure is not corruption - the same
            // split the built-in path uses (ModelDirIntegrity.split), so a
            // transient IO error must not tell the user to re-import a
            // healthy model, and the two backends cannot diverge on the
            // readability semantics.
            val gateVerdict = ModelDirIntegrity.split(integrityFailures)
            if (gateVerdict.unreadable.isNotEmpty()) {
                Log.e(TAG, "External model files unreadable for ${record.backendId}: " +
                    gateVerdict.unreadable.joinToString { "${it.file.name} (${it.reason})" })
                return@withContext Result.failure(TranscriptionException.ModelLoadError(
                    "could not read the model files: " +
                        gateVerdict.unreadable.joinToString { "${it.file.name} (${it.reason})" }))
            }
            val corrupt = gateVerdict.corrupt
            if (corrupt.isNotEmpty()) {
                Log.e(TAG, "Integrity gate failed for ${record.backendId}: " +
                    corrupt.joinToString { "${it.file.name} (${it.reason})" })
                // The reasons ride the detail (what the logcat/Tasker surfaces
                // print from error.message); the localized re-import advice
                // lives in the orchestrator's message mapping.
                return@withContext Result.failure(TranscriptionException.ExternalModelCorruptFiles(
                    "corrupted model files (re-import from the Models tab): " +
                        corrupt.joinToString { "${it.file.name} (${it.reason})" }))
            }

            // TASK-720 load-time echo of the importer's streaming-flag check:
            // records persisted before the check still get the mismatch named
            // instead of the native abort.
            ModelFamilySupport.forFamily(record.family)
                .streamingFlagMismatch(File(record.dir, SherpaBackend.CANONICAL_ENCODER), record.streaming)
                ?.let { return@withContext Result.failure(TranscriptionException.ModelLoadError(it)) }
            // TASK-368: streaming records build the OnlineRecognizer instead. The
            // family restriction was already enforced at import (entry-JSON choke
            // point); this is the defensive second gate before the native load.
            if (record.streaming && record.family != ModelFamily.TRANSDUCER) {
                return@withContext Result.failure(TranscriptionException.ModelLoadError(
                    "streaming is only supported for TRANSDUCER imports (${record.backendId})"))
            }

            try {
                if (record.streaming) {
                    val transducerConfig = OnlineTransducerModelConfig(
                        encoder = "${record.dir}/${SherpaBackend.CANONICAL_ENCODER}",
                        decoder = "${record.dir}/${SherpaBackend.CANONICAL_DECODER}",
                        joiner = "${record.dir}/${SherpaBackend.CANONICAL_JOINER}",
                    )
                    // TASK-1007: the SherpaBackend.initOnline biasing shape.
                    // The vocab lands via the entry's supplements (the
                    // BiasingVocabSupplement external lane) or rides the
                    // import's files (the Fritter lane); either way its
                    // presence at construction arms the engine.
                    val streamingVocab = java.io.File(record.dir, com.antivocale.app.data.BIASING_VOCAB_FILE)
                    // Dictionary-gated like the offline arm (biasingCsv != null):
                    // a vocab without terms would beam every decode for nothing.
                    streamingBiasingArmed = streamingVocab.isFile &&
                        PersonalDictionary.promptTerms(preferences.keywordBiasing.first()) != null
                    if (streamingBiasingArmed) {
                        Log.i(TAG, "External streaming biasing armed (${configured.id}): vocab=${streamingVocab.name}")
                    }
                    val onlineConfig = OnlineRecognizerConfig(
                        modelConfig = OnlineModelConfig(
                            transducer = transducerConfig,
                            tokens = "${record.dir}/${SherpaBackend.CANONICAL_TOKENS}",
                            bpeVocab = if (streamingBiasingArmed) streamingVocab.absolutePath else "",
                            modelingUnit = if (streamingBiasingArmed) "bpe" else "",
                            numThreads = externalConfig.numThreads,
                            debug = false,
                            provider = externalConfig.provider,
                            // Streaming externals are NeMo EncDec exports: the
                            // encoder DOES carry model_type (and chunk_shift,
                            // the gate's NeMo discriminator), but the ONLINE
                            // loader wants no modelType: "" (Nemotron pattern).
                            modelType = "",
                        ),
                        // TASK-1119: table-derived like the offline arm (the
                        // streaming families ship 80 today, but a future
                        // non-80 streaming family must not inherit a stale
                        // literal; a wrong dim fails the native load or
                        // decodes garbage).
                        featConfig = FeatureConfig(sampleRate = 16000, featureDim = streamingFeatureDim(record.family)),
                        // TASK-874: UNARMED stays deliberately GREEDY (the
                        // desktop A/B measured the bundled Nemotron artifact
                        // only; flipping unmeasured user imports to beam is a
                        // per-family measurement, not a free ride). ARMED must
                        // switch to beam: the native greedy branch never
                        // constructs the bpe encoder (only the beam branch
                        // does), so hotwords on a greedy+vocab recognizer is
                        // a NULL-deref SIGSEGV inside createStream (TASK-1011,
                        // the tombstone puts the fault at bpe_encoder->Encode).
                        decodingMethod = if (streamingBiasingArmed) SherpaBackend.STREAMING_DECODING_METHOD else "greedy_search",
                        maxActivePaths = if (streamingBiasingArmed) SherpaBackend.STREAMING_MAX_ACTIVE_PATHS else 1,
                        hotwordsScore = if (streamingBiasingArmed) preferences.biasingScore.first() else 0f,
                    )
                    onlineRecognizer = OnlineRecognizer(config = onlineConfig)
                    modelDir = record.dir
                    configured = configuredFrom(record)
                    // Streaming externals do not condition on language: the
                    // residency answer is "auto" (review: leaving the
                    // previous model's pin here reloaded the engine forever).
                    configuredLanguage = "auto"
                    isInitialized = true
                    keepAlive.start()
                    Log.i(TAG, "External backend initialized (streaming): ${configured.id}")
                    return@withContext Result.success(Unit)
                }

                val modelConfig = support.buildModelConfig(
                    record, externalConfig.numThreads, externalConfig.provider,
                    languageOverride = externalConfig.languageOverride)
                // TASK-1409 B1-fix3 (review rule 2): the residency claim is
                // the value finalConfigLanguage PRODUCED, saved directly.
                // Re-reading it off the built config was wrong: the AAR's
                // OfflineModelConfig.getWhisper() is NOT nullable and the
                // Kotlin OfflineWhisperModelConfig defaults language to
                // "en" (javap on the pinned AAR), so the whisper arm answered
                // "en" for EVERY family and the chain never reached the
                // sense-voice or canary arms (every non-whisper record
                // reloaded on each request; a de/zh canary never reloaded
                // when the pin moved to en). The SAME "auto" normalization
                // the built-in applies keeps the residency comparison
                // like-with-like.
                configuredLanguage = support
                    .finalConfigLanguage(record, externalConfig.languageOverride)
                    .ifBlank { "auto" }

                // TASK-994: transducer-family externals bias when the model
                // ships a bpe.vocab (CDN publishers like Daniel's Fritter
                // already do) AND the dictionary is non-empty. Same shape as
                // the built-in SherpaBackend: ONE construction-time snapshot
                // of the dictionary (the predicate and the file write must
                // never read the pref twice: a concurrent save between them
                // would arm beam search against a hotwordsFile that was
                // never written and fail the native load), greedy without
                // either condition.
                val biasingCsv = PersonalDictionary.promptTerms(preferences.keywordBiasing.first())
                val vocabFile = File(record.dir, com.antivocale.app.data.BIASING_VOCAB_FILE)
                val hotwordsFile = File(context.cacheDir, "hotwords-${record.backendId}.txt")
                val externalBiasing = record.family == ModelFamily.TRANSDUCER &&
                    !record.streaming &&
                    vocabFile.isFile &&
                    biasingCsv != null
                if (externalBiasing && biasingCsv != null) {
                    hotwordsFile.parentFile?.mkdirs()
                    hotwordsFile.writeText(PersonalDictionary.toHotwordsFileLines(biasingCsv))
                    modelConfig.bpeVocab = vocabFile.absolutePath
                    modelConfig.modelingUnit = "bpe"
                    Log.i(TAG, "External transducer biasing ON (${record.backendId})")
                }
                val recognizerConfig = OfflineRecognizerConfig(
                    modelConfig = modelConfig,
                    // Family-defined mel bands: canary needs 128, every other
                    // family 80 (TASK-408; a wrong dim fails the native load or
                    // decodes garbage).
                    featConfig = FeatureConfig(sampleRate = 16000, featureDim = support.featureDim),
                    decodingMethod = if (externalBiasing) "modified_beam_search" else "greedy_search",
                    maxActivePaths = if (externalBiasing) 4 else 1,
                    hotwordsFile = if (externalBiasing) hotwordsFile.absolutePath else "",
                    hotwordsScore = if (externalBiasing) preferences.biasingScore.first() else 0f,
                )

                recognizer = OfflineRecognizer(config = recognizerConfig)
                modelDir = record.dir
                configured = configuredFrom(record)
                isInitialized = true
                keepAlive.start()

                Log.i(TAG, "External backend initialized: ${configured.id} (family=${record.family}, modelType=${record.modelType})")
                Result.success(Unit)
            } catch (e: CancellationException) {
                // TASK-1313: the interface contract (an inner cancellation at
                // the dictionary/biasing reads reaches the cancellation arms,
                // not BACKEND_LOAD_FAILED; an external cancel already escapes
                // at the withContext exit).
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to initialize external model ${record.backendId}", e)
                Result.failure(TranscriptionException.ModelLoadError(e.message ?: "unknown", e))
            } catch (e: Error) {
                // Catch native errors (UnsatisfiedLinkError, etc.)
                Log.e(TAG, "Native error initializing external model ${record.backendId}", e)
                Result.failure(TranscriptionException.NativeError(e.message ?: "unknown", e))
            }
        }
    }

    override suspend fun transcribeAudio(samples: FloatArray, sampleRate: Int, prompt: String): Result<TranscriptionResult> {
        // Claim work before the recognizer read: closes the idle-unload race
        // (see SherpaBackend for the full rationale).
        return keepAlive.withWork {
            // TASK-789 review T1 / TASK-816 review F2: capture the config
            // snapshot with the recognizer local; unload() resets it
            // mid-bracket and an orphaned decode must keep its case policy
            // and loop guard (one atomic read replaces the per-field volatile
            // reads this used to piece together). The per-family stream
            // options capture the same way: an unload mid-bracket must not
            // strip a Whisper decode's token cap (nor a reconfigure hand
            // Whisper's options to the old one).
            val snapshot = configured
            val lower = snapshot.lowercaseOutput
            val trimLoops = familyTrimsDegenerateRepetition(snapshot.family)
            val biasingArmed = streamingBiasingArmed
            val streamOptions = offlineStreamOptions(snapshot.family)
            onlineRecognizer?.let { rec ->
                return@withWork withContext(Dispatchers.IO) {
                    // TASK-1007: per-request hotwords gated on the
                    // construction-time arming flag (the SherpaBackend
                    // createStream(String) contract).
                    val hotwords = if (biasingArmed) {
                        PersonalDictionary.promptTerms(preferences.keywordBiasing.first()) ?: ""
                    } else ""
                    transcribeStreamingBatch(rec, samples, sampleRate, lower, hotwords)
                }
            }
            val rec = recognizer
                ?: return@withWork Result.failure(TranscriptionException.NotInitialized())
            withContext(Dispatchers.IO) {
            // Release the native OfflineStream on EVERY path so the JNI handle is freed
            // deterministically, not left to GC finalization (NemotronStreamingBackend pattern).
            var stream: OfflineStream? = null
            try {
                decodeResultCatching(TAG, logLabel = "External transcription failed") {
                // 1s tail pad, kept deliberately: the pad's effect is
                // quantization-dependent (parakeet stock-int8 pays 2.5pp for
                // it, smoothquant GAINS 0.9pp; TASK-715 + 717 A/B), so no
                // class-wide law removes it for arbitrary external exports.
                // Per-model measurement decides, when one exists.
                val silencePad = FloatArray(sampleRate)
                val padded = samples + silencePad

                stream = rec.createStream()
                for ((key, value) in streamOptions) stream.setOption(key, value)
                stream.acceptWaveform(padded, sampleRate)
                rec.decode(stream)

                val result = rec.getResult(stream)
                val detectedLang = TranscriptionResult.normalizedDetectedLanguage(result.lang)
                // TASK-816 (TASK-792 option 2): the same degenerate-tail
                // truncation SherpaBackend applies to built-in whisper
                // decodes, for user-imported whisper-family models (the
                // 792 incident's Hebrew turbo looped exactly like the
                // built-in distil). Other external families stay ungated
                // via the capability default. On fire the TOKEN channel
                // drops with the tail (the cue builder's exact-match
                // alignment; see applyDegenerateRepetition).
                val degenerateTrim =
                    if (trimLoops) applyDegenerateRepetition(applyTextCase(result.text, lower)) else null
                val transcription = degenerateTrim?.text ?: applyTextCase(result.text, lower)

                if (transcription.isBlank()) {
                    // GH #96: silence windows decode blank; see SherpaBackend.
                    Result.success(TranscriptionResult(text = ""))
                } else {
                    // Words-per-second heuristic: keep the original length, not the padded one.
                    val confidence = TranscriptionResult.computeConfidence(transcription, samples.size, sampleRate)
                    Result.success(TranscriptionResult(
                        text = transcription,
                        confidence = confidence,
                        detectedLanguage = detectedLang,
                        tokens = if (degenerateTrim?.fired == true) emptyList()
                        else TimedTokens.fromRecognizer(
                            casedTokens(result.tokens, lower), result.timestamps, result.durations),
                    ))
                }
                }
            } finally {
                stream?.release()
            }
            }
        }
    }

    /**
     * Batch decode over the streaming recognizer (TASK-368): feed the whole clip
     * plus a 1s tail pad, drain the decode loop, signal EOF, drain again (a
     * streaming transducer holds trailing tokens until input-finished), then read
     * the final hypothesis. Same shape as the Nemotron batch path minus the
     * progressive callback (external imports surface one final result).
     */
    private fun transcribeStreamingBatch(
        rec: OnlineRecognizer,
        samples: FloatArray,
        sampleRate: Int,
        lower: Boolean,
        hotwords: String,
    ): Result<TranscriptionResult> {
        var stream: OnlineStream? = null
        return try {
            // TASK-1313: no suspend call lives in this body today; the guard
            // is the seam that keeps a future one honest.
            decodeResultCatching(TAG, logLabel = "External streaming transcription failed") {
            stream = if (hotwords.isNotEmpty()) rec.createStream(hotwords) else rec.createStream()
            stream.acceptWaveform(samples, sampleRate)
            stream.acceptWaveform(FloatArray(sampleRate), sampleRate) // streaming flush pad (TASK-715: the streaming verdict was the opposite; without it trailing words are lost)
            while (rec.isReady(stream)) rec.decode(stream)
            stream.inputFinished()
            while (rec.isReady(stream)) rec.decode(stream)
            val result = rec.getResult(stream)
            val transcription = applyTextCase(result.text, lower)
            if (transcription.isBlank()) {
                Result.failure(TranscriptionException.NoTranscriptionProduced())
            } else {
                Result.success(TranscriptionResult(
                    text = transcription,
                    confidence = TranscriptionResult.computeConfidence(transcription, samples.size, sampleRate),
                    tokens = TimedTokens.fromRecognizer(
                        casedTokens(result.tokens, lower), result.timestamps, FloatArray(0)),
                ))
            }
            }
        } finally {
            stream?.release()
        }
    }

    override suspend fun generateText(prompt: String): Result<String> {
        return Result.failure(UnsupportedOperationException(
            "Text generation not supported by the external sherpa engine. Use for audio transcription only."))
    }

    override fun isReady(): Boolean = isInitialized && (recognizer != null || onlineRecognizer != null)

    override fun isAudioSupported(): Boolean = true

    override fun unload() {
        Log.i(TAG, "Unloading external backend: ${configured.id}")
        keepAlive.stop()
        // TASK-789 (the 1.13.2 FORTIFY crash): a decode may be live inside the
        // beginWork/endWork bracket; releasing the recognizer now would
        // destroy native state that decode still holds. State flips and the
        // recognizer FIELDS null now: every transcribe path reads the field
        // into a local AFTER beginWork, so the in-flight decode keeps its
        // local while any work arriving after the flip fails NotInitialized
        // (on this ONE shared engine that also prevents serving the previous
        // external model's recognizer to a new request). The captured stale
        // objects release once, at once when idle and otherwise when the
        // bracket drains (requestDrainRelease). Capturing matters because
        // ALL external models share this instance and a re-initialize can
        // land before the drain; its fresh recognizer must not be released.
        // The recognizer fields null BEFORE the state flip: transcribe reads
        // the per-family captures (case, loop trim, stream options) first and
        // the recognizer after, so a decode that observes the cleared state
        // also observes no recognizer and fails NotInitialized, instead of
        // decoding the stale model with reset options (e.g. a Whisper decode
        // without its token cap).
        val staleRecognizer = recognizer
        val staleOnline = onlineRecognizer
        recognizer = null
        onlineRecognizer = null
        releaseBackendState()
        keepAlive.requestDrainRelease {
            staleRecognizer?.release()
            staleOnline?.release()
        }
        onAutoUnloadCallback.get()?.invoke()
    }

    /** TASK-789: the unload's non-native half (the flip callers observe). */
    private fun releaseBackendState() {
        configuredLanguage = ""
        modelDir = null
        isInitialized = false
        configured = UNCONFIGURED
        streamingBiasingArmed = false
    }

    override fun setKeepAliveTimeout(minutes: Int) {
        keepAlive.setTimeout(minutes)
    }

    override fun setOnAutoUnloadCallback(callback: (() -> Unit)?) {
        onAutoUnloadCallback.set(callback)
    }

    override fun getModelPath(): String? = modelDir

    /** TASK-644: a native decode is in flight (the transcribe bracket). */
    override fun isBusy(): Boolean = keepAlive.workInFlightCount() > 0
}
