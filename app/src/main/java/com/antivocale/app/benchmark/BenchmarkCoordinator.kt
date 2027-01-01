package com.antivocale.app.benchmark

import android.content.Context
import com.antivocale.app.R
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.transcription.BackendConfig
import com.antivocale.app.transcription.BuiltInBackendIds
import com.antivocale.app.transcription.InferenceProvider
import com.antivocale.app.transcription.TranscriptionBackendManager
import com.antivocale.app.transcription.TranscriptionLanguagePolicy
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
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
 * provider resolution), and the Cohere exec-lane routing with its
 * ENTRY-keyed result id. TASK-1178: cancellation is JOB cancellation only;
 * the omni_runner subprocess teardown belongs to OmniRunnerExecutor's
 * per-call watchdog, so this class never kills the shared runner lane.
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
) {

    private data class BenchmarkTarget(
        val backendId: String,
        val modelPath: String,
        val displayName: String,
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
        // TASK-1178: cancelling the previous run's JOB is the whole teardown
        // (the per-call watchdog inside OmniRunnerExecutor destroys exactly
        // the cancelled run's own subprocess; the zero-lane rule in the
        // class KDoc).
        runJob?.cancel()
        ownerScope = scope
        _targetName.value = displayName
        _state.value = BenchmarkState.Idle

        // TASK-1236: backend resolution is suspend (store truth at cold
        // start), so the root gates live INSIDE the run coroutine, never
        // under this dispatch lock. "cohere-transcribe" is a catalog ENTRY
        // id, not a backend id; the registry has no backend by that name, so
        // resolution would answer "unknown backend" and the exec-lane
        // arm below would be unreachable in production.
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
        // user's cancel. TASK-1178: the job cancel unblocks the executor's
        // blocking waitFor by way of OmniRunnerExecutor's per-call watchdog
        // (it destroys the cancelled call's own subprocess, the waitFor
        // returns, and the run tail below RESUMES), so the tail and every
        // error arm must check the cancel state before writing. The job
        // reference is published through the holder so the tail (and the
        // onProgress callbacks, which run synchronously inside runBenchmark
        // in THIS coroutine) can check the cancel state before every write.
        val jobRef = java.util.concurrent.atomic.AtomicReference<Job>()
        runJob = scope.launch(Dispatchers.IO) {
            jobRef.set(currentCoroutineContext()[Job])
            val cancelled = { jobRef.get()?.isActive == false }
            val cohere = BuiltInBackendIds.isCohereTranscribe(backendId)
            val backend = if (cohere) {
                backendManager.getBackend(
                    com.antivocale.app.transcription.LlmTranscriptionBackend.BACKEND_ID)
            } else {
                backendManager.getBackend(backendId)
            }
            if (backend == null) {
                if (!cancelled()) {
                    _state.value = BenchmarkState.Error(
                        appContext.getString(
                            if (cohere) R.string.benchmark_backend_unavailable
                            else R.string.benchmark_unknown_backend,
                            backendId))
                }
                return@launch
            }
            // TASK-853: the harness builds a SHERPA config; whistle (its own
            // engine) is rejected HERE, at the root, so any future entry
            // point cannot re-open the unload-then-fail trap.
            // TASK-1273: the bare llm backend id joins the gate. The generic
            // arm would hand LlmTranscriptionBackend a SherpaOnnxConfig (the
            // config-type failure the SPI op surfaced) only after the manager
            // displaced any warm engine, so the id gets the whistle refusal
            // instead; the Cohere ENTRY id keeps its exec lane above (it
            // resolves THROUGH the llm backend, never as this id).
            if (BuiltInBackendIds.isWhistle(backendId) || BuiltInBackendIds.isTinyAsr(backendId) ||
                BuiltInBackendIds.isLlm(backendId)) {
                if (!cancelled()) {
                    _state.value = BenchmarkState.Error(
                        appContext.getString(R.string.benchmark_unsupported_engine))
                }
                return@launch
            }
            // Review F6: the rerun target is set only AFTER the gates, so a
            // rejected engine never becomes a rerunnable error loop. Check
            // and write ride ONE critical section: both cancel paths mutate
            // runJob under this lock, so a guard outside it could pass and be
            // preempted by a supersede, landing a stale rerun target (the
            // TASK-1140 dispatch-window TOCTOU family). cancelled() reads only
            // non-blocking state, safe under the monitor.
            synchronized(lock) {
                if (!cancelled()) lastTarget = BenchmarkTarget(backendId, modelPath, displayName)
            }

            val target = if (cohere) {
                // TASK-1178 finding 4: the two failure causes are distinct
                // user problems and must not share a message. A missing
                // bundle FILE is a model-files problem (re-download can fix
                // it); a missing llm BACKEND is an engine-availability
                // problem no re-download ever fixes.
                val bundleFile = resolveBundleFile(modelPath)
                if (bundleFile == null) {
                    if (!cancelled()) {
                        _state.value = BenchmarkState.Error(
                            appContext.getString(R.string.benchmark_model_folder_missing, backendId))
                    }
                    return@launch
                }
                // The result must be keyed by the ENTRY id, never the llm
                // backend id: a shared key would let a Cohere run overwrite
                // the Gemma card's cached benchmark result.
                RunTarget(backend,
                    BackendConfig.LiteRTConfig(modelPath = bundleFile.absolutePath),
                    backendId)
            } else {
                val cfg = buildConfig(backendId, modelPath, cancelled) ?: return@launch
                RunTarget(backend, cfg, backendId)
            }

            // TASK-1341: runBenchmark RETHROWS the CancellationException (the
            // TASK-1313 engine-lane alignment), so this catch is the run's CE
            // terminal. A CE while the job is already cancelling is the
            // caller's cancel: rethrow it (cancelBenchmark wrote Idle
            // synchronously; an Error write here would speak over the user's
            // cancel). An INNER cancellation with the run job still alive
            // (engine-born inside the initialize or decode chain) used to die
            // cancelled with the fold unreached, stranding
            // BenchmarkState.Running forever (the endless-spinner class the
            // TASK-1337 twin closed on the transcription side); it lands Error
            // like any engine failure.
            val result = try {
                benchmarkManager.runBenchmark(
                    backend = target.runBackend,
                    config = target.config,
                    onProgress = { progress ->
                        if (!cancelled()) {
                            _state.value = BenchmarkState.Running(progress)
                        }
                    },
                    resultModelId = target.resultModelId,
                )
            } catch (e: CancellationException) {
                if (cancelled()) throw e
                _state.value = BenchmarkState.Error(e.message
                    ?: appContext.getString(R.string.benchmark_failed))
                return@launch
            }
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
    private suspend fun buildConfig(
        backendId: String,
        modelPath: String,
        cancelled: () -> Boolean,
    ): BackendConfig? {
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
                    // Review round (TASK-1178): every error write in the run
                    // coroutine checks the cancel state, so a superseded run
                    // cannot land its Error over the next run's state. A
                    // vanished RECORD is a data problem (the wiped-imports
                    // class), not a folder the user can re-download by name:
                    // the same distinct-message rule as the llm arm.
                    if (!cancelled()) {
                        _state.value = BenchmarkState.Error(
                            appContext.getString(R.string.benchmark_backend_unavailable, backendId))
                    }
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
                if (!cancelled()) {
                    _state.value = BenchmarkState.Error(
                        appContext.getString(R.string.benchmark_unsupported_engine))
                }
                return null
            }
            BackendConfig.SherpaOnnxConfig(
                modelDir = modelPath,
                numThreads = threadCount,
                // TASK-1409 B1-fix (rule 1b): the benchmark measures with
                // the SAME coerced pin the transcription load would use.
                language = TranscriptionLanguagePolicy.resolveForEntry(
                    phoneLanguage = com.antivocale.app.util.LocaleManager.phoneLanguage(appContext),
                    entry = entry,
                    preference = lang,
                    knownLanguages = TranscriptionLanguagePolicy.offeredLanguages(modelPath, entry),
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
        // Review F1: the job cancel is required, not just the state reset
        // (the fold must not overwrite the cancelled state or persist a
        // result the user cancelled); the executor watchdog unblocks the
        // blocking waitFor so the job actually stops.
        job.cancel()
        runJob = null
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
            runJob?.cancel()
        }
        if (mine && runJob?.isActive != true) {
            _state.value = BenchmarkState.Idle
            _targetName.value = ""
            lastTarget = null
        }
    }
}
