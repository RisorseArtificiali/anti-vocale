package com.antivocale.app.transcription

import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.util.SharedAudioHandler
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull

/**
 * TASK-1129 wiring: the ONE resolution shape every copyToAppStorage caller
 * shares (share activity, History FAB, voice-note grant, folder worker).
 * [backendId] is the backend the request will run on (null = none
 * configured); the result maps [GateInputs] field for field onto the
 * copy-time probe's gate. Null (unknown backend) skips the probe, the
 * pre-wiring behavior: an unresolvable gate cannot honestly predict the
 * decode path. The model-path read is the TASK-873 rule (the llm row keys
 * on the SELECTED model, not the resident engine), the same cold query the
 * long-audio dialog runs. Suspending: that read is a DataStore flow's
 * first value; transcription depending on util is the allowed direction,
 * so this mapper lives next to [GateInputs], not in util.
 */
suspend fun TranscriptionBackendManager.preCopyGateFor(
    backendId: String?,
    backendRegistry: BackendRegistry,
    preferencesManager: PreferencesManager,
): SharedAudioHandler.PreCopyDurationGate? {
    val descriptor = backendId?.let { backendRegistry.byBackendId(it) }
    val modelPath = descriptor?.modelPathFlow(preferencesManager)?.firstOrNull()
    val inputs = backendId?.let { gateInputsFor(it, modelPath) } ?: return null
    return SharedAudioHandler.PreCopyDurationGate(
        forcesVadAlignedChunking = inputs.forcesVadAlignedChunking,
        maxChunkDurationSeconds = inputs.maxChunkDurationSeconds,
    )
}

/**
 * The zero-decision shape of [preCopyGateFor]: the request runs on the
 * SELECTED preference backend, the same id the orchestrator resolves for
 * an override-less enqueue (TASK-873: the backend the request WILL run
 * on, not the resident engine, which can lag the selection or sit
 * unloaded). For every caller with no override that needs no id of its
 * own (History FAB, voice-note grant); the folder worker keeps the
 * explicit per-scan form because it stamps the id, and the share
 * activity keeps the explicit form because it has a real
 * backendOverride decision. A blank selection (auto) or an id the
 * registry lacks resolves no descriptor, so the probe is skipped
 * (fail-open: the post-copy decode gates still refuse the staged file).
 */
suspend fun TranscriptionBackendManager.preCopyGateForSelectedBackend(
    backendRegistry: BackendRegistry,
    preferencesManager: PreferencesManager,
): SharedAudioHandler.PreCopyDurationGate? =
    preCopyGateFor(
        preferencesManager.transcriptionBackend.first(),
        backendRegistry,
        preferencesManager,
    )
