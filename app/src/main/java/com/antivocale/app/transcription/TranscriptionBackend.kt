package com.antivocale.app.transcription

import com.antivocale.app.data.ExternalModelRecord

import android.content.Context

/**
 * Interface for transcription backends.
 *
 * Each backend handles audio transcription
 * and text generation
 * using different underlying technologies (LiteRT-LM, sherpa-onnx, etc).
 */
interface TranscriptionBackend {
    /**
     * Unique identifier for this backend.
     */
    val id: String

    /**
     * User-friendly display name.
     */
    val displayName: String

    /**
     * Whether this backend supports audio transcription.
     */
    val supportsAudio: Boolean

    /**
     * Whether this backend supports text generation
     */
    val supportsText: Boolean

    /**
     * Maximum audio chunk duration this backend can process efficiently.
     * Audio longer than this will be split into chunks.
     * null means no chunking limit (process entire audio as single chunk)
     */
    val maxChunkDurationSeconds: Int?
        get() = 30  // Default: 30 seconds (safe for most backends)

    /**
     * True when this backend's decoder degrades on chunks cut at arbitrary
     * positions and needs VAD-aligned (silence-boundary) segmentation instead of
     * fixed-length pipeline cuts, REGARDLESS of the user's VAD toggle. TASK-370
     * (Gemma audio encoder) and the canary external family (TASK-408, measured:
     * mid-speech cuts make half the chunks decode empty) set this.
     */
    val requiresVadAlignedChunking: Boolean
        get() = false

    /**
     * TASK-1409 A2 (review): the per-file language contract. Backends whose
     * recognition language must hold for EVERY group of one file implement
     * [FileLanguageGate]; the orchestrator's multi-group VAD arms resolve the
     * decision ONCE (on the first group's samples) and thread it to every
     * group decode, so the typed per-file verdicts survive the arms'
     * aggregates and groups of one file cannot decode under different
     * languages. Null default: every other backend keeps per-call behavior
     * (the [transcribesWholeContainer] capability convention, not an id gate).
     */
    val fileLanguageGate: FileLanguageGate?
        get() = null

    /**
     * TASK-1409 A2 (review): the per-file language contract behind
     * [fileLanguageGate]. The orchestrator calls [decide] once with the
     * first group's samples (a typed failure there is the WHOLE file's
     * verdict, never one group's), then every group decode goes through
     * [transcribeGroup] under the decided language. With the language
     * decided, an EMPTY decode is a blank group (a blank success like any
     * other engine's), never the language-suspect error: the wrong-language
     * question was settled before the first decode.
     */
    interface FileLanguageGate {
        /**
         * The file's language decision from the first group's samples: the
         * engine language code every group decodes in. The typed
         * [TranscriptionException.LanguageNotAvailable] failure (a pin the
         * pack does not cover, a confidently heard out-of-pack language)
         * is terminal for the file.
         */
        suspend fun decide(samples: FloatArray, sampleRate: Int): Result<String>

        /**
         * Decodes one group of the file under the already-decided
         * [decidedLanguage] (always in the pack's coverage; tinylid never
         * runs again). An empty decode answers a blank SUCCESS.
         */
        suspend fun transcribeGroup(
            samples: FloatArray,
            sampleRate: Int,
            prompt: String,
            decidedLanguage: String,
        ): Result<TranscriptionResult>
    }

    /**
     * TASK-872: true when this backend's OWN output already carries speaker
     * attribution, so the GH #83 post-pass must not run on top of it (it
     * would double-label every cue). VibeVoice emits literal "Speaker N:"
     * text; its transcript IS the diarization.
     */
    val emitsNativeSpeakerLabels: Boolean
        get() = false

    /**
     * TASK-681: whole-file transcription from the ORIGINAL container, no
     * phone-side decode. Backends that upload or hash the file as-is (the
     * LAN-offload OmniVoice backend) override this; every decode-based
     * backend keeps the samples contract of [transcribeAudio] and inherits
     * the failing default (routing a file through a decode backend would
     * silently skip the orchestrator's chunking seams).
     *
     * @param path Local audio file path in any container the app accepts
     * @param language ISO-639-1 hint or blank for model-side detection
     */
    suspend fun transcribeFile(path: String, language: String): Result<TranscriptionResult> =
        Result.failure(UnsupportedOperationException(
            "$id does not transcribe whole files; use transcribeAudio"))

    /**
     * TASK-681: true for backends that consume the ORIGINAL audio container
     * through [transcribeFile] and must never enter the decode/chunk
     * pipeline. The orchestrator's whole-file arm gates on this capability,
     * not on a backend id, so a second whole-file backend reuses that arm
     * unchanged.
     */
    val transcribesWholeContainer: Boolean
        get() = false

    /**
     * TASK-816 (TASK-792 option 2): true for backends whose greedy decoder
     * can collapse into a repetition loop on degenerate audio and therefore
     * must run the decode-boundary degenerate-tail trim. The whisper family
     * (built-in catalog entries and imported external models) sets this;
     * a backend declaring the capability applies [applyDegenerateRepetition]
     * inside its own decode path, so every downstream consumer (assembly
     * paths, interim partials, firstPass storage, cues) sees clean text.
     * The gate is this capability, not a backend id, mirroring
     * [transcribesWholeContainer]'s rule.
     */
    val trimsDegenerateRepetition: Boolean
        get() = false

    /**
     * TASK-816: the trim a [trimsDegenerateRepetition] backend applies to
     * each decode's text. One owner for the fire-log wording (the qwen3
     * mirror line); the algorithm itself stays pure Kotlin and
     * JVM-testable in [DegenerateRepetition]. The caller checks [fired]
     * and drops the decode's TOKEN channel with it: the cue builder aligns
     * tokens to the text under an exact-match contract, so a trimmed text
     * next to untrimmed tokens would fail the alignment and fall back to
     * the full token join (the loop wall surviving in timed exports). An
     * empty token list degrades that chunk to one chunk-span cue carrying
     * the clean text (cuesForChunk's empty branch).
     */
    fun applyDegenerateRepetition(text: String): DegenerateRepetition.Trimmed {
        val trimmed = DegenerateRepetition.trim(text)
        if (trimmed.fired) {
            android.util.Log.i(
                javaClass.simpleName,
                "Whisper decode collapsed into a repetition loop after " +
                    "${trimmed.keptWords} words; truncating the repetition " +
                    "(${trimmed.droppedWords} words dropped)")
        }
        return trimmed
    }

    /**
     * Initializes the backend with the given configuration.
     *
     * TASK-1313: a CancellationException must propagate, never fold into the
     * returned failure (see decodeResultCatching / onFailureRethrowingCancel):
     * the orchestrator's cancellation arms own a cancelled caller, not its
     * failure writeback.
     */
    suspend fun initialize(context: Context, config: BackendConfig): Result<Unit>

    /**
     * Transcribes audio data to text.
     *
     * TASK-1313: a CancellationException must propagate, never fold into the
     * returned failure (see decodeResultCatching): the orchestrator's
     * cancellation arms own a cancelled caller, not its failure writeback.
     *
     * @param samples PCM float samples normalized to [-1.0, 1.0], mono channel
     * @param sampleRate Sample rate of the audio data
     * @return Result containing [TranscriptionResult] with text, optional confidence, and detected language
     */
    suspend fun transcribeAudio(samples: FloatArray, sampleRate: Int, prompt: String): Result<TranscriptionResult>

    /**
     * Streaming variant of [transcribeAudio] that emits partial hypotheses via [onPartial]
     * as the audio is decoded, enabling progressive/real-time display.
     *
     * The default implementation ignores [onPartial] and delegates to [transcribeAudio];
     * backends backed by a streaming recognizer (e.g. Nemotron's OnlineRecognizer) override
     * this to surface progressive text. The final returned result must be equivalent to
     * [transcribeAudio]'s output for the same input.
     */
    suspend fun transcribeAudioStreaming(
        samples: FloatArray,
        sampleRate: Int,
        prompt: String,
        onPartial: suspend (String) -> Unit
    ): Result<TranscriptionResult> = transcribeAudio(samples, sampleRate, prompt)

    /**
     * Generates text from a prompt.
     */
    suspend fun generateText(prompt: String): Result<String>

    /**
     * Returns whether the backend is ready for inference.
     */
    fun isReady(): Boolean

    /**
     * Returns whether this backend supports audio transcription.
     */
    fun isAudioSupported(): Boolean

    /**
     * Unloads the backend and releases resources.
     */
    fun unload()

    /**
     * Sets the keep-alive timeout for the backend.
     */
    fun setKeepAliveTimeout(minutes: Int)

    /**
     * Callback invoked after the backend unloads itself (idle timeout or
     * explicit unload), so the manager can clear its bookkeeping. Default
     * no-op for backends without self-managed lifecycle.
     */
    fun setOnAutoUnloadCallback(callback: (() -> Unit)?) {}

    /**
     * TASK-644: true while a native call is executing on this backend.
     * Callers that would tear the engine down (the benchmark's warm-engine
     * displacement, its post-run unload) must refuse or defer while busy:
     * releasing a native recognizer mid-decode is a use-after-free crash.
     * Default false for backends without a native in-flight bracket.
     */
    fun isBusy(): Boolean = false

    /**
     * Returns the path to the model file.
     */
    fun getModelPath(): String?

    /**
     * TASK-546 AC3: the language this backend was last CONFIGURED with, in the
     * backend's normalized vocabulary (blank preference resolved to "auto").
     * Third component of the load-path residency identity (backend id + model
     * path + language): a warm engine decodes under this value, so callers
     * comparing a desired language against a resident backend compare against
     * it. Null (the default) means no language identity claim: treat a null
     * as warm-eligible, the [getModelPath] convention.
     */
    fun getConfiguredLanguage(): String? = null
}

/**
 * Sealed class for backend-specific configuration.
 */
sealed class BackendConfig {
    /**
     * Configuration for LiteRT-LM backend.
     */
    data class LiteRTConfig(val modelPath: String) : BackendConfig()

    /**
     * Configuration for sherpa-onnx backend.
     *
     * @param modelDir Directory containing encoder/decoder/joiner/tokens
     * @param modelType Model architecture type (default: nemo_transducer for Parakeet)
     */
    data class SherpaOnnxConfig(
        val modelDir: String,
        val modelType: String = "nemo_transducer",
        val numThreads: Int,
        val language: String = "",
        val provider: String = "cpu"
    ) : BackendConfig()

    data class ExternalConfig(
        val record: ExternalModelRecord,
        val numThreads: Int,
        val provider: String,
        /**
         * TASK-462: the policy-resolved language pin for this request (""
         * and the sentinels mean detection: the family defaults apply).
         * Consumed by the families whose engines condition on language
         * (Whisper forced decoding, SenseVoice, Canary) over the record's
         * own option/default.
         */
        val languageOverride: String = "",
    ) : BackendConfig()

    /**
     * TASK-681: configuration for the LAN-offload backend (the user's own
     * OmniVoice server). Not a model on disk: the "path identity" of this
     * backend is the endpoint URL (see RemoteOmnivoiceBackend.getModelPath).
     */
    data class RemoteConfig(
        val baseUrl: String,
        val apiKey: String,
        val model: String,
    ) : BackendConfig()

    /** TASK-853: the Cactus Whistle engine (single .cact file). */
    data class WhistleConfig(
        val cactPath: String,
        /** ISO code among the engine's seven, or blank = detect. */
        val language: String = "",
    ) : BackendConfig()

    /**
     * TASK-1409: the TinyASR engine. The three UNPACKED files of the
     * installed pack (the gz archives stay beside them); [threads] is
     * the app's inference-thread preference; [language] is the
     * passLanguage resolution (blank/auto = tinylid chooses, a concrete
     * code wins and must be one of the pack's).
     */
    data class TinyAsrConfig(
        val asrPath: String,
        val vadPath: String,
        val lidPath: String,
        val threads: Int,
        val language: String = "",
    ) : BackendConfig() {
        companion object {
            /**
             * The ONE derivation of which unpacked file plays which
             * engine role (the .tzf pack, the .onnx VAD, the .bin lid
             * model), from the variant's gunzip targets; the loader
             * knows nothing about file names. Null when the variant
             * does not carry exactly one of each (a catalog bug the
             * loaders answer with their not-initialized verdict).
             */
            fun forPackDir(
                dir: String,
                variant: com.antivocale.app.data.catalog.CatalogVariant,
                threads: Int,
                language: String,
            ): TinyAsrConfig? {
                val names = com.antivocale.app.data.download.CatalogGunzip
                    .targets(variant).map { it.second.name }
                fun role(ext: String): String? =
                    names.singleOrNull { it.endsWith(ext) }
                return TinyAsrConfig(
                    asrPath = java.io.File(dir, role(".tzf") ?: return null).absolutePath,
                    vadPath = java.io.File(dir, role(".onnx") ?: return null).absolutePath,
                    lidPath = java.io.File(dir, role(".bin") ?: return null).absolutePath,
                    threads = threads,
                    language = language,
                )
            }
        }
    }
}

/**
 * Typed exceptions backends throw inside Result.failure, so the orchestrator
 * and UI can distinguish failure causes and show specific, user-facing messages
 * instead of a generic "transcription failed".
 *
 * Backends should prefer these over raw exceptions where the cause is identifiable.
 * The [cause] chain is always preserved for logcat diagnostics.
 */
sealed class TranscriptionException(message: String, cause: Throwable? = null) :
    Exception(message, cause) {
    /**
     * TASK-659/1263: the LLM engine rejected a generation because the
     * conversation's state entries cannot hold the prefill. Raised at the
     * LlmManager boundary, the one place the JNI message exists before any
     * wrapping (cause-chain walked there), so every consumer dispatches on
     * the CLASS.
     */
    class PrefillOverflow(cause: Throwable? = null) :
        TranscriptionException("Prefill input length exceeds available state entries", cause)

    /** The model file is missing, corrupt, truncated, or the wrong format for this backend. */
    open class ModelLoadError(detail: String, cause: Throwable? = null) :
        TranscriptionException("Model load failed: $detail", cause) {
        /**
         * TASK-887/904: set on the re-raise when the orchestrator's heal
         * landed on a sibling variant (the saved path switched to it; no
         * re-download exists to offer). On the base so the failure-context
         * derivation reads ONE property for every verdict; a verdict the
         * heal never fires for (ExternalModelCorruptFiles) keeps the false
         * default.
         */
        open val switchedToSibling: Boolean = false
    }

    /**
     * TASK-660: the pre-load integrity gate rejected the model files before any
     * recognizer construction (structural header/magic and size floors via the
     * shared import-time validator, pinned SHA-256 where the catalog carries
     * pins). A distinct TYPE, not message text: the orchestrator deletes the
     * corrupt model directory and routes the History row to the re-download
     * message ONLY on this verdict, while a generic [ModelLoadError] (OOM,
     * NNAPI, metadata) must delete nothing. The rejected bytes would otherwise
     * reach OfflineRecognizer.newFromFile. Since the sherpa-onnx v2.0.0
     * bump, native constructor exceptions surface as catchable Java
     * exceptions (upstream k2-fsa/sherpa-onnx#3988; at the 1.13.x pin they
     * escaped the JNI boundary and aborted the process, #3987), so this
     * validation is now the FIRST barrier rather than the only one: the
     * gate stays regardless (the typed verdict drives the catalog
     * dir-heal; a raw Ort::Exception does not).
     */
    class CorruptModelFiles(
        val detail: String,
        /** TASK-887: the History row's copy keys on it. */
        override val switchedToSibling: Boolean = false,
    ) : ModelLoadError(detail)

    /**
     * TASK-885: catalog-listed files are ABSENT at load time (vanished after
     * a previously successful download/verification, or inside the load
     * attempt itself between the completeness check and the native open; the
     * 1.14.1 crash class, whose Lenovo instance was exactly a listed decoder
     * gone at the native open). Healable exactly like [CorruptModelFiles]:
     * a vanished file never returns on its own, so the orchestrator deletes
     * the dir and re-resolves for re-download, and the History row gets the
     * dedicated missing-healed copy. Before this verdict the failure was a
     * generic [ModelLoadError] that wedged the entry until the user deleted
     * the model by hand. Deliberately NOT fired for a file that exists but
     * is incomplete (that is a download in flight; deleting the dir
     * mid-download would evaporate the re-download) and distinct from
     * [CorruptModelFiles] so the History row tells missing from corrupted.
     * Still a [ModelLoadError] subtype so every existing generic-error
     * consumer (mapping, benchmark) keeps working unchanged.
     */
    class MissingModelFiles(
        val detail: String,
        /** TASK-887: [CorruptModelFiles.switchedToSibling]'s twin. */
        override val switchedToSibling: Boolean = false,
    ) : ModelLoadError(detail)

    /**
     * TASK-482: the same pre-native content gate as [CorruptModelFiles], but
     * the rejected model is a USER IMPORT (external backend): there is no
     * catalog re-download to offer, so the orchestrator heal must NOT fire;
     * the heal is delete + re-import from the Models tab, which the
     * user-facing message says. Deliberately NOT a [CorruptModelFiles]
     * subtype: instanceof would route it into the catalog dir-heal.
     */
    class ExternalModelCorruptFiles(detail: String) : ModelLoadError(detail)

    /** The model loaded but a native/decoding error occurred during transcription. */
    class NativeError(detail: String, cause: Throwable? = null) :
        TranscriptionException("Native inference error: $detail", cause)

    /** The backend was not initialized (no model loaded) when transcription was requested. */
    class NotInitialized :
        TranscriptionException("Backend not initialized (no model loaded)")

    /**
     * Audio could be decoded but produced no transcription text.
     * TASK-622: [blankChunks] counts chunks that decoded successfully but
     * blank (1 on the whole-file path); it rides the exception to the ERROR
     * row's FailureContext without changing the user-facing message.
     * TASK-664: [retriedChunks] counts chunks that entered the recovery
     * ladder (null when it never ran), so an all-blank ERROR row can say
     * the ladder already did.
     */
    class NoTranscriptionProduced(
        val blankChunks: Int? = null,
        val retriedChunks: Int? = null,
        val noSpeech: Boolean = false,
    ) : TranscriptionException("No transcription produced")

    /**
     * The device had too little free memory for the request: either a
     * memory-protection REFUSAL (TASK-631, opt-in) or the wrap of a real
     * OutOfMemoryError that already happened. TASK-1364 separates the two
     * for telemetry: a refusal carries WHICH gate refused
     * ([refusalGate]) and the required figure that gate compared
     * ([requiredBytes]); the post-OOM wrap carries neither (defaults).
     */
    class InsufficientMemory(
        detail: String,
        val refusalGate: MemoryRefusalGate? = null,
        val requiredBytes: Long? = null,
    ) :
        TranscriptionException("Insufficient memory: $detail")

    /**
     * TASK-607 F5: a generation timed out under its ceiling WITHOUT the
     * engine being wedged (the healthy-but-slow case). Lives in the project's
     * sealed seam so the pairing with the summarize/chunk ladders is
     * compiler-checked; nothing matches the raw JDK TimeoutException anymore
     * (grep-verified at conversion time).
     */
    class GenerationTimeout(detail: String) : TranscriptionException(detail)

    /** The persisted external model record is gone or its files vanished (TASK-342). */
    class ExternalModelUnavailable(backendId: String) :
        TranscriptionException("External model no longer available: $backendId")

    /**
     * TASK-681: the LAN-offload wall-clock budget tripped before the
     * OmniVoice server returned (a 2h file can legitimately queue for
     * minutes; an honest timeout beats an indefinite notification). The
     * HTTP call itself is cancelled when this is thrown.
     */
    class RemoteTimeoutException(detail: String) : TranscriptionException(detail)

    /**
     * TASK-681: the OmniVoice server could not be contacted at all (box
     * off, wrong address, no route on the LAN). Distinct from a server-side
     * rejection so the user-facing advice can say "check the address and
     * that the server is running", not "the server said no".
     */
    class RemoteUnreachableException(detail: String, cause: Throwable? = null) :
        TranscriptionException(detail, cause)

    /**
     * TASK-681: the OmniVoice server answered with an HTTP error. The
     * FastAPI detail (including typed queue/deadline information) rides
     * [serverDetail] for logcat; the user-facing message keeps the locale
     * neutral status code.
     */
    class RemoteServerError(val statusCode: Int, val serverDetail: String) :
        TranscriptionException("Remote server error HTTP $statusCode: $serverDetail")

    /**
     * TASK-1409: TinyASR cannot serve [language]: the user pinned a code
     * the installed pack does not cover, tinylid confidently heard a
     * language no installed pack covers (probability at least
     * [TinyAsrLanguageChoice.CONFIDENT_PROBABILITY]), or a below-threshold
     * verdict named a language ANOTHER INSTALLED pack covers (the
     * switchable arm). One type for every arm by design (the task's
     * decision), and the wrong-language-empty class must never read as
     * silence. [language] and [packLanguages] are ISO codes (the payload
     * surfaces that map typed errors render them as display names); the
     * [message] itself stays the English diagnostic text, which is what
     * surfaces showing the raw exception (the History row, the existing
     * convention) display.
     *
     * TASK-1409 B1-fix2 (review rule 3): [belowThresholdVerdict] marks the
     * switchable arm's origin, the one refusal whose failed pack switch
     * may return to the previous pack and decode its default; a pin or a
     * confident hearing keeps its honest failure.
     */
    class LanguageNotAvailable(
        val language: String,
        val packLanguages: List<String>,
        val belowThresholdVerdict: Boolean = false,
    ) : TranscriptionException(
        "TinyASR cannot transcribe in $language (pack covers ${packLanguages.joinToString(",")})")

    /**
     * TASK-1409 B1: the heard (or pinned) language IS covered by the
     * catalog, but only by a pack variant that is NOT installed. The
     * payload names that variant and its size so the error message and
     * the notification's download offer (models tab) can point at it.
     * No download is ever automatic.
     */
    class LanguagePackNotInstalled(
        val language: String,
        val variantName: String,
        val sizeMB: Long,
    ) : TranscriptionException(
        "TinyASR heard $language; pack $variantName (~${sizeMB} MB) covers it but is not installed")

    /**
     * TASK-1409 B2 (criterion 3): the pack the run asked for is SET ASIDE
     * because the Rust engine (panic=abort) closed the app on it at a
     * previous run (see [TinyAsrPackQuarantine]: the set-aside keys the
     * pack + catalog pins + versionCode and an explicit user command, a
     * re-download or a re-selection, lifts it). The files are intact: no
     * heal fires and nothing is deleted. A [ModelLoadError] subtype so the
     * engine-fallback arm catches it and the note still transcribes on a
     * working engine; deliberately NOT a [CorruptModelFiles] subtype, or
     * the dir-heal would delete a healthy pack.
     */
    class PackQuarantined(
        val packDir: String,
        /** TASK-1409 B2-fix (rule 2): the language the request pinned or
         *  tinylid heard, when one was decided; the fallback owner's
         *  coverage input. Null on every non-language path. */
        val language: String? = null,
    ) : ModelLoadError("TinyASR pack set aside after an unexpected close: $packDir")

    /**
     * TASK-1409 B2-fix (/simplify round): the UNREADABLE load verdict
     * (the shared readability semantics: a dir the engine could not read
     * RIGHT NOW), carried typed instead of prose so the fallback owner's
     * transient arm matches the producer, not a message substring. A
     * transient failure deletes nothing and never answers a fallback.
     */
    class UnreadableModelLoad(detail: String) : ModelLoadError(detail)

    /**
     * TASK-1409 B2-fix (rule 2): the ONE honest outcome for "TinyASR
     * cannot serve this note" when NO installed engine covers the note's
     * language and the covering pack is set aside after the engine closed
     * the app. It says the truth (TinyASR closed unexpectedly on THIS
     * pack; it is installed, not missing; no other installed model covers
     * the language), never "download the pack" for an installed pack.
     * The error notification's action opens the Models tab; the retry
     * affordance itself lives on the pack card there.
     */
    class TinyAsrCrashUnrecoverable(val packDir: String, val language: String?) :
        TranscriptionException(
            "TinyASR closed unexpectedly on this pack and no other installed model " +
                "covers ${language ?: "this note's language"} (the pack is installed " +
                "but set aside): $packDir")

    /**
     * TASK-1409: the decode succeeded but produced no words. For this
     * engine an empty result is the signature of a WRONG LANGUAGE (the
     * 1408 spike: Italian audio under language=en returned no text and
     * no error), so the message invites checking the language instead of
     * claiming no speech ([NoTranscriptionProduced] keeps that claim for
     * the engines where it is honest).
     */
    class EmptyTranscriptLanguageSuspect :
        TranscriptionException("No words recognized; the language may be wrong")
}


/**
 * TASK-1364: which memory gate refused an opt-in memory-protection request.
 * LOAD_PREFLIGHT is the configureBackend load pre-flight (model footprint
 * plus headroom against available RAM, before anything loads); DECODE_BAR is
 * the post-load minimum-chunk baseline (the decode-side bar the resident
 * engine must still fit). A closed enum so the breadcrumb line can carry it
 * as a token without widening the scrub surface.
 */
enum class MemoryRefusalGate { LOAD_PREFLIGHT, DECODE_BAR }

/**
 * TASK-625: whether this failure belongs to the memory class (the pre-flight
 * refusals plus the OOM catch). The error notification offers the
 * jump-to-Memory-protection action for exactly these; detection is typed, never the
 * localized message text.
 */
fun isMemoryClassFailure(error: Throwable): Boolean =
    error is TranscriptionException.InsufficientMemory || error is OutOfMemoryError

/**
 * TASK-1364: whether this throwable is a memory-protection REFUSAL, the one
 * spelling every refusal consumer uses (the breadcrumb-worthiness predicate
 * and the telemetry carrier choice), so a future gate-bearing shape cannot
 * make them diverge.
 */
fun isMemoryRefusal(error: Throwable): Boolean =
    error is TranscriptionException.InsufficientMemory && error.refusalGate != null

/**
 * TASK-1364: whether this failure is worth a BREADCRUMB record. Real OOMs
 * always are; an InsufficientMemory only when a gate actually refused it
 * ([isMemoryRefusal]). The gate-less InsufficientMemory is the post-OOM
 * wrap, whose real OOM was already recorded at its own catch site:
 * recording the wrap again put a second event for the same death into the
 * OOM issue and mixed refusals into it. User-facing semantics stay on
 * [isMemoryClassFailure].
 */
fun isMemoryBreadcrumbFailure(error: Throwable): Boolean =
    error is OutOfMemoryError || isMemoryRefusal(error)

/**
 * TASK-785: the failure class the Open Transcribe bridge maps to
 * DECODE_FAILED. The audio decode stage fails typed
 * ([com.antivocale.app.audio.AudioPreprocessor.PreprocessingError]: no
 * decoder, no audio track, invalid format, conversion and chunk failures),
 * and the streaming pipeline wraps the same errors in
 * [PipelineFailure] keeping the original as the cause.
 */
fun isDecodeFamilyError(error: Throwable): Boolean =
    error is com.antivocale.app.audio.AudioPreprocessor.PreprocessingError ||
        (error is TranscriptionOrchestrator.PipelineFailure &&
            error.cause is com.antivocale.app.audio.AudioPreprocessor.PreprocessingError)

/**
 * TASK-631: the load pre-flight refusal. Protection is OPT-IN (off by default:
 * the app never refuses a model on its own), and an unreadable memory value
 * (0) fails open rather than blocking on an unknown figure.
 */
fun shouldRefuseForMemory(protectionOn: Boolean, availBytes: Long, requiredBytes: Long): Boolean =
    protectionOn && availBytes > 0L && availBytes < requiredBytes

/**
 * Result from audio transcription containing the text and optional metadata.
 */
data class TranscriptionResult(
    val text: String,
    val confidence: Float? = null,
    val detectedLanguage: String? = null,
    val isPartial: Boolean = false,
    val failedChunkCount: Int = 0,
    /** TASK-450: this request would have been refused on the VAD (whole-file)
     *  path for the device's memory ceiling and was streamed without silence
     *  stripping instead; surfaced in the result notification's subtext. */
    val streamedWithoutVad: Boolean = false,
    /** TASK-276 AC3: the raw ASR text before the punctuation pass, set only
     *  when the pass replaced the text (persisted as the log row's original). */
    val rawTranscript: String? = null,
    /** TASK-581: the text is the output of a custom final generative pass
     *  (the condensing class): a short result is then the PROMPT's job, not a
     *  collapsed decode, and the refinement guard must leave it alone. */
    val finalPassApplied: Boolean = false,
    /** TASK-121.4: the AI summary of a long transcript, attached as metadata
     *  (persisted as the log row's summary). The delivered [text] is never
     *  replaced by it. */
    val summary: String? = null,
    /** TASK-494: stable token for why an ATTENDED summary attempt produced
     *  no summary (the guards rejected the output). Rendered localized in
     *  the entry details; never user text. */
    val summarySkipReason: String? = null,
    /** TASK-1058: stable token for why a run with speaker labels on
     *  delivered unlabeled text (SpeakerTimeline's SKIP_* tokens in the
     *  diarization package). Rendered localized in the entry details; never
     *  user text. */
    val speakerSkipReason: String? = null,
    /** GH #92: subtitle cues with offsets from the audio start: sentence-level
     *  when token timing exists, else one positional cue per chunk. Empty on the
     *  whole-clip paths that produce no cue data and whenever honest timing is unavailable; see the
     *  assembly paths in TranscriptionOrchestrator. */
    val segments: List<TimedSegment> = emptyList(),
    /** GH #92: per-token timings, chunk-relative, when the path supplies them
     *  (see [TimedToken]); empty means no token timing and the chunk-level
     *  [segments] apply unchanged. Sentence cues are derived from these in
     *  SentenceCueBuilder at the assembly paths. Populated by the offline sherpa
     *  paths only: the OnlineRecognizer paths (Nemotron, streaming externals)
     *  are deliberately unwired pending an on-device probe of their timestamp
     *  arrays. */
    val tokens: List<TimedToken> = emptyList(),
    /** TASK-512: how this result was produced (decode path, chunk coverage,
     *  chunk cap, RAM at request time); persisted as the row's processing
     *  context and surfaced in the entry details and report email. */
    val processing: ProcessingContext? = null,
    /** GH #43: the fast streaming first pass this result refined (null on
     *  single-model runs). Rides the result to logSuccess, which persists
     *  the text as the row's first-pass block. */
    val firstPass: FirstPassOutcome? = null,
) {
    companion object {
        private val WHITESPACE = Regex("\\s+")

        /**
         * TASK-615: the recognizer's raw `lang` normalized to a bare code.
         * SenseVoice reports the decode token verbatim ("<|en|>"), Whisper a
         * plain "en"; the chip, the pin flow and the persisted row must all
         * see the bare code. Unrecognized shapes (blank, stray pipes) mean
         * no usable detection: null.
         */
        fun normalizedDetectedLanguage(raw: String?): String? =
            raw?.trim()?.removeSurrounding("<|", "|>")?.trim()
                ?.takeIf { it.isNotEmpty() && '|' !in it }

        fun computeConfidence(text: String, sampleCount: Int, sampleRate: Int): Float? {
            val audioDurationSeconds = sampleCount.toFloat() / sampleRate
            if (audioDurationSeconds <= 0f) return null
            val wordCount = text.split(WHITESPACE).count { it.isNotEmpty() }
            if (wordCount == 0) return null
            val wps = wordCount / audioDurationSeconds
            return when {
                wps >= 1.5f -> 0.85f.coerceAtMost(0.7f + 0.15f * minOf(1f, (wps - 1.5f) / 3f))
                wps >= 0.5f -> 0.4f + 0.3f * ((wps - 0.5f) / 1f)
                else -> (wps / 0.5f) * 0.4f
            }
        }
    }
}

/** GH #43: what the fast first pass produced before refinement replaced it. */
data class FirstPassOutcome(
    /** The complete first-pass transcript (never blank when present). */
    val text: String,
    /** The fast backend's own processing context (nested on the row's). */
    val processing: ProcessingContext,
    /** The fast pass's own confidence/language/cues, so an F4/F5 delivery
     *  (review F5) loses nothing a single-model run would keep. */
    val confidence: Float? = null,
    val detectedLanguage: String? = null,
    val segments: List<TimedSegment> = emptyList(),
    /** Chunk-completeness of the first pass, so an F4/F5 delivery reports
     *  partial results as partial (guard-review finding). */
    val isPartial: Boolean = false,
    val failedChunkCount: Int = 0,
    /** TASK-740 (GH #127): the refinement-model pin the pass read (null =
     *  unset); the caller applies it to the phase-2 backend load. */
    val refinePin: String? = null,
    /** TASK-584: the paired skip verdict (token + loop metrics when the
     *  token is a loop token; null when refinement completed). The
     *  delivered text IS the first pass whenever this is set. */
    val skipOutcome: DualRefinementPolicy.SkipOutcome? = null,
)
