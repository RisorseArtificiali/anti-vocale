package com.antivocale.app.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.antivocale.app.benchmark.BenchmarkCoordinator
import com.antivocale.app.benchmark.BenchmarkState
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow

/**
 * ViewModel for the Model tab's benchmark dialog (TASK-260).
 *
 * TASK-912: a thin relay over [BenchmarkCoordinator], the ONE benchmark
 * engine (gates, config assembly, the Cohere exec lane, the cancel race)
 * the test SPI's benchmark op also drives. The measurement itself (timing,
 * memory, result persistence) still lives in
 * [com.antivocale.app.benchmark.BenchmarkManager]; this class binds the
 * engine's state to the dialog's lifetime (viewModelScope) and nothing
 * else, so button and op cannot drift apart.
 */
@HiltViewModel
class BenchmarkViewModel @Inject constructor(
    private val coordinator: BenchmarkCoordinator,
) : ViewModel() {

    val benchmarkState: StateFlow<BenchmarkState> = coordinator.state
    val benchmarkTargetName: StateFlow<String> = coordinator.targetName

    fun startBenchmark(backendId: String, modelPath: String, displayName: String) =
        coordinator.startBenchmark(backendId, modelPath, displayName, viewModelScope)

    fun rerunBenchmark() = coordinator.rerunBenchmark(viewModelScope)

    // Returns whether a run was actually cancelled (review R3); the dialog
    // ignores it, the SPI op reports it.
    fun cancelBenchmark() = coordinator.cancelBenchmark()

    fun dismissBenchmark() = coordinator.dismissBenchmark(viewModelScope)

    override fun onCleared() {
        super.onCleared()
        // The dialog's scope is gone: cancel this scope's own run (never an
        // async-lane run the SPI started) and clear the presentation state.
        coordinator.ownerCleared(viewModelScope)
    }
}
