package com.antivocale.app.service

import android.content.Context
import android.util.Log

/**
 * TASK-684 (GH #109): the persisted liveness heartbeat of the in-flight
 * transcription run.
 *
 * The OEM freezer (Realme/Oplus class) suspends the whole process mid-run;
 * on the process's return the only honest way to tell "the system suspended
 * the app" from "the app was alive but slow" is a tick that fires while the
 * process executes, regardless of phase. The interim-partial save cannot do
 * this job: phases with no partials (preprocessing, the summary pass) stop
 * refreshing it while the run is perfectly alive, which is exactly the
 * 2026-09-25 misdiagnosis class (TASK-521: a run read as a freezer stall was
 * the slow summary phase). This heartbeat is phase-blind: [InferenceService]
 * touches it at task start and every [TICK_MS] for the whole task lifetime,
 * and clears it when the task ends on any path.
 *
 * Lifecycle contract (what makes the classifier's gap evidence sound):
 * - touch only while a run is in flight; the clear rides the task job's
 *   finally, AFTER the row reached a terminal state.
 * - a process death mid-run leaves the heartbeat set (the run never ended);
 *   a run that ended normally leaves it cleared, so a later process death
 *   cannot be misread as a suspension of an already-finished run.
 *
 * SharedPreferences, not DataStore: one tiny keypair at a 5s cadence, read
 * synchronously at cold start. No DI: an object like
 * [com.antivocale.app.util.NativeCrashDetector].
 */
object RunHeartbeat {
    private const val TAG = "RunHeartbeat"
    private const val PREFS_NAME = "run_heartbeat"
    private const val KEY_TASK_ID = "task_id"
    private const val KEY_TIMESTAMP = "ts"
    private const val KEY_DECODE_BACKEND = "decode_backend"
    private const val KEY_DECODE_PACK = "decode_pack"

    /** The tick cadence; shared by the ticker and the classifier's threshold derivation. */
    const val TICK_MS = 5_000L

    /**
     * TASK-1409 B2 (criterion 3): the DECODE identity the run carries
     * beside the liveness pair. The backend id is stamped on every
     * successful load (the pack dir beside it for the pack-tracking
     * engine, null for every other one), so a process death's surviving
     * evidence names not only THAT a run was in flight but WHICH engine
     * and pack were about to be executing when it died (the set-aside
     * decision's input). The null-pack stamp on a non-pack-tracking load
     * is what keeps a later crash on THAT engine from reading a stale
     * tinyasr pack dir. Nulls only before the first stamp of the process
     * and after a clear() (run end, or the cold-start recovery); the
     * liveness readers ignore both fields.
     */
    data class Snapshot(
        val taskId: String,
        val timestampMs: Long,
        val decodeBackendId: String? = null,
        val decodePackDir: String? = null,
    )

    /**
     * Arms or refreshes the heartbeat (same write: stamp the owning task and
     * now). The ticker calls it immediately at task start and then every
     * [TICK_MS]; a new task id simply takes over the slot. The decode
     * identity keys are PRESERVED (they describe the run, not the tick).
     */
    fun touch(context: Context, taskId: String) {
        runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_TASK_ID, taskId)
                .putLong(KEY_TIMESTAMP, System.currentTimeMillis())
                .apply()
        }.onFailure { Log.w(TAG, "Failed to write run heartbeat", it) }
    }

    /**
     * TASK-1409 B2-fix (rule 1): stamps WHAT a TinyASR native call is
     * executing RIGHT NOW. The ONE caller is
     * [com.antivocale.app.transcription.TinyAsrBackend]'s native-call
     * wrapper: it writes
     * this immediately BEFORE every TinyASR call group (load, tinylid
     * detection, decode) and calls [clearDecodeIdentity] immediately
     * AFTER the group returns, so a panic=abort death inside a call
     * leaves the marker naming {engine, pack} and every other death
     * (between calls, on another engine) finds it cleared. The B2
     * load-scoped stamping lived here per successful load and misread
     * crashes on other engines; call-scoped is the rule.
     *
     * Below API 30 the marker alone cannot separate an abort from a
     * swipe (ApplicationExitInfo needs R): the cold-start arm there
     * demands TWO consecutive deaths with the marker naming the SAME
     * pack (TinyAsrPackQuarantine's marker-streak store).
     */
    fun stampDecodeIdentity(context: Context, backendId: String, packDir: String?) {
        runCatching {
            // Synchronous on purpose (the clear()'s own exposure note two
            // methods down): this stamp is the surviving evidence for a
            // panic=abort engine, and an abort runs no cleanup, so a
            // queued write can be lost by exactly the crash it exists to
            // evidence. One write per successful load, not a tick.
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_DECODE_BACKEND, backendId)
                .putString(KEY_DECODE_PACK, packDir)
                .commit()
        }.onFailure { Log.w(TAG, "Failed to stamp the decode identity", it) }
    }

    /**
     * TASK-1409 B2 (code review round): clears the DECODE identity at task
     * start, BEFORE the run's own load can stamp it. Without this, a task
     * that dies natively between its start and its first successful load
     * inherits the PREVIOUS task's decode identity from [touch]'s key
     * preservation, and the set-aside arm would quarantine a pack that was
     * not decoding. The ticker's [touch] writes preserve the keys by
     * design (they describe the run); this one write erases whatever a
     * previous task left. Runs once per task, off the tick cadence.
     */
    fun clearDecodeIdentity(context: Context) {
        runCatching {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            // The steady state is already clear (every bracket's finally
            // cleared it), so the task-start write is a read-first no-op
            // guard: no disk write for a marker that is already absent.
            if (!prefs.contains(KEY_DECODE_BACKEND) && !prefs.contains(KEY_DECODE_PACK)) return
            prefs.edit()
                .remove(KEY_DECODE_BACKEND)
                .remove(KEY_DECODE_PACK)
                .commit()
        }.onFailure { Log.w(TAG, "Failed to clear the decode identity", it) }
    }

    /** Clears the heartbeat when the run ended normally; a mismatched task id is left alone. */
    fun clear(context: Context, taskId: String) {
        runCatching {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.getString(KEY_TASK_ID, null) == taskId) {
                prefs.edit().clear().apply()
            }
        }.onFailure { Log.w(TAG, "Failed to clear run heartbeat", it) }
    }

    /** The live-run evidence for the cold-start classifier; null when no run was in flight. */
    fun read(context: Context): Snapshot? = try {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val taskId = prefs.getString(KEY_TASK_ID, null) ?: return null
        val ts = prefs.getLong(KEY_TIMESTAMP, 0L)
        if (ts <= 0L) null else Snapshot(
            taskId = taskId,
            timestampMs = ts,
            decodeBackendId = prefs.getString(KEY_DECODE_BACKEND, null),
            decodePackDir = prefs.getString(KEY_DECODE_PACK, null),
        )
    } catch (e: Exception) {
        Log.w(TAG, "Failed to read run heartbeat", e)
        null
    }

    /**
     * TASK-1409 B2-fix2 (rule B): the native-section marker ALONE, without
     * the liveness pair. The heartbeat's [read] answers null whenever no
     * task id was written, and the Open Transcribe service never ticks one
     * (its requests are not the service's own queue), so a crash inside an
     * OT tinyasr decode left a live marker the sweep could not see. The
     * marker is call-scoped by construction (stamped before every native
     * group, cleared in the finally), so a SURVIVING marker is honest
     * attribution evidence on its own, independent of which caller owned
     * the run. Null when no marker is armed.
     */
    fun readDecodeIdentity(context: Context): Snapshot? = try {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val backend = prefs.getString(KEY_DECODE_BACKEND, null) ?: return null
        val packDir = prefs.getString(KEY_DECODE_PACK, null)
        if (backend.isBlank() && packDir.isNullOrBlank()) null else Snapshot(
            taskId = prefs.getString(KEY_TASK_ID, null).orEmpty(),
            timestampMs = prefs.getLong(KEY_TIMESTAMP, 0L),
            decodeBackendId = backend,
            decodePackDir = packDir,
        )
    } catch (e: Exception) {
        Log.w(TAG, "Failed to read the decode identity marker", e)
        null
    }
}
