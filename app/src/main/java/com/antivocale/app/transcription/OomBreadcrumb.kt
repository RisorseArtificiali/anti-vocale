package com.antivocale.app.transcription

import android.content.Context
import android.util.Log
import com.antivocale.app.R
import com.antivocale.app.audio.MemoryReadings
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.manager.LlmManager
import com.antivocale.app.util.CrashReporter
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One resident engine as the breadcrumb and the memory panel name it: the
 * registry backend id (externals carry their `external:<id>`) plus the
 * user-visible display name (TASK-679).
 */
data class ResidentEngine(
    val id: String,
    val displayName: String,
)

/**
 * TASK-679: the post-OOM breadcrumb. When a transcription dies on an
 * OOM-class failure ([TranscriptionOrchestrator]'s OutOfMemoryError catch and
 * the memory-class failure arms), one scrubbed line records every engine that
 * was resident at that moment plus the shape of the request that tipped the
 * device, so the next occurrence is attributable on-device (the TASK-631
 * calibration audit stalled exactly on this blind spot).
 *
 * Scrub contract (AC#3), enforced by construction: the [Snapshot] has NO
 * field transcript text can flow through, and every free-text token passes
 * [scrubToken] (path reduced to its last segment, whitespace collapsed,
 * length capped). The persisted line is capped at [MAX_LENGTH] characters.
 */
object OomBreadcrumb {

    /** Cap on the persisted line: the preference value stays small (AC#3). */
    const val MAX_LENGTH = 1024

    /** Cap per free-text token (ids, display names). */
    private const val TOKEN_CAP = 64

    private const val MB = 1024L * 1024L

    /** The scrubbed inputs of one breadcrumb line. */
    data class Snapshot(
        /** Exception class at the failure point ("OutOfMemoryError"). */
        val errorClass: String,
        /** Engines resident when the device tipped. */
        val residentEngines: List<ResidentEngine>,
        /** [MemoryReadings.availableRamBytes] at failure, null when unreadable. */
        val freeRamBytes: Long?,
        /** [MemoryReadings.totalRamBytes] at failure, null when unreadable. */
        val totalRamBytes: Long?,
        /** The backend the failing request was running ("the load that tipped"). */
        val requestBackendId: String?,
        /** Container-metadata audio duration in seconds, when already known. */
        val audioDurationSeconds: Double?,
        /** Effective-VAD approximation at failure time; null when unresolved. */
        val vadEnabled: Boolean?,
        /**
         * TASK-1364: which memory gate refused, when this breadcrumb is a
         * memory-protection REFUSAL rather than a real OOM (null for real
         * OOMs and for the post-OOM wrap, which is not a refusal).
         */
        val refusalGate: MemoryRefusalGate? = null,
        /**
         * TASK-1364: the required figure the refusing gate compared the
         * available memory against, bytes; null when not a refusal.
         */
        val requiredBytes: Long? = null,
    )

    /** Pure builder: scrubbed inputs in, one capped key=value line out. */
    fun build(snapshot: Snapshot): String = buildString {
        append("oom error=").append(scrubToken(snapshot.errorClass))
        append(" residents=")
        if (snapshot.residentEngines.isEmpty()) {
            append("none")
        } else {
            snapshot.residentEngines.joinTo(this, ",") { engine ->
                "${scrubToken(engine.id)}(${scrubToken(engine.displayName)})"
            }
        }
        append(" ram=")
        if (snapshot.freeRamBytes != null && snapshot.totalRamBytes != null) {
            append("${snapshot.freeRamBytes / MB}/${snapshot.totalRamBytes / MB}MB")
        } else {
            append("unknown")
        }
        snapshot.requestBackendId?.let { append(" req=").append(scrubToken(it)) }
        snapshot.audioDurationSeconds?.let { append(" dur=").append("%.0fs".format(java.util.Locale.US, it)) }
        snapshot.vadEnabled?.let { append(" vad=").append(if (it) "on" else "off") }
        // TASK-1364: refusal identity, closed tokens only. The gate comes
        // from the enum (never free text) and the required figure is the
        // number the refusing gate actually compared; "required" keeps its
        // distance from "req" (the request backend).
        snapshot.refusalGate?.let { append(" gate=").append(gateToken(it)) }
        snapshot.requiredBytes?.let { append(" required=").append(MemoryDiagnosticsState.mb(it)) }
    }.take(MAX_LENGTH)

    /** The closed line token per refusing gate; the enum never serializes itself. */
    private fun gateToken(gate: MemoryRefusalGate): String = when (gate) {
        MemoryRefusalGate.LOAD_PREFLIGHT -> "load-preflight"
        MemoryRefusalGate.DECODE_BAR -> "decode-bar"
    }

    /**
     * The scrub applied to every free-text token: path separators keep only
     * the last segment (a model dir name, never a full path), whitespace
     * collapses to single spaces so the line stays one line, and the token is
     * capped so no field can smuggle bulk content.
     */
    internal fun scrubToken(raw: String): String {
        val flat = raw.replace(Regex("\\s+"), " ").trim()
        val lastSegment = flat.substringAfterLast('/').substringAfterLast('\\')
        return lastSegment.take(TOKEN_CAP)
    }
}

/**
 * TASK-679: captures and persists the breadcrumb, and owns the live residency
 * snapshot the Settings panel renders. One owner so the line written at
 * failure time and the panel the user later reads name engines through the
 * SAME derivation (AC#4: no second observability seam, persistence is a
 * synchronous SharedPreferences commit because the OOM catch site is the last
 * code that runs before the process may die).
 */
@Singleton
class OomBreadcrumbRecorder @Inject constructor(
    private val preferencesManager: PreferencesManager,
    private val backendManager: TranscriptionBackendManager,
    private val llmManager: LlmManager,
    private val backendRegistry: BackendRegistry,
) {
    companion object {
        private const val TAG = "OomBreadcrumbRecorder"
        private const val PREFS_NAME = "oom_breadcrumb"
        private const val KEY_LINE = "last_breadcrumb"
        private const val KEY_AT = "last_breadcrumb_at"

        /**
         * TASK-1364: pure carrier choice shared by the minimal and enriched
         * paths. A gated [TranscriptionException.InsufficientMemory] is a
         * refusal ([isMemoryRefusal]); everything else (a real
         * OutOfMemoryError, the gate-less post-OOM wrap, any other throwable
         * that reached this recorder) is an OOM-class report.
         */
        internal fun telemetryCarrier(error: Throwable, line: String): RuntimeException =
            if (isMemoryRefusal(error)) {
                MemoryProtectionRefusal(line)
            } else {
                OomBreadcrumbReport(line)
            }
    }

    /**
     * Engines resident right now: the active transcription backend (the
     * manager's REAL id for externals, not the engine's "external"
     * placeholder) plus the LLM when [LlmManager] holds an engine. Display
     * names resolve through the registry derivation so a resident external is
     * named by its record, not the engine's generic label.
     */
    suspend fun residentEngines(context: Context): List<ResidentEngine> = buildList {
        backendManager.activeBackendId.value?.let { activeId ->
            add(ResidentEngine(activeId, displayNameFor(context, activeId)))
        }
        if (llmManager.isReady()) {
            add(ResidentEngine(
                LlmTranscriptionBackend.BACKEND_ID,
                context.getString(R.string.llm_backend_name)))
        }
    }

    private suspend fun displayNameFor(context: Context, backendId: String): String =
        // Review F9: the raw id is a better fallback than the engine's
        // generic "External model" placeholder (the id carries the family
        // and the record identity). The runCatching survives: this site runs
        // at the OOM catch, where every read can itself throw.
        runCatching {
            backendRegistry.resolveDisplayName(context, preferencesManager, backendId)
        }.getOrDefault("").ifBlank { backendId }

    /**
     * The catch-site entry. Never throws (every read is guarded: the heap may
     * be exhausted at the caller). Persists FIRST, then rides the existing
     * [CrashReporter] flow (playStore: Crashlytics non-fatal; fdroid: logcat),
     * each capture reported as-is: OOM-class failures are rare by construction
     * and a repeated refusal is itself the signal.
     */
    suspend fun record(
        context: Context,
        error: Throwable,
        requestBackendId: String?,
        audioDurationSeconds: Double?,
        vadEnabled: Boolean?,
    ) {
        // Review F1 (the task's core scenario): the heap is EXHAUSTED at this
        // catch; every allocation below (the residents' DataStore reads, the
        // binder RAM calls, the string building) can itself throw a SECOND
        // OutOfMemoryError, and the old all-or-nothing shape persisted
        // nothing exactly when it mattered. Minimal line FIRST: it needs no
        // IO and no flow reads, so it survives the tightest heap; the
        // enrichment then REPLACES it only if the fuller snapshot survives.
        val errorClass = error::class.simpleName ?: "unknown"
        // TASK-1364: the refusal identity rides the exception itself; a
        // gate-less InsufficientMemory is the post-OOM wrap, not a refusal.
        val refusal = error as? TranscriptionException.InsufficientMemory
        // TASK-1364 (review F3): the crash_context label follows the same
        // discrimination as the carrier, so a refusal event never reads as
        // OOM aftermath in the issue details.
        val reportContext =
            if (isMemoryRefusal(error)) "Memory protection refusal breadcrumb" else "Post-OOM breadcrumb"
        val minimalSnapshot = OomBreadcrumb.Snapshot(
            errorClass = errorClass,
            residentEngines = emptyList(),
            freeRamBytes = null,
            totalRamBytes = null,
            requestBackendId = requestBackendId,
            audioDurationSeconds = audioDurationSeconds,
            vadEnabled = vadEnabled,
            refusalGate = refusal?.refusalGate,
            requiredBytes = refusal?.requiredBytes,
        )
        val minimal = OomBreadcrumb.build(minimalSnapshot)
        persist(context, minimal)
        val line = runCatching {
            // The enriched shape is the minimal one plus the reads that can
            // themselves die on the exhausted heap; the refusal fields
            // travel once, in the snapshot above.
            OomBreadcrumb.build(
                minimalSnapshot.copy(
                    residentEngines = residentEngines(context),
                    freeRamBytes = MemoryReadings.availableRamBytes(context),
                    totalRamBytes = MemoryReadings.totalRamBytes(context),
                ))
        }.getOrElse {
            Log.w(TAG, "Breadcrumb enrichment failed; the minimal line is already persisted", it)
            CrashReporter.report(telemetryCarrier(error, minimal), "$reportContext (minimal)")
            return
        }
        persist(context, line)
        CrashReporter.report(telemetryCarrier(error, line), reportContext)
    }

    /**
     * Synchronous on purpose ([SharedPreferences.Editor.commit], not apply):
     * the OOM catch is the last chance to write before the process dies, and
     * an async DataStore flush is exactly what an LMKD kill would drop.
     */
    private fun persist(context: Context, line: String) {
        runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LINE, line)
                .putLong(KEY_AT, System.currentTimeMillis())
                .commit()
        }.onFailure { Log.w(TAG, "Breadcrumb persist failed", it) }
    }

    /** The last persisted breadcrumb line and its wall-clock time, or null when none. */
    fun last(context: Context): Pair<String, Long>? = runCatching {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val line = prefs.getString(KEY_LINE, null) ?: return null
        line to prefs.getLong(KEY_AT, 0L)
    }.getOrNull()

    /** The read-only panel state (TASK-679 AC#2): residents, RAM, breadcrumb. */
    suspend fun panelState(context: Context): MemoryDiagnosticsState {
        val lastCrumb = last(context)
        return MemoryDiagnosticsState.assemble(
            residentEngines = runCatching { residentEngines(context) }.getOrDefault(emptyList()),
            freeRamBytes = MemoryReadings.availableRamBytes(context),
            totalRamBytes = MemoryReadings.totalRamBytes(context),
            heapLimitBytes = MemoryReadings.maxHeapBytes(),
            lastBreadcrumb = lastCrumb?.first,
            lastBreadcrumbAtMs = lastCrumb?.second,
        )
    }

    /** Telemetry carrier for a real OOM-class failure. */
    class OomBreadcrumbReport(line: String) :
        RuntimeException("OOM breadcrumb: $line")

    /**
     * TASK-1364: telemetry carrier for an opt-in memory-protection REFUSAL
     * (the user got a clear error, nothing died). A DISTINCT class from
     * [OomBreadcrumbReport] because Crashlytics groups non-fatals by
     * exception type: refusals and real OOMs must land in separate issues or
     * the refusal count is unreadable. Both carriers live in this kept
     * package, so R8 cannot fold them together.
     */
    class MemoryProtectionRefusal(line: String) :
        RuntimeException("Memory protection refusal: $line")
}

/**
 * TASK-679: the state the Settings memory panel renders. Pure data plus pure
 * derived lines (the mapping is the unit-test target); the scrub contract
 * holds here too because every input is already a scrubbed field.
 */
data class MemoryDiagnosticsState(
    val residentEngines: List<ResidentEngine>,
    val freeRamBytes: Long?,
    val totalRamBytes: Long?,
    val heapLimitBytes: Long,
    val lastBreadcrumb: String?,
    val lastBreadcrumbAtMs: Long?,
) {
    companion object {
        private const val MB = 1024L * 1024L

        /** Pure assembly: normalizes inputs into the panel state. */
        fun assemble(
            residentEngines: List<ResidentEngine>,
            freeRamBytes: Long?,
            totalRamBytes: Long?,
            heapLimitBytes: Long,
            lastBreadcrumb: String?,
            lastBreadcrumbAtMs: Long?,
        ): MemoryDiagnosticsState = MemoryDiagnosticsState(
            // Stable identity order: one row per engine, duplicates by id
            // collapsed (the LLM and an active backend never share an id, but
            // a defensive distinct keeps the panel honest if that ever changes).
            residentEngines = residentEngines.distinctBy { it.id },
            freeRamBytes = freeRamBytes?.takeIf { it > 0 },
            totalRamBytes = totalRamBytes?.takeIf { it > 0 },
            heapLimitBytes = heapLimitBytes.takeIf { it > 0 } ?: 0L,
            lastBreadcrumb = lastBreadcrumb?.takeIf { it.isNotBlank() },
            lastBreadcrumbAtMs = lastBreadcrumbAtMs?.takeIf { it > 0 },
        )

        /** Pure byte-to-"NMB" formatter shared by the UI rows and the export. */
        fun mb(bytes: Long): String = "${bytes / MB}MB"
    }

    /** "id (display name)" per resident; display name first in the UI lines below. */
    fun residentLines(): List<String> = residentEngines.map {
        // Review F5: the fields are scrubbed of the line's own delimiters so
        // an adversarial import name cannot inject fake key=value structure.
        val name = it.displayName.filter { c -> c !in "()" }.trim()
        val id = it.id.filter { c -> c !in "()" }.trim()
        if (name.isBlank()) "$id" else "$name ($id)"
    }

    /** "812MB" / "3712MB" for the localized RAM row, null when unreadable. */
    fun freeRamMb(): String? = freeRamBytes?.let(::mb)
    fun totalRamMb(): String? = totalRamBytes?.let(::mb)

    /** "812MB free of 3712MB" (report-facing English), or null when unreadable. */
    fun ramLine(): String? =
        if (freeRamBytes != null && totalRamBytes != null) {
            "${mb(freeRamBytes)} free of ${mb(totalRamBytes)}"
        } else null

    /** The app's per-process heap ceiling ("256MB"). */
    fun heapLimitLine(): String = mb(heapLimitBytes)

    /**
     * The scrubbed export bundle the Copy button puts on the clipboard:
     * report-facing English like [com.antivocale.app.data.local.FailureContextJson.render],
     * built only from the scrubbed fields above (no transcript, no paths).
     */
    fun exportBundle(): String = buildString {
        appendLine("Anti-Vocale memory diagnostics")
        if (residentEngines.isEmpty()) {
            appendLine("resident: none")
        } else {
            residentEngines.forEach { appendLine("resident: ${it.displayName} (${it.id})") }
        }
        appendLine("ram: ${ramLine() ?: "unknown"}")
        appendLine("heap: ${heapLimitLine()}")
        appendLine("oom: ${lastBreadcrumb ?: "none"}")
    }
}
