package com.antivocale.app.transcription

import android.content.Context
import android.util.Log
import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.data.download.CatalogGunzip
import java.io.File

/**
 * TASK-1409 B2 (criterion 3): the set-aside store for a TinyASR pack the
 * Rust engine (panic=abort) closed the app on at a previous run.
 *
 * The engine kills the PROCESS on a defect, so the only honest protection
 * between runs is persistent: the cold-start pass
 * ([com.antivocale.app.service.SuspendedRunRecovery]) reads the run
 * heartbeat's decode identity plus the native-crash exit reason and calls
 * [quarantine] for the pack that was decoding. The loader then refuses the
 * pack ([isQuarantined]) so the SECOND note after the crash cannot reload
 * it (no crash loop), and the request falls back to a working engine
 * instead (criterion 3's "falls back to a working model and says so").
 *
 * Scope of a set-aside, by the task's decision: ONE pack in ONE app
 * version (the key is pack dir + the catalog's sha pins + versionCode). A
 * different pack, a re-pinned catalog, or an app update each answer
 * "not set aside" on their own, and either of the user's explicit commands
 * lifts it early: re-downloading the pack (the Models tab download
 * completion) or re-selecting it (any explicit activation). The user-facing
 * copy never says "quarantine": the strings say TinyASR closed unexpectedly.
 *
 * SharedPreferences like [com.antivocale.app.util.NativeCrashDetector]'s
 * dedupe store (a tiny, cold-start-read, no-DI fact), not DataStore: one
 * newline-delimited key list, insertion-ordered for the bounded drop.
 */
object TinyAsrPackQuarantine {

    private const val TAG = "TinyAsrPackQuarantine"
    private const val PREFS_NAME = "tinyasr_pack_quarantine"
    private const val KEY_PACKS = "packs"
    private const val KEY_SIMULATED_CRASH = "simulated_crash_pack"
    /** TASK-1409 B2-fix (rule 1): the below-API-30 marker-death streak (see [noteMarkerDeathAtColdStart]). */
    private const val KEY_MARKER_STREAK_DIR = "marker_streak_dir"
    /** TASK-1409 B2-fix (code review): when the newest set-aside landed (the dialog's attribution gate). */
    private const val KEY_SET_ASIDE_AT = "set_aside_at"
    private const val KEY_MARKER_STREAK = "marker_streak"

    /**
     * The store keeps at most this many keys (newest kept): the set-aside
     * answers a single incident, and a device that crashes on four
     * different packs of the same version has a different problem than a
     * list length should memorize.
     */
    internal const val MAX_ENTRIES = 4

    /** Marks the pack set aside for THIS app version's key form. */
    fun quarantine(context: Context, packDir: String) {
        runCatching {
            val versionCode = currentVersionCode(context)
            val fresh = key(context, packDir, versionCode)
            val kept = read(context)
                // Keys from another versionCode can never match again
                // (the read compares against the CURRENT version); prune
                // them on the write so the store does not outlive its
                // facts.
                .filter { it.substringAfterLast('|') == versionCode.toString() }
                // TASK-1409 B2-fix (rule 3): a repeated quarantine for the
                // SAME key (a second crash on the already set-aside pack
                // before its lift) must not duplicate the entry; the store
                // stays a set keyed by the dir.
                .filterNot { it == fresh }
                .plus(fresh)
                .takeLast(MAX_ENTRIES)
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_PACKS, kept.joinToString("\n"))
                .putLong(KEY_SET_ASIDE_AT, System.currentTimeMillis())
                .commit()
            Log.w(TAG, "Pack set aside after the engine closed the app: $packDir")
        }.onFailure { Log.w(TAG, "Failed to write the pack set-aside", it) }
    }

    /**
     * Whether the loader must refuse this pack (this version, these pins).
     * The exact key answers first; when the catalog read degraded the
     * needle's pin segment, a dir+version match STILL answers quarantined
     * (code review round: fail safe, the pack is not reloaded on a maybe,
     * that is the crash loop the store exists to break).
     */
    fun isQuarantined(context: Context, packDir: String): Boolean = runCatching {
        val versionCode = currentVersionCode(context)
        val keys = read(context)
        if (key(context, packDir, versionCode) in keys) return true
        val dir = File(packDir).absolutePath
        keys.any { it.startsWith("$dir|") && it.endsWith("|$versionCode") }
    }.getOrDefault(false)

    /**
     * The user's explicit command: a re-download or a re-selection of the
     * pack dir lifts every key naming THAT dir (any pins, any version): an
     * explicit choice is the give-it-another-chance path, the same rule
     * the silent-decode demotion follows on manual selection.
     */
    fun lift(context: Context, packDir: String) {
        runCatching {
            val dir = File(packDir).absolutePath
            val remaining = read(context).filterNot { it.substringBefore('|') == dir }
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putString(KEY_PACKS, remaining.joinToString("\n")).commit()
        }.onFailure { Log.w(TAG, "Failed to lift the pack set-aside", it) }
    }

    /**
     * The explicit-choice seam both lift command sites call (a catalog
     * download's completion, any explicit activation): a no-op for every
     * other entry, so the callers stay one line and the TINYASR gate has
     * one owner.
     */
    fun liftForExplicitChoice(context: Context, entryId: String, packDir: String) {
        if (entryId == BuiltInBackendIds.TINYASR) lift(context, packDir)
    }

    /**
     * TASK-1409 B2-fix (rule 3): the MOST RECENTLY set-aside pack dir, for
     * the startup dialog's honest cause ("TinyASR closed unexpectedly on
     * this pack") and the Models card's set-aside state. Null when nothing
     * is set aside for this app version. Inspection only; the lift still
     * goes through the explicit-choice owner.
     */
    fun lastSetAsideDir(context: Context): String? =
        read(context).lastOrNull()?.substringBefore('|')?.takeIf { it.isNotBlank() }

    /**
     * TASK-1409 B2-fix (code-review round): WHEN the newest set-aside was
     * written, or null when the store is empty. The startup dialog gates
     * its TinyASR-specific message on this being AT the crash it is
     * reporting (see [setAsideTimestampMatches]): an old set-aside from an
     * earlier incident must not re-theme a later, unrelated native crash
     * (the NNAPI class).
     */
    fun lastSetAsideAt(context: Context): Long? =
        runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getLong(KEY_SET_ASIDE_AT, 0L).takeIf { it > 0L }
        }.getOrNull()

    /** Test/inspection seam: the keys in insertion order. */
    internal fun read(context: Context): List<String> =
        runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_PACKS, null).orEmpty().split('\n').filter { it.isNotBlank() }
        }.getOrDefault(emptyList())

    /**
     * TASK-1409 B2-fix (rule 1): the below-API-30 attribution rule.
     * ApplicationExitInfo (the native-crash exit reason the set-aside arm
     * requires) needs Android R, so on API 26..29 the decode marker alone
     * cannot separate a panic=abort from a user swiping the app away
     * mid-decode. THERE the requirement is TWO CONSECUTIVE deaths with the
     * marker naming the SAME pack: this store records the streak (pack dir
     * plus a counter), and the second consecutive cold start carrying the
     * same marker quarantines that pack. Any death naming a DIFFERENT pack
     * restarts the count (a real crash pair is pack-stable; a swipe pair
     * lands wherever the user was), and [clearMarkerStreak] resets it when
     * the evidence names no pack at all. True when this call was the
     * second death and the pack is now set aside.
     */
    fun noteMarkerDeathAtColdStart(context: Context, packDir: String): Boolean = runCatching {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val dir = File(packDir).absolutePath
        val next = if (prefs.getString(KEY_MARKER_STREAK_DIR, null) == dir) {
            prefs.getInt(KEY_MARKER_STREAK, 0) + 1
        } else {
            1
        }
        if (next >= 2) {
            prefs.edit()
                .remove(KEY_MARKER_STREAK_DIR).remove(KEY_MARKER_STREAK)
                .commit()
            quarantine(context, packDir)
            true
        } else {
            prefs.edit()
                .putString(KEY_MARKER_STREAK_DIR, dir)
                .putInt(KEY_MARKER_STREAK, next)
                .commit()
            false
        }
    }.getOrDefault(false)

    /**
     * TASK-1409 B2-fix (rule 1): the streak is a PENDING attribution, not
     * a fact: a cold start whose heartbeat evidence names no TinyASR pack
     * (a normal run end, a non-tinyasr death) wipes it, so an old half of
     * a pair can never complete a quarantine on its own.
     */
    fun clearMarkerStreak(context: Context) {
        runCatching {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            // Read-first no-op guard: the sweep calls this on every cold
            // start, and the steady state never wrote the streak keys.
            if (!prefs.contains(KEY_MARKER_STREAK_DIR) && !prefs.contains(KEY_MARKER_STREAK)) return
            prefs.edit()
                .remove(KEY_MARKER_STREAK_DIR).remove(KEY_MARKER_STREAK)
                .commit()
        }
    }

    /**
     * TASK-1409 B2: the debug SPI's simulated native-crash marker
     * (docs/testing-spi.md). A REAL REASON_CRASH_NATIVE exit cannot be
     * scripted on demand (the engine would have to actually abort, and no
     * reachable abort may exist in release), so the debug-only receiver's
     * op plants this one-shot marker and the cold-start set-aside arm
     * honors it as the crash evidence for the named pack. Consumed on the
     * read (the next cold start after the simulated one behaves normally).
     */
    fun simulateNativeCrash(context: Context, packDir: String) {
        runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putString(KEY_SIMULATED_CRASH, File(packDir).absolutePath).commit()
        }.onFailure { Log.w(TAG, "Failed to plant the simulated crash marker", it) }
    }

    /** The simulated marker's pack dir, or null; CLEARS the marker (one-shot). */
    fun consumeSimulatedNativeCrash(context: Context): String? = runCatching {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val dir = prefs.getString(KEY_SIMULATED_CRASH, null)
        if (dir != null) prefs.edit().remove(KEY_SIMULATED_CRASH).commit()
        dir
    }.getOrNull()

    /**
     * The key: the absolute pack dir, the catalog's gunzip pin set (the
     * pack's content identity, deterministic from catalog data on both the
     * write and the read), and the app's versionCode. A dir naming no
     * catalog variant carries an empty pin segment (dir + version still
     * identify the set-aside); a catalog that cannot be read (not yet
     * attached, parse failure) degrades to the same empty segment rather
     * than skipping the set-aside write.
     */
    internal fun key(context: Context, packDir: String, versionCode: Long): String {
        val pins = runCatching {
            BundledCatalog.byId(BuiltInBackendIds.TINYASR)
                ?.recognizedVariantForSavedPath(File(packDir).absolutePath)
                ?.let { variant ->
                    CatalogGunzip.targets(variant)
                        .joinToString(",") { (_, target) -> "${target.name}:${target.sha256}" }
                }
        }.getOrNull().orEmpty()
        return "${File(packDir).absolutePath}|$pins|$versionCode"
    }

    private fun currentVersionCode(context: Context): Long {
        // One PackageManager binder IPC per PROCESS, not per call (every
        // quarantine read derives a key): an app update restarts the
        // process, so the cached value cannot outlive its truth.
        cachedVersionCode?.let { return it }
        return runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val code = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION") info.versionCode.toLong()
            }
            cachedVersionCode = code
            code
        }.getOrDefault(0L)
    }

    @Volatile
    private var cachedVersionCode: Long? = null
}
