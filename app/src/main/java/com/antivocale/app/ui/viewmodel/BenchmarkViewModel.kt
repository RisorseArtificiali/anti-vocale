package com.antivocale.app.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.antivocale.app.R
import com.antivocale.app.transcription.BuiltInBackendIds
import com.antivocale.app.benchmark.BenchmarkManager
import com.antivocale.app.benchmark.BenchmarkState
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.transcription.BackendConfig
import com.antivocale.app.transcription.InferenceProvider
import com.antivocale.app.transcription.TranscriptionBackendManager
import com.antivocale.app.transcription.TranscriptionLanguagePolicy
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * ViewModel for the Model tab's benchmark dialog (TASK-260).
 *
 * Owns the benchmark run state and the backend-id to [BackendConfig] mapping;
 * the measurement itself (timing, memory, result persistence) lives in
 * [BenchmarkManager].
 */
@HiltViewModel
class BenchmarkViewModel @Inject constructor(
    private val benchmarkManager: BenchmarkManager,
    private val backendManager: TranscriptionBackendManager,
    private val preferencesManager: PreferencesManager,
    // 2026-10-08: the external-record benchmark branch resolves the record
    // from the store the same way the orchestrator's load path does.
    private val externalModelStore: com.antivocale.app.data.ExternalModelStore,
    // TASK-547: the phone-locale pin needs the DEVICE locale; the benchmark
    // must resolve it exactly like the orchestrator load path does.
    @dagger.hilt.android.qualifiers.ApplicationContext private val appContext: android.content.Context,
    // TASK-1176: the Cohere exec lane drives the SAME llm backend instance
    // the orchestrator uses (a speech2text bundle routes initialize to the
    // OMNI_RUNNER lane, transcribeAudio dispatches the omni_runner
    // subprocess); cancel must destroy that runner's PROCESS, not just the
    // coroutine, so the manager's cancelRunner rides the VM directly.
    private val llmManager: com.antivocale.app.manager.LlmManager,
) : ViewModel() {

    private data class BenchmarkTarget(
        val backendId: String,
        val modelPath: String,
        val displayName: String,
        // TASK-1176 review F3: the runner kill rides this flag (only an
        // in-flight EXEC-LANE run owns the omni_runner subprocess).
        val execLane: Boolean = false
    )

    private val _benchmarkState = MutableStateFlow<BenchmarkState>(BenchmarkState.Idle)
    val benchmarkState: StateFlow<BenchmarkState> = _benchmarkState.asStateFlow()

    private val _benchmarkTargetName = MutableStateFlow("")
    val benchmarkTargetName: StateFlow<String> = _benchmarkTargetName.asStateFlow()

    private var benchmarkJob: Job? = null
    private var lastBenchmarkTarget: BenchmarkTarget? = null

    fun startBenchmark(backendId: String, modelPath: String, displayName: String) {
        // Review F3: the runner kill rides the PREVIOUS target's lane and
        // only while that run is genuinely in flight; the kill must happen
        // BEFORE the job cancel (cancel flips isActive, and a cancelled job
        // waiting in the executor's blocking waitFor still owns the process).
        val previousTarget = lastBenchmarkTarget
        val previousInFlight = benchmarkJob?.isActive == true
        benchmarkJob?.cancel()
        if (previousInFlight && previousTarget?.execLane == true) {
            llmManager.cancelRunner()
        }
        _benchmarkTargetName.value = displayName
        _benchmarkState.value = BenchmarkState.Idle

        val backend = backendManager.getBackend(backendId) ?: run {
            _benchmarkState.value = BenchmarkState.Error(
                appContext.getString(R.string.benchmark_unknown_backend, backendId))
            return
        }
        // TASK-853: the harness builds a SHERPA config; whistle (its own
        // engine) is rejected HERE, at the root, so any future entry
        // point cannot re-open the unload-then-fail trap.
        if (BuiltInBackendIds.isWhistle(backendId)) {
            _benchmarkState.value = BenchmarkState.Error(
                appContext.getString(R.string.benchmark_unsupported_engine))
            return
        }

        // Review F6: the rerun target is set only AFTER the gates, so a
        // rejected engine never becomes a rerunnable error loop.
        lastBenchmarkTarget = BenchmarkTarget(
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
        benchmarkJob = viewModelScope.launch(Dispatchers.IO) {
            jobRef.set(kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job])
            val (runBackend, config, resultModelId) = if (BuiltInBackendIds.isCohereTranscribe(backendId)) {
                val bundleFile = resolveBundleFile(modelPath)
                val llmBackend = backendManager.getBackend(
                    com.antivocale.app.transcription.LlmTranscriptionBackend.BACKEND_ID)
                if (bundleFile == null || llmBackend == null) {
                    _benchmarkState.value = BenchmarkState.Error(
                        appContext.getString(R.string.benchmark_model_folder_missing, backendId))
                    return@launch
                }
                // The result must be keyed by the ENTRY id, never the llm
                // backend id: a shared key would let a Cohere run overwrite
                // the Gemma card's cached benchmark result.
                Triple(llmBackend,
                    BackendConfig.LiteRTConfig(modelPath = bundleFile.absolutePath),
                    backendId)
            } else {
                val cfg = buildConfig(backendId, modelPath) ?: return@launch
                Triple(backend, cfg, backendId)
            }

            val cancelled = { jobRef.get()?.isActive == false }
            val result = benchmarkManager.runBenchmark(
                backend = runBackend,
                config = config,
                onProgress = { progress ->
                    if (!cancelled()) {
                        _benchmarkState.value = BenchmarkState.Running(progress)
                    }
                },
                resultModelId = resultModelId,
            )
            if (!cancelled()) {
                _benchmarkState.value = result.fold(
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
                    _benchmarkState.value = BenchmarkState.Error(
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
                _benchmarkState.value = BenchmarkState.Error(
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

    fun rerunBenchmark() {
        val target = lastBenchmarkTarget ?: return
        startBenchmark(target.backendId, target.modelPath, target.displayName)
    }

    fun cancelBenchmark() {
        val job = benchmarkJob ?: return
        val inFlight = job.isActive
        val execLane = lastBenchmarkTarget?.execLane == true
        // Review F1: cancel the job TOO (the fold must not overwrite the
        // cancelled state or persist a result the user cancelled); the
        // runner kill (review F3: only for an in-flight EXEC-LANE run)
        // unblocks the blocking waitFor so the cancelled job actually
        // stops.
        job.cancel()
        benchmarkJob = null
        if (inFlight && execLane) {
            llmManager.cancelRunner()
        }
        _benchmarkState.value = BenchmarkState.Idle
    }

    /**
     * TASK-1176: the litertlm bundle FILE inside the variant directory the
     * ModelTab click passes (the downloader resolves the dir, the LiteRT
     * config needs the file). First match wins: a variant directory carries
     * exactly one bundle by catalog contract.
     */
    @androidx.annotation.VisibleForTesting
    internal fun resolveBundleFile(dirPath: String): java.io.File? =
        java.io.File(dirPath).takeIf { it.isDirectory }?.walkTopDown()
            ?.firstOrNull { it.isFile && it.name.endsWith(".litertlm") }

    fun dismissBenchmark() {
        _benchmarkState.value = BenchmarkState.Idle
        _benchmarkTargetName.value = ""
    }

    override fun onCleared() {
        super.onCleared()
        // Same gap as cancelBenchmark: a VM cleared mid-exec-lane run leaves
        // the subprocess decoding to completion with the result discarded.
        if (benchmarkJob?.isActive == true) {
            llmManager.cancelRunner()
        }
        benchmarkJob?.cancel()
    }

}
