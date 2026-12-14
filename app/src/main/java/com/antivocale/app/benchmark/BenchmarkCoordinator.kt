package com.antivocale.app.benchmark

import android.content.Context
import com.antivocale.app.R
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.manager.LlmManager
import com.antivocale.app.transcription.BackendConfig
import com.antivocale.app.transcription.BuiltInBackendIds
import com.antivocale.app.transcription.InferenceProvider
import com.antivocale.app.transcription.TranscriptionBackendManager
import com.antivocale.app.transcription.TranscriptionLanguagePolicy
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * TASK-912: the ONE benchmark engine behind the Model tab's benchmark
 * button AND the test SPI's benchmark op. Extracted verbatim from
 * [com.antivocale.app.ui.viewmodel.BenchmarkViewModel] (which had been the
 * only starter): the gates, the config assembly (prefs + language policy +
 * provider resolution), the Cohere exec-lane routing with its ENTRY-keyed
 * result id, and the cancel race that kills the omni_runner subprocess.
 * The honesty rule this protects: whatever starts a benchmark, the button
 * or a script, it measures the same thing through the same assembly (no
 * parallel SPI-side config builder can drift from the dialog's).
 *
 * The caller owns the coroutine scope (the ViewModel passes its
 * viewModelScope, the SPI its async lane); this class owns the run: ONE
 * process-wide benchmark at a time, mirroring [BenchmarkManager.running].
 * Presentation is read off [state] and [targetName]; the ViewModel relays
 * them into the dialog, the SPI renders them as JSON.
 */
@Singleton
class BenchmarkCoordinator @Inject constructor(
    private val benchmarkManager: BenchmarkManager,
    private val backendManager: TranscriptionBackendManager,
    private val preferencesManager: PreferencesManager,
    // 2026-10-08: the external-record benchmark branch resolves the record
    // from the store the same way the orchestrator's load path does.
    private val externalModelStore: ExternalModelStore,
    // TASK-547: the phone-locale pin needs the DEVICE locale; the benchmark
    // must resolve it exactly like the orchestrator load path does.
    @ApplicationContext private val appContext: Context,
    // TASK-1176: the Cohere exec lane drives the SAME llm backend instance
    // the orchestrator uses (a speech2text bundle routes initialize to the
    // OMNI_RUNNER lane, transcribeAudio dispatches the omni_runner
    // subprocess); cancel must destroy that runner's PROCESS, not just the
    // coroutine, so cancelRunner rides here.
    private val llmManager: LlmManager,
) {

    private data class BenchmarkTarget(
        val backendId: String,
        val modelPath: String,
        val displayName: String,
        // TASK-1176 review F3: the runner kill rides this flag (only an
        // in-flight EXEC-LANE run owns the omni_runner subprocess).
        val execLane: Boolean = false,
    )

    /** /simplify: the run's resolved pieces, named instead of a Triple whose slots only line up by position. */
    private data class RunTarget(
        val runBackend: com.antivocale.app.transcription.TranscriptionBackend,
        val config: BackendConfig,
        val resultModelId: String,
    )

    private val _state = MutableStateFlow<BenchmarkState>(BenchmarkState.Idle)
    val state: StateFlow<BenchmarkState> = _state.asStateFlow()

    private val _targetName = MutableStateFlow("")
    val targetName: StateFlow<String> = _targetName.asStateFlow()

    // TASK-912 review R1: this singleton is written from TWO lanes - the
    // dialog on Main (button, cancel, onCleared) and the SPI benchmark op on
    // the receiver's IO lane - so every mutation section is serialized behind
    // one lock and every field is @Volatile for the cross-thread reads
    // (the state polls). The sections are short and non-suspending (launch
    // only schedules), so a monitor is correct here.
    private val lock = Any()

    @Volatile
    private var runJob: Job? = null
    @Volatile
    private var lastTarget: BenchmarkTarget? = null

    /** The scope that started the current run (ownerCleared's identity check). */
    @Volatile
    private var ownerScope: CoroutineScope? = null

    fun startBenchmark(backendId: String, modelPath: String, displayName: String, scope: CoroutineScope) = synchronized(lock) {
        // Review F3: the runner kill rides the PREVIOUS target's lane and
        // only while that run is genuinely in flight; the kill must happen
        // BEFORE the job cancel (cancel flips isActive, and a cancelled job
        // waiting in the executor's blocking waitFor still owns the process).
        val previousTarget = lastTarget
        val previousInFlight = runJob?.isActive == true
        runJob?.cancel()
        if (previousInFlight && previousTarget?.execLane == true) {
            llmManager.cancelRunner()
        }
        ownerScope = scope
        _targetName.value = displayName
        _state.value = BenchmarkState.Idle

        val backend = backendManager.getBackend(backendId) ?: run {
            _state.value = BenchmarkState.Error(
                appContext.getString(R.string.benchmark_unknown_backend, backendId))
            return
        }
        // TASK-853: the harness builds a SHERPA config; whistle (its own
        // engine) is rejected HERE, at the root, so any future entry
        // point cannot re-open the unload-then-fail trap.
        if (BuiltInBackendIds.isWhistle(backendId)) {
            _state.value = BenchmarkState.Error(
                appContext.getString(R.string.benchmark_unsupported_engine))
            return
        }

        // Review F6: the rerun target is set only AFTER the gates, so a
        // rejected engine never becomes a rerunnable error loop.
        lastTarget = BenchmarkTarget(
            backendId, modelPath, displayName,
            execLane = BuiltInBackendIds.isCohereTranscribe(backendId))

        // TASK-1176: the Cohere exec lane. The llm backend instance IS the
        // exec lane once initialized on a speech2text bundle (the LiteRT
        // init routes to OMNI_RUNNER, transcribeAudio dispatches the
        // omni_runner subprocess), so the SAME runBenchmark state machine
        // measures it honestly: wall time around the subprocess decode over
        // the bench sample, RTF derived from the sample duration. The
        // ModelTab click passes the variant's DIR path (the downloader
        // contract); the LiteRT config needs the litertlm FILE inside it.
        // Resolved on IO (a directory walk), inside the ONE launch block
        // below so both arms share the run/fold tail.
        // TASK-1176 lead review F3: a cancelled run must not speak AFTER the
        // user's cancel. Killing the runner subprocess (cancelBenchmark)
        // unblocks the executor's waitFor with a non-zero exit, so the run
        // tail below RESUMES and its fold would overwrite the Idle the
        // cancel just wrote. The job reference is published through the
        // holder so the tail (and the onProgress callbacks, which run
        // synchronously inside runBenchmark in THIS coroutine) can check the
        // cancel state before every write. Same race exists pre-branch on
        // the sherpa lanes (pre-existing; recorded in the task notes).
        val jobRef = java.util.concurrent.atomic.AtomicReference<Job>()
        runJob = scope.launch(Dispatchers.IO) {
            jobRef.set(currentCoroutineContext()[Job])
            val target = if (BuiltInBackendIds.isCohereTranscribe(backendId)) {
                val bundleFile = resolveBundleFile(modelPath)
                val llmBackend = backendManager.getBackend(
                    com.antivocale.app.transcription.LlmTranscriptionBackend.BACKEND_ID)
                if (bundleFile == null || llmBackend == null) {
                    _state.value = BenchmarkState.Error(
                        appContext.getString(R.string.benchmark_model_folder_missing, backendId))
                    return@launch
                }
                // The result must be keyed by the ENTRY id, never the llm
                // backend id: a shared key would let a Cohere run overwrite
                // the Gemma card's cached benchmark result.
                RunTarget(llmBackend,
                    BackendConfig.LiteRTConfig(modelPath = bundleFile.absolutePath),
                    backendId)
            } else {
                val cfg = buildConfig(backendId, modelPath) ?: return@launch
                RunTarget(backend, cfg, backendId)
            }

            val cancelled = { jobRef.get()?.isActive == false }
            val result = benchmarkManager.runBenchmark(
                backend = target.runBackend,
                config = target.config,
                onProgress = { progress ->
                    if (!cancelled()) {
                        _state.value = BenchmarkState.Running(progress)
                    }
                },
                resultModelId = target.resultModelId,
            )
            if (!cancelled()) {
                _state.value = result.fold(
                    onSuccess = { BenchmarkState.Complete(it) },
                    onFailure = { BenchmarkState.Error(it.message
                        ?: appContext.getString(R.string.benchmark_failed)) }
                )
            }
        }
    }

    /**
     * The generic path's config assembly (prefs reads + language resolution),
     * extracted from the launch body: the exec-lane arm and this builder are
     * the only per-id differences between the two routes. Returns null after
     * reporting the error state (missing record, unsupported engine).
     */
    private suspend fun buildConfig(backendId: String, modelPath: String): BackendConfig? {
        val threadCount = preferencesManager.threadCount.first()
        val providerPref = preferencesManager.inferenceProvider.first()
        val resolvedProvider = InferenceProvider.resolve(providerPref)

        val lang = preferencesManager.transcriptionLanguage.first()
        // Same language resolution as the orchestrator's load path: the
        // benchmark must measure what transcription would actually run
        // with, and the "system" default must never reach the recognizer
        // as a literal language code.
        return if (backendId.startsWith(com.antivocale.app.data.ExternalModelRecord.BACKEND_ID_PREFIX)) {
            // 2026-10-08: external records load through ExternalConfig
            // (the record carries family/modelType/options); the old
            // SherpaOnnxConfig path only resolved bundled-catalog ids.
            val record = externalModelStore.byId(
                backendId.removePrefix(com.antivocale.app.data.ExternalModelRecord.BACKEND_ID_PREFIX))
                ?: run {
                    _state.value = BenchmarkState.Error(
                        appContext.getString(R.string.benchmark_model_folder_missing, backendId))
                    return null
                }
            // KEEP IN SYNC with the orchestrator's loadExternalBackend
            // config assembly (same prefix strip, byId, language
            // resolution): the benchmark must measure what transcription
            // would actually run with.
            BackendConfig.ExternalConfig(
                record = record,
                numThreads = threadCount,
                languageOverride = TranscriptionLanguagePolicy.externalOverride(
                    record,
                    preference = lang,
                    phoneLanguage = com.antivocale.app.util.LocaleManager.phoneLanguage(appContext),
                ),
                provider = resolvedProvider,
            )
        } else {
            val entry = BundledCatalog.byId(backendId) ?: run {
                _state.value = BenchmarkState.Error(
                    appContext.getString(R.string.benchmark_unsupported_engine))
                return null
            }
            BackendConfig.SherpaOnnxConfig(
                modelDir = modelPath,
                numThreads = threadCount,
                language = TranscriptionLanguagePolicy.resolveForEntry(
                    phoneLanguage = com.antivocale.app.util.LocaleManager.phoneLanguage(appContext),
                    entry = entry,
                    preference = lang,
                ),
                provider = resolvedProvider
            )
        }
    }

    fun rerunBenchmark(scope: CoroutineScope) {
        val target = synchronized(lock) { lastTarget } ?: return
        startBenchmark(target.backendId, target.modelPath, target.displayName, scope)
    }

    /**
     * Review R3: returns whether a genuinely in-flight run was cancelled,
     * computed INSIDE the same critical section as the cancel itself (a
     * pre-snapshot would answer true for a run that finished in between).
     * The SPI op reports it; the dialog ignores the value.
     */
    fun cancelBenchmark(): Boolean = synchronized(lock) {
        val job = runJob ?: return false
        val inFlight = job.isActive
        val execLane = lastTarget?.execLane == true
        // Review F1: cancel the job TOO (the fold must not overwrite the
        // cancelled state or persist a result the user cancelled); the
        // runner kill (review F3: only for an in-flight EXEC-LANE run)
        // unblocks the blocking waitFor so the cancelled job actually
        // stops.
        job.cancel()
        runJob = null
        if (inFlight && execLane) {
            llmManager.cancelRunner()
        }
        _state.value = BenchmarkState.Idle
        inFlight
    }

    /**
     * TASK-1176: the litertlm bundle FILE inside the variant directory the
     * ModelTab click passes (the downloader resolves the dir, the LiteRT
     * config needs the file). First match wins: a variant directory carries
     * exactly one bundle by catalog contract.
     */
    @androidx.annotation.VisibleForTesting
    internal fun resolveBundleFile(dirPath: String): java.io.File? =
        com.antivocale.app.transcription.LlmTranscriptionBackend
            .litertlmBundleIn(java.io.File(dirPath))

    /**
     * Review R2: the dismiss is scope-aware, like [ownerCleared]. Closing
     * the dialog must not wipe the presentation under a FOREIGN run (an
     * SPI-lane benchmark in flight would read idle until its next progress
     * write); the owner's dismiss resets as before.
     */
    fun dismissBenchmark(scope: CoroutineScope) = synchronized(lock) {
        if (runJob?.isActive != true || ownerScope === scope) {
            _state.value = BenchmarkState.Idle
            _targetName.value = ""
        }
    }

    /**
     * The ViewModel's onCleared half (the scope that owned the dialog run
     * is going away). Cancels ONLY that scope's run (an async-lane run the
     * SPI started must survive a tab navigation); when the OWNER clears and
     * nothing is left in flight, the presentation state resets so the next
     * dialog composes fresh, exactly as a per-ViewModel state flow died
     * with the ViewModel before the extraction. Review R4: a non-owner
     * clear resets nothing (an unrelated tab navigation must not erase an
     * SPI run's rerun target or its completed result).
     */
    fun ownerCleared(scope: CoroutineScope) = synchronized(lock) {
        val mine = ownerScope === scope
        if (mine && runJob?.isActive == true) {
            // Same gap as cancelBenchmark: a VM cleared mid-exec-lane run
            // leaves the subprocess decoding to completion with the result
            // discarded.
            if (lastTarget?.execLane == true) {
                llmManager.cancelRunner()
            }
            runJob?.cancel()
        }
        if (mine && runJob?.isActive != true) {
            _state.value = BenchmarkState.Idle
            _targetName.value = ""
            lastTarget = null
        }
    }
}
