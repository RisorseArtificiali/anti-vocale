package com.antivocale.app.data.download

import android.util.Log
import java.io.File
import org.json.JSONObject

/**
 * TASK-1226 slice 3 (AC#4, ACCETTARE): the persisted baseline of a revision
 * the user accepted through the update flow - the MTP .version-marker
 * lesson the slice-2 review demanded before any update surface could ship.
 *
 * A record is written AT TAP, before any dispatch (decision D14: a hard
 * kill after the directory swap must find the acceptance already on disk,
 * or the swap re-opens the destructive TASK-1222 loop at the next load).
 * The record joins the load gates' acceptance composition ADDITIVELY
 * ([com.antivocale.app.transcription.ModelDirIntegrity.healedAcceptablePinSets]):
 * the current pin and the shipped history stay in the set, so the OLD
 * revision keeps loading while the update is in flight and after it.
 *
 * A file's value is a LIST of shas, append-order (oldest first), deduped:
 * recording a SECOND accepted revision must never evict the sha the disk
 * still holds - a single-value map would reject a working install the
 * moment the user accepts a second update (the NON ROMPERE rule). The list
 * is deliberately unbounded: pruning a row the disk still matches is the
 * one truncation that can break a working install, and each row is ~64
 * bytes acquired only per explicit user acceptance.
 *
 * P3: a FAILED or CANCELLED update must not leave its records behind (a
 * lingering probe-asserted sha would both hide the re-offer from the probe
 * baseline and sit in the load gate's accepted set): the failure/cancel
 * arms call [remove] with the exact rows the tap wrote, and the startup
 * recovery prunes rows whose sha matches no live byte ([retainMatching]).
 *
 * Mechanics mirror [PinHeals]: a JSON file under filesDir, synchronized,
 * tmp+rename writes (TASK-1361: a refused rename is a declared failure,
 * never an in-place rewrite of the live file), idempotent [init], a
 * corrupt file degrades to empty.
 * NOT Room: no schema, no migration (the dispatch forbids touching the
 * schema in this slice).
 */
object RevisionAcceptanceStore {

    private const val TAG = "RevisionAcceptStore"
    private const val STORE_FILE = "revision-acceptance.json"

    /** dirName -> (fileName -> accepted shas, oldest first). Null until [init]. */
    @Volatile private var accepted: MutableMap<String, MutableMap<String, MutableList<String>>>? = null
    private var storeFile: File? = null
    private val lock = Any()

    /** Idempotent; [filesDir] is the app's private storage root. */
    fun init(filesDir: File) {
        synchronized(lock) {
            if (accepted != null) return
            val f = File(filesDir, STORE_FILE)
            storeFile = f
            // No non-local return (the PinHeals review rule): an early
            // return would skip the assignment and silently drop every
            // acceptance for the process lifetime.
            accepted = runCatching { parse(f.readText()) }
                .onFailure { Log.w(TAG, "acceptance store unreadable; starting empty", it) }
                .getOrDefault(mutableMapOf())
        }
    }

    /** The shas accepted for one file, oldest first; empty when none. */
    fun accepted(dir: String, file: String): List<String> =
        synchronized(lock) { accepted?.get(dir)?.get(file)?.toList() ?: emptyList() }

    /** The whole dir's acceptance rows (a snapshot copy). */
    fun acceptedFor(dir: String): Map<String, List<String>> =
        synchronized(lock) {
            accepted?.get(dir)?.mapValues { it.value.toList() } ?: emptyMap()
        }

    /**
     * Appends one accepted sha (dedup, order preserved) and persists.
     * TASK-1361: the [persist] contract applies. On a refused write the
     * row is still accepted for this process (the in-memory map stays
     * ahead); the uninitialized arm drops it outright.
     */
    fun record(dir: String, file: String, sha: String): Boolean {
        synchronized(lock) {
            val store = storeFile ?: return false
            val map = accepted ?: return false
            val rows = map.getOrPut(dir) { mutableMapOf() }
                .getOrPut(file) { mutableListOf() }
            if (!rows.any { it.equals(sha, ignoreCase = true) }) rows.add(sha)
            return persist(store, map)
        }
    }

    /**
     * P3: removes one exact (file, sha) row - the row a failed update
     * wrote. TASK-1361: the [persist] contract applies; on false the row
     * lingers on disk (the fail-safe direction: NON ROMPERE keeps
     * accepting).
     */
    fun remove(dir: String, file: String, sha: String): Boolean {
        synchronized(lock) {
            val store = storeFile ?: return false
            val map = accepted ?: return false
            val rows = map[dir]?.get(file) ?: return true
            rows.removeAll { it.equals(sha, ignoreCase = true) }
            if (rows.isEmpty()) map[dir]?.remove(file)
            if (map[dir]?.isEmpty() == true) map.remove(dir)
            return persist(store, map)
        }
    }

    /**
     * TASK-1345: removes EVERY row of a dir. The delete lane's arm: a
     * deleted variant must leave no acceptance rows behind, or a stale
     * row would sit in the load gate's accepted set and hide a re-offer
     * from the probe baseline after a re-download. Idempotent; the
     * uninitialized no-op contract matches [remove].
     *
     * TASK-1361: the [persist] contract applies; an absent dir is a no-op
     * true (the disk already reflects the request).
     */
    fun removeAllFor(dir: String): Boolean {
        synchronized(lock) {
            val store = storeFile ?: return false
            val map = accepted ?: return false
            if (map.remove(dir) == null) return true
            return persist(store, map)
        }
    }

    /**
     * The recovery prune: keeps only the rows whose sha matches the live
     * bytes in [liveDir]. Runs only in the crash windows (a leftover
     * staging or old dir), so the hashing cost is paid exactly when the
     * alternative is a stale row breaking the probe baseline or the gate.
     * Unreadable files keep their rows (a transient IO failure must not
     * erase an acceptance).
     *
     * TASK-1361: the [persist] contract applies; nothing to prune is a
     * no-op true, and on false the pruned rows linger on disk (the
     * fail-safe direction).
     */
    fun retainMatching(dirName: String, liveDir: File): Boolean {
        synchronized(lock) {
            val store = storeFile ?: return false
            val map = accepted ?: return false
            val rows = map[dirName] ?: return true
            val retained = mutableMapOf<String, MutableList<String>>()
            for ((file, shas) in rows) {
                val onDisk = File(liveDir, file)
                if (!onDisk.isFile) continue
                val actual = runCatching { HashVerifier.sha256(onDisk) }.getOrNull()
                if (actual == null) {
                    retained[file] = shas.toMutableList()
                    continue
                }
                val keep = shas.filter { it.equals(actual, ignoreCase = true) }
                if (keep.isNotEmpty()) retained[file] = keep.toMutableList()
            }
            if (retained.isEmpty()) map.remove(dirName) else map[dirName] = retained
            return persist(store, map)
        }
    }

    /**
     * Test isolation: forces a fresh store rooted at [filesDir]. ONE lock
     * scope covers the wipe AND the re-init (java monitors re-enter, so
     * init's own synchronized is fine inside): a record() or init() from a
     * still-running coroutine of a previous test can otherwise land
     * between the two sections, repopulate [accepted], and make init's
     * early-return keep the wrong state for the rest of the class.
     */
    internal fun resetForTest(filesDir: File) {
        synchronized(lock) {
            accepted = null
            storeFile = File(filesDir, STORE_FILE)
            init(filesDir)
        }
    }

    /**
     * TASK-1361: tmp+rename or nothing. The live store is NEVER opened for
     * writing; the writeText fallback this replaces could tear the live
     * file mid-write and degrade the whole acceptance baseline to empty at
     * the next init, the exact crash class the tmp step exists to prevent.
     *
     * The caller-visible contract, shared by every mutating arm: true
     * means the disk reflects the request (a no-op arm needs no write);
     * false means it does not. The false causes are an uninitialized
     * store, a tmp write that threw (caught and logged below), or a rename
     * the storage refused twice (one immediate retry, the mandated second
     * attempt; a same-dir rename rarely recovers back-to-back, but the
     * retry costs one syscall). The single Boolean does not distinguish
     * them, so a consuming caller must not treat false as retryable until
     * init has run. On a refused rename the live file is left
     * byte-identical and the tmp is deleted best-effort (a leftover is
     * inert: no read path targets the tmp name, and the next persist
     * overwrites it); the in-memory map keeps the change, and the next
     * successful persist retries the whole map.
     */
    private fun persist(store: File, map: Map<String, Map<String, List<String>>>): Boolean =
        runCatching {
            val tmp = File(store.parentFile, "$STORE_FILE.tmp")
            tmp.writeText(encode(map))
            // The second renameTo is the deliberate one-retry contract,
            // not a duplicate: do not collapse it to a single call.
            if (tmp.renameTo(store) || tmp.renameTo(store)) return@runCatching true
            tmp.delete()
            Log.w(TAG, "acceptance store rename refused twice; live file untouched")
            false
        }.onFailure { Log.w(TAG, "acceptance store write failed", it) }
            .getOrDefault(false)

    private fun encode(map: Map<String, Map<String, List<String>>>): String {
        val root = JSONObject()
        for ((dir, files) in map) {
            val filesObj = JSONObject()
            for ((file, shas) in files) {
                filesObj.put(file, org.json.JSONArray(shas))
            }
            root.put(dir, filesObj)
        }
        return root.toString(2)
    }

    private fun parse(text: String): MutableMap<String, MutableMap<String, MutableList<String>>> {
        val out = mutableMapOf<String, MutableMap<String, MutableList<String>>>()
        val root = JSONObject(text)
        val dirs = root.keys()
        while (dirs.hasNext()) {
            val dir = dirs.next()
            val files = root.optJSONObject(dir) ?: continue
            val fileKeys = files.keys()
            val fileMap = mutableMapOf<String, MutableList<String>>()
            while (fileKeys.hasNext()) {
                val file = fileKeys.next()
                val arr = files.optJSONArray(file) ?: continue
                val shas = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val sha = arr.optString(i, "").trim().lowercase()
                    if (sha.length == 64 && sha.all { it.isDigit() || it in 'a'..'f' }) shas.add(sha)
                }
                if (shas.isNotEmpty()) fileMap[file] = shas
            }
            if (fileMap.isNotEmpty()) out[dir] = fileMap
        }
        return out
    }
}
