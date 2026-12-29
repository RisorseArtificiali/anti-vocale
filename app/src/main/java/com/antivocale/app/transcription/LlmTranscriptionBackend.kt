package com.antivocale.app.transcription

import android.content.Context
import android.util.Log
import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.data.download.PinHeals
import com.antivocale.app.manager.LlmManager
import com.antivocale.app.util.WavUtils
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Singleton
class LlmTranscriptionBackend @Inject constructor(
    private val llmManager: LlmManager
) : TranscriptionBackend {

    companion object {
        const val BACKEND_ID = "llm"

        /**
         * The litertlm bundle FILE inside a variant directory (the downloader
         * resolves the dir, the LiteRT config needs the file). First match
         * wins: a variant directory carries exactly one bundle by catalog
         * contract. One owner for the walk - the orchestrator's llm-lane
         * loaders (llmLaneModelPath and the Cohere keyed arm), the Model
         * tab's download-completion arm (TASK-1241) and the benchmark
         * coordinator all resolve this way.
         */
        fun litertlmBundleIn(dir: java.io.File): java.io.File? =
            dir.takeIf { it.isDirectory }?.walkTopDown()
                ?.firstOrNull { it.isFile && it.name.endsWith(".litertlm") }

        /**
         * The encoder takes ~30s per pass; the orchestrator splits longer inputs at
         * this size and concatenates (same contract as Whisper/Qwen3 chunking).
         * Public so the model-card label (GH #49, TASK-370/#371) and tests derive
         * from the value the runtime uses.
         */
        const val AUDIO_CHUNK_SECONDS = 30

        /**
         * TASK-1339 AC#2 (coordinator-measured 2026-12-29, the task's
         * COORDINATOR MEASUREMENT note): the omni_runner lane's chunk cap.
         * The emulator run landed a 574s chunk in 36m27s (3.8x real time,
         * 76% of the runner's own deadline) with the heap flat at ~1GB, and
         * refused 631s at the whole-file ceiling, so the value rests on
         * both edges of that measurement. Named so a future measurement
         * moves the constant, not the design. The chunks cut on silence
         * through the pipeline's SilenceAwareCutPlacer (a fixed cut at the
         * cap when no silence sits in the search window), and a chunk that
         * times out or is cancelled costs only its own text: the pipeline's
         * failedChunks handling delivers the chunks already done as a
         * partial (TranscriptionOrchestratorChunkRetryTest pins the shape).
         */
        const val COHERE_CHUNK_SECONDS = 600
        private const val TAG = "LlmTranscriptionBackend"

        /**
         * TASK-872: VibeVoice streaming models are detected by the loaded
         * model's file name (the litert-community artifacts all carry
         * "vibevoice" in the name, case-insensitive). The multi-turn
         * contract differs from Gemma's whole-chunk single-shot path.
         */
        internal fun isVibeVoiceModel(modelPath: String?): Boolean =
            modelPath != null && modelPath.contains("vibevoice", ignoreCase = true)

        /**
         * The VAD gate rule for any llm model path, stated once for the
         * loaded-engine getter and the selected-path pre-load query
         * (TranscriptionBackendManager.gateInputsFor, TASK-873).
         */
        internal fun requiresVadAlignedChunkingFor(modelPath: String?): Boolean =
            !isVibeVoiceModel(modelPath)
    }

    override val id: String = BACKEND_ID
    // TASK-1164 2g (defect B): never an Int.MAX_VALUE sentinel: the
    // chunker turns the sentinel into outputSampleRate * Int.MAX_VALUE,
    // which wraps to -16000 in Int32 samples arithmetic and dies in
    // NegativeArraySizeException at the first one-second append (the 27/12
    // device crash). Before the one-identity change the RAM tightening
    // happened to convert the sentinel into a real cap whenever the
    // generic slot held a bundle; emptying that slot fail-opened the
    // tightening and the raw sentinel reached the arithmetic.
    //
    // TASK-1339 AC#2: the OMNI_RUNNER lane used to ride NULL (whole-file,
    // the TASK-1161 "the runner segments internally" rationale), which made
    // every long file die at the whole-file ceiling with the whole PCM in
    // the heap and a cancellation destroying the entire transcript. The
    // lane now carries [COHERE_CHUNK_SECONDS]: the pipeline plans ~10-minute
    // chunks, the STREAMING decode stays heap-flat (no duration ceiling at
    // any length), and each chunk is one omni_runner invocation (the
    // persistent per-model cache dir amortizes the compile across them).
    // requiresVadAlignedChunking stays FALSE here on purpose: forcing it
    // routes vadEnabled=true to the whole-file VAD arm and its ceiling,
    // re-refusing the long files this cap exists to serve; the streaming
    // chunker cuts on silence through the same SilenceAwareCutPlacer
    // regardless (and the VAD-on user still gets the whole-file arm with
    // silence stripping whenever the file fits the ceiling, with the
    // TASK-450 streaming fallback above it).
    override val maxChunkDurationSeconds: Int?
        get() = if (llmManager.getCurrentBackend() == LlmManager.Backend.OMNI_RUNNER) {
            COHERE_CHUNK_SECONDS
        } else {
            AUDIO_CHUNK_SECONDS
        }

    // TASK-370: the audio encoder is far more boundary-sensitive than the ASR
    // decoders (mid-word 30s cuts garble Gemma chunks); VAD-aligned segmentation
    // is forced regardless of the user toggle. TASK-872: VibeVoice models use
    // FIXED 3.47s windows, so VAD alignment would fight the model's own frame
    // boundaries; the multi-turn loop handles segmentation internally.
    // Known exposure (gate round): with VAD off the streaming arm still cuts
    // CHUNKS at arbitrary positions (the RAM-tightened cap, at most 30s);
    // the multi-turn loop segments within each chunk, so the seam cost is
    // bounded to one padded partial window per chunk boundary (and speaker
    // numbering restarts per chunk, TASK-873).
    // Like ExternalSherpaBackend.configuredFamily, this reads the LOADED
    // backend's state: pre-load queries key on the SELECTED path instead
    // (TranscriptionBackendManager.gateInputsFor, TASK-873), so this getter
    // serves them only when no selection is known; the orchestrator consumes
    // it on the initialized backend.
    // TASK-1339 AC#2: the OMNI_RUNNER lane keeps FALSE; the reasoning
    // lives on maxChunkDurationSeconds (one copy, no divergence).

    /**
     * TASK-1339 review round: the ONE omni-lane detector, the same
     * lane-conditional getter shape as maxChunkDurationSeconds and
     * supportsText, so the orchestrator's memory-tightening exemption
     * dispatches on the backend alone (no LlmManager import outside this
     * class; the next omni-lane change updates one site, not six).
     */
    val runsDecodeInSubprocess: Boolean
        get() = llmManager.getCurrentBackend() == LlmManager.Backend.OMNI_RUNNER

    /**
     * TASK-1363: opens the omni_runner lane's request-scoped compile-cache
     * lease, or null when this backend is not serving the runner lane (the
     * caller's bracket then closes nothing). The ONE caller is the request
     * scope that already brackets the runner chunks; the lease is the
     * compile cache's lifetime owner within the request, and the caller's
     * finally removes it on every arm (success, failure, cancellation,
     * timeout).
     */
    fun openRunnerRequestCache(): AutoCloseable? =
        if (runsDecodeInSubprocess) llmManager.beginRunnerRequestCache() else null

    override val requiresVadAlignedChunking: Boolean
        get() = if (llmManager.getCurrentBackend() == LlmManager.Backend.OMNI_RUNNER) {
            false
        } else {
            requiresVadAlignedChunkingFor(llmManager.getModelPath())
        }

    // TASK-872 gate-round: the model's own "Speaker N:" lines ARE the
    // diarization; the GH #83 post-pass would double-label every cue.
    override val emitsNativeSpeakerLabels: Boolean
        get() = isVibeVoiceModel(llmManager.getModelPath())

    // TASK-1161: lane-aware, so the active-model row names the engine that
    // is actually serving: a Cohere speech2text bundle routes to the
    // omni_runner exec lane and would otherwise advertise "Gemma" while
    // running Cohere.
    override val displayName: String
        get() = if (llmManager.getCurrentBackend() == LlmManager.Backend.OMNI_RUNNER) {
            "Cohere Transcribe 2 (omni_runner)"
        } else {
            "Gemma (LiteRT-LM)"
        }
    override val supportsAudio: Boolean = true
    // TASK-1161 review: on the OMNI_RUNNER lane text generation always
    // fails; supportsText must read the lane so the clean refusal path
    // fires instead of a raw exception reaching the user.
    override val supportsText: Boolean
        get() = llmManager.getCurrentBackend() != LlmManager.Backend.OMNI_RUNNER

    override suspend fun initialize(context: Context, config: BackendConfig): Result<Unit> {
        val llmConfig = config as? BackendConfig.LiteRTConfig
            ?: return Result.failure(IllegalArgumentException("Invalid config type for LlmTranscriptionBackend"))

        appContext = context.applicationContext // TASK-1161: captured for the exec lane
        // TASK-1177 gate; see verifyCatalogPins.
        verifyCatalogPins(context, llmConfig.modelPath)?.let { return it }
        val result = llmManager.initialize(context, llmConfig.modelPath)
        if (result.isSuccess && isVibeVoiceModel(llmConfig.modelPath)) {
            Log.i(TAG, "VibeVoice model detected at ${llmConfig.modelPath}; transcription routed to the multi-turn 3.47s-window path")
        }
        return result
    }

    /**
     * TASK-1177: the catalog pin gate for the llm/exec lane, the sherpa
     * loader's TASK-661 contract mirrored here. The gate self-selects: it
     * fires only when the bundle's PARENT DIR names a catalog variant exactly
     * (every Cohere bundle dir does), so the legacy flat Gemma files/ layout
     * and external imports keep today's ungated path. Verdict semantics are
     * the sherpa gate's: unreadable is a load error that must never heal
     * (a transient IO failure is not corruption), corrupt is the TYPED
     * [TranscriptionException.CorruptModelFiles] with the files LEFT ON DISK
     * so the verdict stays repeatable for callers that cannot heal (the
     * benchmark). TASK-986: healed pins REPLACE the catalog pins, so a dir
     * accepted through the pin-override channel keeps loading offline.
     * Returns null when the lane is clear (or ungated).
     */
    private suspend fun verifyCatalogPins(context: Context, modelPath: String): Result<Unit>? =
        withContext(Dispatchers.IO) {
            val dir = File(modelPath).parentFile ?: return@withContext null
            // Review round (TASK-1177): the scan is FAMILY-SCOPED to the
            // litertlm runtime, mirroring the sherpa gate's variantMatchesDir
            // entry scoping. A bare dirName match across every entry would
            // hash a sherpa variant's dir against foreign pins and type a
            // healthy install corrupt (the heal then deletes it).
            val variant = BundledCatalog.entries()
                .filter { it.runtime == "litertlm" }
                .firstNotNullOfOrNull { entry ->
                    entry.variants.firstOrNull { it.dirName == dir.name }
                }
                ?: return@withContext null
            val pins = ModelDirIntegrity.pinnedFiles(variant)
            if (pins.isEmpty()) return@withContext null
            // TASK-1226 slice 1: the acceptance map rides the shipped-pin
            // history after the heal overlay, so an install made on an older
            // shipped pin keeps loading when the catalog re-pins (the gemma-4
            // class, TASK-1222); bytes matching no accepted sha still fail.
            // TASK-1226 slice 3: the acceptance store joins the composition
            // additively (a user-accepted revision keeps loading).
            PinHeals.init(context.filesDir)
            com.antivocale.app.data.download.RevisionAcceptanceStore.init(context.filesDir)
            val verdict = ModelDirIntegrity.split(
                ModelDirIntegrity.verifyAccepted(dir,
                    ModelDirIntegrity.healedAcceptablePinSets(variant, pins)))
            when {
                verdict.unreadable.isNotEmpty() -> Result.failure(TranscriptionException.ModelLoadError(
                    "could not read the model files in ${dir.name}: " +
                        verdict.unreadable.joinToString { "${it.file.name} (${it.reason})" }))
                verdict.corrupt.isNotEmpty() -> Result.failure(TranscriptionException.CorruptModelFiles(
                    "corrupt model files in ${dir.name}: " +
                        verdict.corrupt.joinToString { "${it.file.name} (${it.reason})" }))
                else -> null
            }
        }

    override suspend fun transcribeAudio(samples: FloatArray, sampleRate: Int, prompt: String): Result<TranscriptionResult> {
        // TASK-1161: the omni_runner exec lane (Cohere speech2text bundles).
        // The runner is a whole-file CLI: the in-memory samples are written to
        // a temp WAV and the file path goes to the executor. The runner
        // handles window segmentation internally; no chunking here.
        if (llmManager.getCurrentBackend() == LlmManager.Backend.OMNI_RUNNER) {
            return transcribeViaRunner(samples, sampleRate)
        }
        if (isVibeVoiceModel(llmManager.getModelPath())) {
            // TASK-872: the VibeVoice multi-turn path; each 3.47s window is one
            // conversation turn, and the model emits "Speaker N: text" per turn.
            val windows = VibeVoiceWindowSlicer.sliceToWavWindows(samples, sampleRate)
            return llmManager.generateFromAudioWindows(prompt, windows)
                .mapLegacyNotInitialized()
                .map { text -> TranscriptionResult(text = text) }
        }
        val wavBytes = WavUtils.floatSamplesToWav(samples, sampleRate)
        return llmManager.generateFromAudio(prompt, wavBytes)
            .mapLegacyNotInitialized()
            .map { text -> TranscriptionResult(text = text) }
    }

    /**
     * TASK-1161: the omni_runner exec lane. The samples are written to a
     * temp WAV file (the runner is file-based, the backend interface is
     * PCM-based) and the file goes to [LlmManager.transcribeViaRunner].
     * The temp file is always cleaned up. TASK-1178: cancellation needs no
     * handling here; the executor's per-call watchdog destroys exactly the
     * cancelled call's own subprocess (a request queued behind another
     * decode never started a process, so it has nothing to kill).
     */
    private suspend fun transcribeViaRunner(samples: FloatArray, sampleRate: Int): Result<TranscriptionResult> {
        val context = appContext ?: return Result.failure(
            TranscriptionException.NotInitialized())
        val modelPath = llmManager.getModelPath() ?: return Result.failure(
            TranscriptionException.NotInitialized())
        val durationMs = (samples.size.toLong() * 1000L) / sampleRate
        val tempWav = kotlin.io.path.createTempFile(
            prefix = "omni_runner_", suffix = ".wav").toFile()
        return try {
            tempWav.writeBytes(WavUtils.floatSamplesToWav(samples, sampleRate))
            llmManager.transcribeViaRunner(context, tempWav.absolutePath, durationMs)
                .map { text -> TranscriptionResult(text = text) }
        } finally {
            tempWav.delete()
        }
    }

    /** The application context, captured at initialize time for the exec lane. */
    private var appContext: android.content.Context? = null

    /**
     * TASK-1108 review: LlmManager surfaces a dead engine as a plain
     * IllegalStateException("Model not initialized"), so the pipeline's
     * NotInitialized self-heal never recognized it and an idle-unloaded
     * LLM stint burned every remaining chunk. Map that failure to the
     * typed [TranscriptionException.NotInitialized] every other backend
     * throws, so the heal treats all engines alike. Message-matched
     * deliberately narrow: only the exact not-initialized wording maps.
     */
    private fun <T> Result<T>.mapLegacyNotInitialized(): Result<T> =
        fold(
            onSuccess = { this },
            onFailure = { error ->
                if (error is IllegalStateException &&
                    error.message?.contains("not initialized", ignoreCase = true) == true) {
                    Result.failure(TranscriptionException.NotInitialized())
                } else {
                    this
                }
            },
        )

    override suspend fun generateText(prompt: String): Result<String> {
        return llmManager.generateText(prompt)
    }

    override fun isReady(): Boolean = llmManager.isReady()

    override fun isAudioSupported(): Boolean = llmManager.isAudioSupported()

    override fun unload() {
        llmManager.unload()
    }

    override fun setKeepAliveTimeout(minutes: Int) {
        llmManager.setKeepAliveTimeout(minutes)
    }

    override fun getModelPath(): String? = llmManager.getModelPath()

    /** TASK-644: a native generation is in flight (the withWork bracket). */
    override fun isBusy(): Boolean = llmManager.isBusy()
}
