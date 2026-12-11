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
) : ViewModel() {

    private data class BenchmarkTarget(
        val backendId: String,
        val modelPath: String,
        val displayName: String
    )

    private val _benchmarkState = MutableStateFlow<BenchmarkState>(BenchmarkState.Idle)
    val benchmarkState: StateFlow<BenchmarkState> = _benchmarkState.asStateFlow()

    private val _benchmarkTargetName = MutableStateFlow("")
    val benchmarkTargetName: StateFlow<String> = _benchmarkTargetName.asStateFlow()

    private var benchmarkJob: Job? = null
    private var lastBenchmarkTarget: BenchmarkTarget? = null

    fun startBenchmark(backendId: String, modelPath: String, displayName: String) {
        benchmarkJob?.cancel()
        lastBenchmarkTarget = BenchmarkTarget(backendId, modelPath, displayName)
        _benchmarkTargetName.value = displayName
        _benchmarkState.value = BenchmarkState.Idle

        val backend = backendManager.getBackend(backendId) ?: run {
            _benchmarkState.value = BenchmarkState.Error(
                appContext.getString(R.string.benchmark_unknown_backend, backendId))
            return
        }
        // TASK-853: the harness builds a SHERPA config; whistle (its own
        // engine) is rejected HERE, at the root, so any future entry
        // point cannot re-open the unload-then-fail trap. TASK-1161: the
        // same rejection covers the Cohere exec lane (the runner has no
        // benchmark harness; the catalog id would assemble a sherpa
        // config over a litertlm file).
        if (BuiltInBackendIds.isWhistle(backendId) ||
            BuiltInBackendIds.isCohereTranscribe(backendId)
        ) {
            _benchmarkState.value = BenchmarkState.Error(
                appContext.getString(R.string.benchmark_unsupported_engine))
            return
        }

        benchmarkJob = viewModelScope.launch(Dispatchers.IO) {
            val threadCount = preferencesManager.threadCount.first()
            val providerPref = preferencesManager.inferenceProvider.first()
            val resolvedProvider = InferenceProvider.resolve(providerPref)

            val lang = preferencesManager.transcriptionLanguage.first()
            // Same language resolution as the orchestrator's load path: the
            // benchmark must measure what transcription would actually run
            // with, and the "system" default must never reach the recognizer
            // as a literal language code.
            val config = if (backendId.startsWith(com.antivocale.app.data.ExternalModelRecord.BACKEND_ID_PREFIX)) {
                // 2026-10-08: external records load through ExternalConfig
                // (the record carries family/modelType/options); the old
                // SherpaOnnxConfig path only resolved bundled-catalog ids.
                val record = externalModelStore.byId(
                    backendId.removePrefix(com.antivocale.app.data.ExternalModelRecord.BACKEND_ID_PREFIX))
                    ?: run {
                        _benchmarkState.value = BenchmarkState.Error(
                            appContext.getString(R.string.benchmark_model_folder_missing, backendId))
                        return@launch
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
                    return@launch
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

            val result = benchmarkManager.runBenchmark(backend, config) { progress ->
                _benchmarkState.value = BenchmarkState.Running(progress)
            }
            _benchmarkState.value = result.fold(
                onSuccess = { BenchmarkState.Complete(it) },
                onFailure = { BenchmarkState.Error(it.message
                    ?: appContext.getString(R.string.benchmark_failed)) }
            )
        }
    }

    fun rerunBenchmark() {
        val target = lastBenchmarkTarget ?: return
        startBenchmark(target.backendId, target.modelPath, target.displayName)
    }

    fun cancelBenchmark() {
        benchmarkJob?.cancel()
        benchmarkJob = null
        _benchmarkState.value = BenchmarkState.Idle
    }

    fun dismissBenchmark() {
        _benchmarkState.value = BenchmarkState.Idle
        _benchmarkTargetName.value = ""
    }

    override fun onCleared() {
        super.onCleared()
        benchmarkJob?.cancel()
    }

}
