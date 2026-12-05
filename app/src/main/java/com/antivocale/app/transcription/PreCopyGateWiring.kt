package com.antivocale.app.transcription

import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.util.SharedAudioHandler
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull

/**
 * [preCopyGateFor]'s result with the identity its verdict keyed on: the
 * llm row's verdict moves with the SELECTED model
 * ([LlmTranscriptionBackend.requiresVadAlignedChunkingFor]), so a caller
 * that STAMPS a terminal refusal with what refused (the folder worker's
 * never-again/re-arm key) must carry this path beside the backend id, or
 * a model-only flip inside that backend keeps every refused file settled.
 * Non-null only for the llm row: every other row's verdict is id-shaped,
 * and stamping a model it ignored would re-arm on variant switches that
 * change nothing. Resolved in ONE pass with the gate, so the gate, the
 * stamp, and the planner's re-arm key cannot disagree when the selection
 * flips mid-scan.
 */
data class PreCopyGateResolution(
    val gate: SharedAudioHandler.PreCopyDurationGate?,
    /** The backend id the resolution resolved for (the stamp key's id half). */
    val backendId: String?,
    /** The SELECTED model path the verdict keyed on (llm row only). */
    val modelPath: String?,
) {
    /**
     * The never-again key a terminal stamp carries for [refusal], a
     * TERMINAL policy refusal
     * ([SharedAudioHandler.CopyResult.isTerminalPolicyRefusal] owns
     * which): the (backendId, modelPath) pair, minted in this ONE place.
     * The model half is non-null only where the verdict keys on the
     * model ([TranscriptionBackendManager.keysVerdictOnModel], the llm
     * row) AND the class is a stable duration refusal (a volatile one
     * never reaches the terminal arm): the ceiling moves with the
     * selected model, while FileTooLarge's byte bound is
     * model-independent and stamps (id, null), which the planner settles
     * under any model.
     */
    fun refusalKey(refusal: SharedAudioHandler.CopyResult): RefusalKey = RefusalKey(
        backendId = backendId,
        modelPath = modelPath?.takeIf {
            refusal is SharedAudioHandler.CopyResult.DurationTooLong
        },
    )
}

/** The settle-key pair a terminal refusal stamp carries; see
 *  [PreCopyGateResolution.refusalKey] for the mint rule. */
data class RefusalKey(
    val backendId: String?,
    val modelPath: String?,
)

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
): SharedAudioHandler.PreCopyDurationGate? =
    preCopyGateResolution(backendId, backendRegistry, preferencesManager).gate

/** The stamping caller's form of [preCopyGateFor]; see
 *  [PreCopyGateResolution] for the model-path half. */
suspend fun TranscriptionBackendManager.preCopyGateResolution(
    backendId: String?,
    backendRegistry: BackendRegistry,
    preferencesManager: PreferencesManager,
): PreCopyGateResolution {
    val descriptor = backendId?.let { backendRegistry.byBackendId(it) }
    val modelPath = descriptor?.modelPathFlow(preferencesManager)?.firstOrNull()
    val inputs = backendId?.let { gateInputsFor(it, modelPath) }
        ?: return PreCopyGateResolution(null, backendId, null)
    return PreCopyGateResolution(
        gate = SharedAudioHandler.PreCopyDurationGate(
            forcesVadAlignedChunking = inputs.forcesVadAlignedChunking,
            maxChunkDurationSeconds = inputs.maxChunkDurationSeconds,
        ),
        backendId = backendId,
        modelPath = modelPath?.takeIf {
            // Blank normalization at the MINT: the folder store decodes a
            // blank back to null (ScheduledFoldersJson's ifBlank), so a ""
            // stamp would compare unequal to its own decoded null on the
            // next scan and re-arm forever. Null here means "no model key"
            // everywhere downstream (stamp, store, planner equality).
            it.isNotBlank() && TranscriptionBackendManager.keysVerdictOnModel(backendId)
        },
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
