package com.antivocale.app.transcription

import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.util.SharedAudioHandler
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
 * currently-selected backend. For every caller with no override (History
 * FAB, voice-note grant, folder worker); the share activity keeps the
 * explicit form because it has a real backendOverride decision.
 */
suspend fun TranscriptionBackendManager.preCopyGateForActiveBackend(
    backendRegistry: BackendRegistry,
    preferencesManager: PreferencesManager,
): SharedAudioHandler.PreCopyDurationGate? =
    preCopyGateFor(activeBackendId.value, backendRegistry, preferencesManager)
