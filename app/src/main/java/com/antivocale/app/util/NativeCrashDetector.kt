package com.antivocale.app.util

import android.app.ActivityManager
import android.app.ActivityManager.RunningAppProcessInfo
import android.app.ApplicationExitInfo
import android.content.Context
import android.util.Log

/**
 * Detects whether the app's previous process died from a native crash (exit 255,
 * sherpa-onnx invalid model) or a low-memory kill (lmkd).
 *
 * On next launch, checks [ActivityManager.getHistoricalProcessExitReasons] for
 * [ApplicationExitInfo.REASON_CRASH_NATIVE] and [ApplicationExitInfo.REASON_LOW_MEMORY],
 * and reports which (if any) the UI should warn about, with a distinct message per reason.
 *
 * API 30+ only; earlier versions silently return [CrashCheckResult.None].
 *
 * Related: GitHub #21, TASK-314.
 */
object NativeCrashDetector {
    private const val TAG = "NativeCrashDetector"

    /**
     * The exit-dedupe home, shared with [MemoryKillStartupCheck]'s advisory
     * mark (one file, reason-scoped keys; TASK-426 review: a duplicated
     * literal would silently fork the dedupe state on a future rename).
     */
    internal const val DEDUPE_PREFS_NAME = "native_crash_detection"
    private const val KEY_LAST_NATIVE_CRASH_TS = "last_native_crash_ts"
    private const val KEY_LAST_LOW_MEMORY_TS = "last_low_memory_ts"
    private const val KEY_LAST_REPORTED_DEATH_TS = "last_reported_death_ts"
    private const val RECENT_WINDOW_MS = 5 * 60 * 1000L // 5 minutes

    /**
     * TASK-472b: the silent-death reasons worth telemetry. LMKD kills surface
     * as [ApplicationExitInfo.REASON_LOW_MEMORY]; OEM killers (MIUI
     * PowerKeeper, ColorOS UserAwareMgr) as [ApplicationExitInfo.REASON_SIGNALED];
     * native aborts (sherpa model-load deaths, TASK-479/GH #88) as
     * [ApplicationExitInfo.REASON_CRASH_NATIVE]. TASK-426 adds the Android 17
     * memory-cap kill, which masquerades as REASON_OTHER and is separable
     * only by the "MemoryLimiter" literal in its description. None reach
     * Crashlytics without this (no NDK SDK), which is why the 4GB crash
     * investigation (TASK-468) had to be reconstructed statically: these
     * reports close that blind spot.
     */
    @android.annotation.SuppressLint("InlinedApi") // compile-time-int constants, no runtime field access below API 30
    private val REPORTED_DEATH_REASONS = setOf(
        ApplicationExitInfo.REASON_LOW_MEMORY,
        ApplicationExitInfo.REASON_SIGNALED,
        ApplicationExitInfo.REASON_CRASH_NATIVE,
    )

    /** Pure: is this exit one telemetry must hear about? */
    internal fun isReportableDeath(record: ExitRecord): Boolean =
        record.reason in REPORTED_DEATH_REASONS ||
            MemoryKillStartupCheck.isMemoryLimiterKill(record.reason, record.description)

    /**
     * Sealed result so the caller can pick a distinct message per cause. Each non-None
     * variant carries the exit timestamp for testing/diagnostics.
     */
    sealed class CrashCheckResult {
        data object None : CrashCheckResult()
        data class NativeCrash(val timestamp: Long) : CrashCheckResult()
        data class LowMemory(val timestamp: Long) : CrashCheckResult()
    }

    /**
     * Checks the app's most recent process death. Call exactly once per process launch,
     * from the first Activity's `onCreate`. Each detected reason is recorded in
     * SharedPreferences with a reason-scoped key, so a relaunch within [RECENT_WINDOW_MS]
     * does not nag again, AND a native crash then a low-memory kill (or vice versa) within
     * the window each surface once.
     */
    fun checkForRecentCrash(context: Context, exits: List<ExitRecord>? = null): CrashCheckResult {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) {
            return CrashCheckResult.None // API 30+ only
        }

        return try {
            // [exits] lets a caller that already read the history (the
            // startup pair with MemoryKillStartupCheck) share ONE binder
            // read instead of two per onCreate.
            val records = exits ?: context.getSystemService(ActivityManager::class.java)
                ?.getHistoricalProcessExitReasons(context.packageName, 0, 5)
                ?.map { toExitRecord(it) }
                ?: return CrashCheckResult.None

            val mostRecent = records.firstOrNull() ?: return CrashCheckResult.None
            val crashTime = mostRecent.timestamp

            // Map the OS exit reason to our sealed variant. Only these two are actionable;
            // every other reason (ANR, user-initiated, etc.) maps to None.
            // TASK-1409 B2-fix2 (review): the banner and the crash sweep
            // share the ONE native-crash predicate, so a TinyASR abort the
            // OEM reports as the signaled pair themes the dialog too, not
            // just the set-aside.
            val matched: CrashCheckResult = when {
                isNativeCrashExit(mostRecent.reason, mostRecent.status) ->
                    CrashCheckResult.NativeCrash(crashTime)
                mostRecent.reason == ApplicationExitInfo.REASON_LOW_MEMORY ->
                    CrashCheckResult.LowMemory(crashTime)
                else -> return CrashCheckResult.None
            }

            val isRecent = (System.currentTimeMillis() - crashTime) < RECENT_WINDOW_MS
            Log.w(TAG, "Process exit detected: $matched (description=${mostRecent.description}, recent=$isRecent)")

            if (!isRecent) return CrashCheckResult.None

            // Reason-scoped dedup: each reason has its own last-shown timestamp key.
            val prefs = context.getSharedPreferences(DEDUPE_PREFS_NAME, Context.MODE_PRIVATE)
            val dedupKey = when (matched) {
                is CrashCheckResult.NativeCrash -> KEY_LAST_NATIVE_CRASH_TS
                is CrashCheckResult.LowMemory -> KEY_LAST_LOW_MEMORY_TS
                CrashCheckResult.None -> return CrashCheckResult.None
            }
            val lastShownTs = prefs.getLong(dedupKey, 0L)
            if (crashTime <= lastShownTs) return CrashCheckResult.None

            prefs.edit().putLong(dedupKey, crashTime).apply()
            matched
        } catch (e: Exception) {
            Log.e(TAG, "Failed to check for recent crash", e)
            CrashCheckResult.None
        }
    }

    /**
     * One silent death as the exit-info API saw it. Our own type (not the
     * final [ApplicationExitInfo]) so the reporting logic is testable
     * without shelling the platform.
     *
     * TASK-1364: the record also carries the liveness evidence the platform
     * recorded at death: the process importance and the last-sampled PSS/RSS
     * figures (kB; zero when the process died before the system sampled it,
     * per the ApplicationExitInfo docs). The defaults keep the three
     * existing readers and their tests building untouched; production always
     * fills them through [toExitRecord].
     */
    data class ExitRecord(
        val reason: Int,
        val timestamp: Long,
        val description: String?,
        val importance: Int = 0,
        val pssKb: Long = 0L,
        val rssKb: Long = 0L,
        /** TASK-1409 B2-fix2 (rule B): the exit status (the signal number
         * for REASON_SIGNALED deaths; 0 for every other reason shape).
         * abort() surfaces as SIGNALED + SIGABRT, and that pair IS a
         * native crash for the set-aside attribution. */
        val status: Int = 0,
    )

    /**
     * TASK-1364: the ONE place a platform [ApplicationExitInfo] becomes an
     * [ExitRecord]. The four read paths below shared this mapping inline
     * before; the day the record grows another field is the day a fifth
     * inline copy would silently miss it.
     */
    @androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.R)
    private fun toExitRecord(info: ApplicationExitInfo): ExitRecord = ExitRecord(
        info.reason,
        info.timestamp,
        info.description,
        info.importance,
        info.pss,
        info.rss,
        info.status,
    )

    /**
     * TASK-1409 B2-fix2 (rule B): whether this exit record is a NATIVE
     * CRASH for the set-aside attribution. REASON_CRASH_NATIVE by itself,
     * and REASON_SIGNALED with SIGABRT: a Rust panic=abort death surfaces
     * as the signaled pair on some OEM exit-info implementations, and the
     * marker's presence (the caller's evidence) is what separates it from
     * an OEM killer's signal. Pure and internal for the sweep's tests.
     *
     * The abort signal is the LITERAL 6, never OsConstants.SIGABRT: the
     * JVM suite's mockable android.jar stubs every OsConstants field to
     * zero, which turned every plain REASON_SIGNALED death into an abort.
     */
    @android.annotation.SuppressLint("InlinedApi") // compile-time-int constants
    internal fun isNativeCrashExit(reason: Int, status: Int): Boolean =
        reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
            (reason == ApplicationExitInfo.REASON_SIGNALED && status == ABORT_SIGNAL)

    /** POSIX SIGABRT: the only signal an abort() death reports. */
    internal const val ABORT_SIGNAL = 6

    /**
     * TASK-1409 B2-fix2 (review): un-consume the banner's dedupe mark for
     * [crashTime]. The startup dialog now waits for the sweep gate before
     * showing; if the activity dies inside that wait the death would be
     * lost forever (the mark was written, the dialog never seen). The
     * deferred show releases the mark on skip, so the recreated activity
     * re-offers the explanation.
     */
    internal fun unmarkNativeCrashShown(context: Context, crashTime: Long) {
        runCatching {
            context.getSharedPreferences(DEDUPE_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_LAST_NATIVE_CRASH_TS, crashTime - 1L)
                .apply()
        }
    }

    /**
     * TASK-684: the raw most-recent process death, read WITHOUT touching this
     * object's banner-dedup prefs. [checkForRecentCrash] (the UI banner) and
     * [reportUnreportedDeaths] (telemetry) each consume their own marks; a
     * sibling read is cleaner than overloading either: the freezer classifier
     * needs the unfiltered record (reason AND death timestamp) and manages
     * its own evidence lifecycle via [com.antivocale.app.service.RunHeartbeat].
     * Side-effect free, null below API 30, on error, or with no history.
     */
    fun mostRecentExit(context: Context): ExitRecord? {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return null
        return try {
            val am = context.getSystemService(ActivityManager::class.java) ?: return null
            am.getHistoricalProcessExitReasons(context.packageName, 0, 1)
                .firstOrNull()
                ?.let { toExitRecord(it) }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read most recent exit", e)
            null
        }
    }

    /**
     * TASK-426: the recent exit history, newest first (the guarded 5-record
     * read [reportUnreportedDeaths] and the memory-limiter advisory share; a
     * single-record read would miss a kill buried under a later exit).
     * Null-safe on the platform errors; empty below API 30.
     */
    fun recentExits(context: Context): List<ExitRecord> {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return emptyList()
        return try {
            val am = context.getSystemService(ActivityManager::class.java) ?: return emptyList()
            am.getHistoricalProcessExitReasons(context.packageName, 0, 5)
                .map { toExitRecord(it) }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read exit history", e)
            emptyList()
        }
    }

    /**
     * TASK-684 review: the EARLIEST exit at or after [afterMs], or null.
     * The freezer recovery's classifier needs the death that owns the
     * orphaned run: between the freeze and the sweep, an intervening
     * process can start and die again, and the MOST RECENT record would
     * then fold that second lifetime into the measured gap. Walking the
     * history picks the first death after the heartbeat; records are
     * returned newest-first, so the list is scanned to the last one that
     * still satisfies the bound.
     */
    fun earliestExitAtOrAfter(context: Context, afterMs: Long): ExitRecord? {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return null
        return try {
            val am = context.getSystemService(ActivityManager::class.java) ?: return null
            am.getHistoricalProcessExitReasons(context.packageName, 0, 5)
                .map { toExitRecord(it) }
                .lastOrNull { it.timestamp >= afterMs }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read exit history", e)
            null
        }
    }

    /**
     * TASK-1364: the tri-state verdict on one silent death. Crashlytics
     * groups non-fatals by exception type, so each verdict has its own
     * carrier class and lands in its own issue: the dashboard can count the
     * harmful class (a transcription was lost) without opening events.
     */
    enum class DeathLiveness { WORKING, CACHED_IDLE, UNKNOWN }

    /**
     * TASK-1364: pure run-in-flight evidence from the TASK-684 heartbeat:
     * the timestamp of the death that OWNS a present heartbeat, or null.
     * The evidence is tri-state by construction and NEVER false: an absent
     * heartbeat is also "a later run ended normally and cleared it" or "the
     * tick write itself failed", so absence can only mean unknown. The owner
     * is the first death at or after the tick across the full window (the
     * earliestExitAtOrAfter semantics the freezer classifier already uses):
     * records arrive newest-first, so the scan keeps the last match. One
     * known sliver: [RunHeartbeat.clear] applies asynchronously, so a kill
     * inside that flush window can leave a stale tick that a later death
     * inherits as in-flight.
     */
    internal fun runInFlightOwnerTimestamp(records: List<ExitRecord>, heartbeatMs: Long?): Long? {
        if (heartbeatMs == null || heartbeatMs <= 0L) return null
        return records.lastOrNull { it.timestamp >= heartbeatMs }?.timestamp
    }

    /**
     * TASK-1364: pure verdict for one death. WORKING when the platform
     * recorded foreground or foreground-service importance (a transcription
     * rides the InferenceService foreground service, so mid-run deaths carry
     * FGS importance) or the heartbeat positively owns the death. CACHED_IDLE
     * when importance sits in the cached band (>= [RunningAppProcessInfo.IMPORTANCE_CACHED],
     * GONE excluded: "process does not exist" is not cached evidence) and no
     * positive run evidence contradicts it. Everything else (the middle
     * bands: visible, perceptible, service, top-sleeping, cant-save-state;
     * or a missing/out-of-scale importance) is UNKNOWN: TOP_SLEEPING is
     * documented as "a kind of cached process" yet is foreground UI asleep,
     * and an honest dashboard prefers unknown over a guess.
     */
    @android.annotation.SuppressLint("InlinedApi") // compile-time-int constants, same class of use as REPORTED_DEATH_REASONS
    internal fun livenessOf(importance: Int, runInFlight: Boolean?): DeathLiveness = when {
        importance == RunningAppProcessInfo.IMPORTANCE_FOREGROUND ||
            importance == RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE ||
            runInFlight == true -> DeathLiveness.WORKING
        importance >= RunningAppProcessInfo.IMPORTANCE_CACHED &&
            importance != RunningAppProcessInfo.IMPORTANCE_GONE -> DeathLiveness.CACHED_IDLE
        else -> DeathLiveness.UNKNOWN
    }

    /** The message label per verdict: one spelling for message and carrier. */
    private val DeathLiveness.label: String
        get() = when (this) {
            DeathLiveness.WORKING -> "working"
            DeathLiveness.CACHED_IDLE -> "cached idle"
            DeathLiveness.UNKNOWN -> "liveness unknown"
        }

    /**
     * TASK-1364: pure report builder, the unit-test target. One
     * (carrier, context) pair per death in [toReport] (the caller's
     * [unreported] list, oldest first; [records] stays the FULL window
     * because the run-evidence owner can be a death too old to report). The
     * exception MESSAGE carries only closed tokens (verdict label, reason
     * token, run state) because Crashlytics grouping reads the message: the
     * today-observed one-issue-per-reason split must survive and the
     * per-verdict split must add on top. Every variable figure (timestamp,
     * importance, PSS/RSS in kB) rides the CONTEXT string, which
     * CrashReporter stores as a custom key. The platform's free-text
     * description reaches neither, it only feeds the closed MEMORY_LIMITER
     * heuristic. A reported record is in flight exactly when its timestamp
     * equals the owner's.
     */
    internal fun deathReports(
        records: List<ExitRecord>,
        toReport: List<ExitRecord>,
        heartbeatMs: Long?,
    ): List<Pair<Throwable, String>> {
        val ownerTimestamp = runInFlightOwnerTimestamp(records, heartbeatMs)
        return toReport.map { record ->
            val runInFlight: Boolean? =
                if (ownerTimestamp != null && record.timestamp == ownerTimestamp) true else null
            silentDeathReport(record, runInFlight) to deathContext(record)
        }
    }

    /** Pure: the carrier and message for one death, closed tokens only. */
    internal fun silentDeathReport(record: ExitRecord, runInFlight: Boolean?): Throwable {
        val liveness = livenessOf(record.importance, runInFlight)
        val message = "Silent process death (${liveness.label}):" +
            " ${reasonName(record.reason, record.description)}" +
            " run=${if (runInFlight == true) "in-flight" else "unknown"}"
        return when (liveness) {
            DeathLiveness.WORKING -> SilentDeathWorkingProcess(message)
            DeathLiveness.CACHED_IDLE -> SilentDeathCachedIdleProcess(message)
            DeathLiveness.UNKNOWN -> SilentDeathUnknownLiveness(message)
        }
    }

    /**
     * Pure: the per-death context string carrying every variable figure
     * (timestamp, importance, PSS/RSS in kB), the value CrashReporter stores
     * as the crash_context custom key. Numbers and closed tokens only; the
     * platform's free-text description never enters.
     */
    private fun deathContext(record: ExitRecord): String =
        "Unreported silent process death at ${record.timestamp}" +
            " importance=${record.importance}" +
            " pss=${record.pssKb}kB rss=${record.rssKb}kB"

    /**
     * TASK-472b cold-start telemetry: report every silent death since the
     * last report as a Crashlytics non-fatal (the fdroid flavor's
     * [CrashReporter] is a logcat no-op by design). Unlike the banner's
     * [checkForRecentCrash] there is no recency window: a death the user
     * never reopened the app for is exactly the one we must hear about.
     * Metadata-only; never throws.
     *
     * TASK-1364: [heartbeatMs] is the RunHeartbeat evidence the caller read
     * (read-only; consuming it stays the freezer classifier's job), and each
     * death lands in the Crashlytics issue its liveness verdict owns. This
     * runs in Application.onCreate, before any consumer could clear the
     * heartbeat.
     *
     * Known limits: the dedup mark is a wall-clock timestamp, so a clock set
     * backwards past a death hides it forever; the platform keeps at most the
     * last five exit records, so a burst of deaths with no launch in between
     * drops the oldest (and a heartbeat whose owning death fell out of the
     * window assigns its run evidence to the first in-window death after the
     * tick, a rare WORKING overclassification); PSS/RSS are the last sample,
     * zero when the system never sampled the dying process; and
     * REASON_SIGNALED also covers `adb shell am kill`, so device-automation
     * sessions contribute dev kills to the reports.
     */
    fun reportUnreportedDeaths(context: Context, heartbeatMs: Long? = null) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return
        try {
            val records = recentExits(context)
            if (records.isEmpty()) return
            val prefs = context.getSharedPreferences(DEDUPE_PREFS_NAME, Context.MODE_PRIVATE)
            val lastTs = prefs.getLong(KEY_LAST_REPORTED_DEATH_TS, 0L)
            val toReport = unreported(records, lastTs)
            deathReports(records, toReport, heartbeatMs).forEach { (report, context) ->
                CrashReporter.report(report, context)
            }
            val newMax = toReport.maxOfOrNull { it.timestamp } ?: lastTs
            if (newMax > lastTs) {
                // Synchronous on purpose (review F1, same choice as the
                // recorder's persist): an async apply() can lose the mark to
                // a kill landing right after this batch, and the same deaths
                // would be re-reported, now into the liveness-specific
                // issues, doubling the counts this task exists to make
                // readable.
                prefs.edit().putLong(KEY_LAST_REPORTED_DEATH_TS, newMax).commit()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to report unreported deaths", e)
        }
    }

    /** Pure: deaths worth reporting, oldest first, past the last-reported mark. */
    internal fun unreported(records: List<ExitRecord>, lastReportedTs: Long): List<ExitRecord> =
        records
            .filter { it.timestamp > lastReportedTs && isReportableDeath(it) }
            .sortedBy { it.timestamp }

    private fun reasonName(reason: Int, description: String? = null): String = when {
        MemoryKillStartupCheck.isMemoryLimiterKill(reason, description) -> "MEMORY_LIMITER"
        reason == ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        reason == ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        reason == ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        else -> "reason=$reason"
    }

    /**
     * TASK-1364 telemetry carriers, one per liveness verdict. Three DISTINCT
     * classes so the dashboard counts the harmful class without opening
     * events. Observed on the today-dashboard: SIGNALED and LOW_MEMORY sit
     * in two separate issues with the same class and a stable per-reason
     * message, and the Firebase docs name the exception message among the
     * signals grouping reads, so the carrier message must stay closed-token
     * (verdict, reason, run state) while the variable figures ride the
     * crash_context custom key. NOT verified until events land: how the
     * engine weighs the three new classes against the message in practice.
     * Kept distinct under R8 by the targeted keep on the three named
     * classes in proguard-rules.pro (full-mode horizontal class merging
     * could otherwise fold lookalike RuntimeException subclasses into one
     * issue). The WORKING issue counts deaths of an AT-WORK process
     * (work-band importance OR a run in flight), not only lost
     * transcriptions: the per-event run= token separates the two.
     */
    class SilentDeathWorkingProcess(message: String) : RuntimeException(message)
    class SilentDeathCachedIdleProcess(message: String) : RuntimeException(message)
    class SilentDeathUnknownLiveness(message: String) : RuntimeException(message)
}
