package com.antivocale.app.data.download

import android.util.Log
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * TASK-1226 slice 3 (AC#4, ACCETTARE), redesigned by TASK-1351: downloads a
 * probe-offered revision of an INSTALLED catalog variant without ever
 * putting the working install at risk. The old revision stays usable until
 * the new one is fully verified; a wrong byte fails with the old variant
 * intact.
 *
 * WHY NOT [SherpaOnnxModelDownloader.downloadModel]: it early-returns when
 * the model is installed and skips already-complete files, so it can only
 * write IN PLACE into the live dir - the one shape this contract forbids.
 *
 * TASK-1351 (the P1 redesign): the staging dir holds ONLY the drifted
 * files, downloaded from the BRANCH url (the slice-2 consummation warning:
 * never the frozen resolve/<sha> pin, whose bytes can only re-verify the
 * old pin). The original P1 hard-linked the unchanged files into the
 * staging; Android makes that unreachable (AOSP SELinux has neverallowed
 * `link` for every untrusted-app domain since 6.0, with no OEM escape -
 * the citations live in the TASK-1351 record), so on the device the link
 * branch always fell back to writing the whole variant again. There is no
 * link seam anymore; instead, AFTER verify and validate, the unchanged
 * files MOVE from the live dir into the staging by RENAME - metadata
 * only, same inode, same mtime, zero bytes written - and the space
 * pre-flight counts exactly what the device writes: the drifted bytes
 * (plus the usual headroom).
 *
 * The swap (all of it AFTER the new revision is fully verified, so the
 * old bytes are intact and loadable until the last moment):
 * c1 every live file that is not drifted (nor a drifted file's .size
 * sidecar) renames live/<rel> -> staging/<rel>; c2 renames live -> old
 * (only the old drifted bytes remain inside); c3 renames staging -> live
 * (the new revision lands WHOLE - never a complete dir with mixed
 * revisions); c4 deletes the old twin. The metadata window c1..c3 is tens
 * of milliseconds for ~34 files.
 *
 * Every crash window and every in-process failure/cancel arm converges
 * through the SAME restore moves the startup recovery runs
 * ([RevisionUpdateRecovery.rollbackTowardLive]): restore old -> live when
 * the live is absent, then move every staging file that is absent in the
 * live back into it. Recovery is deliberately ROLLBACK-ONLY: completing
 * forward would need a verified-staging marker, and the cost of a
 * rollback is re-downloading the drifted bytes at the next tap.
 *
 * P2: a kill in any window is closed by [RevisionUpdateRecovery] at the
 * next start, and the built-in orphan cleaner's valid set grows the
 * suffix names ([UpdateDirNames.guarded]) so no sweep can eat the staging
 * or old dirs while an update is in flight.
 *
 * P3: the runner never writes acceptance records. The ViewModel writes
 * them at tap and removes the exact rows on failure or cancel; a process
 * death mid-update leaves them to the recovery prune.
 *
 * Pure-JVM testable: no Android types, the HTTP layer is the shared
 * [downloadWithRetry] seam, and the space oracle is
 * constructor-injectable.
 */
class RevisionUpdateRunner(
    private val liveDir: File,
    /** fileName -> the probe-asserted sha256 of the revision being downloaded. */
    private val drifted: Map<String, String>,
    /** fileName -> the BRANCH url the drifted bytes download from. */
    private val branchUrls: Map<String, String>,
    /** fileName -> the resolved expected byte size (progress and the pre-flight). */
    private val driftedSizes: Map<String, Long>,
    /**
     * The variant's REQUIRED file names (the catalog's files list): the
     * post-swap dir must contain every one of them, so an update can never
     * swap in a dir that drops a file the live dir had already lost - and
     * a file ADDED upstream (absent from the live dir, present in the
     * catalog) is enforced on the STAGING, because the drifted set is the
     * only thing the swap does not move. Empty = only the live dir's own
     * set is enforced.
     */
    private val requiredFiles: Set<String> = emptySet(),
    private val usableSpace: () -> Long = { liveDir.usableSpace },
) {

    private val staging: File get() = File(liveDir.parentFile, UpdateDirNames.stagingName(liveDir.name))
    private val old: File get() = File(liveDir.parentFile, UpdateDirNames.oldName(liveDir.name))

    /** True once the first c1 rename has happened: the failure arms must roll back. */
    private var swapUnderway = false

    /**
     * Runs the update. [onStateChange]/[isCancelled] mirror the downloader's
     * reporting (aggregated drifted bytes, first emission with the first
     * downloaded byte); [isCancelled] is the same cooperative flag the
     * service's cancel path raises, honoured between every rename of the
     * swap. Returns the LIVE dir on success; every failure arm leaves the
     * live dir as the complete OLD revision (rolling the moves back once
     * the swap started) and deletes ONLY the staging.
     */
    suspend fun run(
        onStateChange: (DownloadState) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): Result<File> {
        // Code-review F5: a second runner for the same dir would sweep the
        // first one's rollback bytes (its twins) mid-swap; the UI lanes
        // make this unreachable today, the claim-and-refuse keeps it
        // closed. Set.add is the atomic check-and-claim.
        if (!activeDirs.add(liveDir.name)) {
            val msg = "an update of ${liveDir.name} is already running in this process"
            Log.w(TAG, msg)
            onStateChange(DownloadState.Error(msg))
            return Result.failure(IllegalStateException(msg))
        }
        try {
            return withContext(Dispatchers.IO) {
                try {
                    Result.success(runInner(onStateChange, isCancelled))
                } catch (e: CancelledSignal) {
                    abortAttempt()
                    Result.failure(DownloadException.Cancelled("Revision update cancelled"))
                } catch (e: CancellationException) {
                    abortAttempt()
                    throw e
                } catch (e: Exception) {
                    abortAttempt()
                    Log.w(TAG, "revision update failed for ${liveDir.name}: ${e.message}")
                    onStateChange(DownloadState.Error(e.message ?: "Revision update failed"))
                    Result.failure(e)
                }
            }
        } finally {
            activeDirs.remove(liveDir.name)
        }
    }

    private suspend fun runInner(
        onStateChange: (DownloadState) -> Unit,
        isCancelled: () -> Boolean,
    ): File {
        checkCancelled(isCancelled, onStateChange)
        if (!liveDir.isDirectory) throw UpdateFailure("no installed model dir to update: ${liveDir.name}")
        if (drifted.isEmpty()) throw UpdateFailure("update without drifted files")
        // Leftovers from a previous attempt or a crashed swap: the twins
        // always go before the attempt rebuilds them (the recovery's
        // in-process twin; one spelling with the delete lanes).
        UpdateDirNames.deleteTwinsOf(liveDir)

        // The pre-flight covers ONLY the drifted bytes: those are the only
        // bytes the update writes (TASK-1351's honest budget - the
        // unchanged files move by rename).
        val driftedBytes = driftedSizes.values.sum()
        val requiredBytes = (driftedBytes * SPACE_HEADROOM).toLong().coerceAtLeast(1L)
        val availableBytes = usableSpace()
        if (availableBytes < requiredBytes) {
            val mb = { v: Long -> v / (1024L * 1024L) }
            throw UpdateFailure(
                "Insufficient storage. Need ~${mb(requiredBytes)}MB, have ${mb(availableBytes)}MB available.")
        }

        staging.mkdirs()
        downloadDrifted(onStateChange, isCancelled)
        verifyDrifted()
        val plan = movePlan()
        validateStaging(plan)
        return swap(plan, isCancelled, onStateChange)
    }

    /**
     * The c1 move plan, built from ONE walk of the live dir: every live
     * FILE except the drifted ones and their .size sidecars (the
     * downloader rewrites those for the drifted files it owns), each with
     * its cached relative path. Deterministic (sorted by that path) so a
     * kill-point test can walk prefixes of the same sequence the swap
     * executes; the cached rels keep the sort and the moves at one
     * toRelativeString per file.
     */
    internal fun movePlan(): List<Pair<File, String>> {
        val skip = buildSet {
            drifted.keys.forEach { name ->
                add(name)
                add(name + ResumeDownloadHelper.SIZE_SIDECAR_SUFFIX)
            }
        }
        return liveDir.walkTopDown()
            .filter { it.isFile }
            .map { it to it.toRelativeString(liveDir) }
            .filter { (_, rel) -> rel !in skip }
            .sortedBy { it.second }
            .toList()
    }

    /** One c1 rename: live file -> the same relative path in the staging. */
    internal fun moveToStaging(source: File) {
        val rel = source.toRelativeString(liveDir)
        val target = File(staging, rel)
        target.parentFile?.mkdirs()
        if (!source.renameTo(target)) {
            throw UpdateFailure("could not stage $rel for the swap")
        }
    }

    private suspend fun downloadDrifted(
        onStateChange: (DownloadState) -> Unit,
        isCancelled: () -> Boolean,
    ) {
        val totalBytes = driftedSizes.values.sum().coerceAtLeast(1L)
        var doneBytes = 0L
        for ((name, _) in drifted) {
            checkCancelled(isCancelled, onStateChange)
            val url = branchUrls[name]
                ?: throw UpdateFailure("no branch url for the drifted file $name")
            val size = driftedSizes[name] ?: 0L
            val target = File(staging, name)
            target.parentFile?.mkdirs()
            val config = DownloadConfig(
                url = url,
                tempFile = target,
                targetFile = target,
                estimatedSizeBytes = size,
                connectTimeoutMs = 60_000,
                readTimeoutMs = 120_000,
                isCancelled = isCancelled,
            )
            val result = downloadWithRetry(
                config = config,
                tag = TAG,
                onProgress = { _, _, _ -> },
                onStateChange = { state -> onStateChange(state) },
            )
            val file = result.getOrElse { e -> throw UpdateFailure(e.message ?: "download of $name failed") }
            doneBytes += file.length()
            val progress = (doneBytes.toFloat() / totalBytes).coerceIn(0f, 1f)
            onStateChange(DownloadState.Downloading(
                bytesDownloaded = doneBytes,
                totalBytes = totalBytes,
                progressPercent = progress * 100f))
        }
    }

    /**
     * The completion check against THE REVISION BEING DOWNLOADED (AC#4):
     * the shared directory verifier with the probe-asserted shas as the
     * expected hashes. An unreadable file throws and lands in [run]'s
     * generic failure arm (staging deleted, live intact) - the same
     * outcome as a mismatch, with the honest cause in the message.
     */
    private fun verifyDrifted() {
        val failed = HashVerifier.verifyDirectory(staging, drifted)
        if (failed.isNotEmpty()) {
            throw UpdateFailure(
                "SHA-256 verification failed for the downloaded revision: ${failed.joinToString()}. " +
                    "The installed revision is unchanged.")
        }
    }

    /**
     * Structural validation on the downloaded files plus the completeness
     * pass over the POST-SWAP dir the swap would build: the staging's
     * downloaded drifted files PLUS the files [movePlan] moves must cover
     * the live dir's own set and the catalog's required set. A file added
     * upstream is therefore demanded from the staging before any move
     * happens.
     */
    private fun validateStaging(plan: List<Pair<File, String>>) {
        // Content files only: the .size sidecars are downloader bookkeeping
        // (moved with the unchanged files, rewritten fresh by the drifted
        // files' own download), and a sidecar-less file still reads complete
        // to CatalogModelValidator's rules.
        fun contentFiles(root: File): Set<String> = root.walkTopDown().filter {
            it.isFile && !it.name.endsWith(ResumeDownloadHelper.SIZE_SIDECAR_SUFFIX)
        }.map { it.toRelativeString(root) }.toSortedSet()
        val stagingFiles = contentFiles(staging)
        val movedByC1 = plan.map { it.second }
            .filterNot { it.endsWith(ResumeDownloadHelper.SIZE_SIDECAR_SUFFIX) }.toSet()
        val driftedPresent = drifted.keys.filter { File(liveDir, it).isFile }
        val liveFiles = movedByC1 + driftedPresent
        val missing = (liveFiles + requiredFiles) - stagingFiles - movedByC1
        if (missing.isNotEmpty()) {
            throw UpdateFailure("staging is missing files the install had: ${missing.joinToString()}")
        }
        val findings = runCatching { DownloadedModelIntegrity.validate(staging) }.getOrDefault(emptyList())
        if (findings.isNotEmpty()) {
            throw UpdateFailure("Downloaded revision is incomplete or corrupt: " +
                findings.joinToString { it.describe() })
        }
    }

    /**
     * The move-then-swap: c1 renames, c2/c3 the two directory renames,
     * c4 the old twin's cleanup. The cooperative cancel is honoured
     * between every rename; any exit from here after the first rename
     * rolls back through [RevisionUpdateRecovery.rollbackTowardLive] in
     * [run]'s arms.
     */
    private fun swap(
        plan: List<Pair<File, String>>,
        isCancelled: () -> Boolean,
        onStateChange: (DownloadState) -> Unit,
    ): File {
        swapUnderway = true
        for ((source, _) in plan) {
            checkCancelled(isCancelled, onStateChange)
            moveToStaging(source)
        }
        checkCancelled(isCancelled, onStateChange)
        if (!liveDir.renameTo(old)) {
            throw UpdateFailure("could not move the installed dir aside for the swap")
        }
        checkCancelled(isCancelled, onStateChange)
        if (!staging.renameTo(liveDir)) {
            // The catch arm's rollbackSwap restores the old bytes; if even
            // that fails, the startup recovery owns the state.
            throw UpdateFailure("could not swap the updated dir in")
        }
        old.deleteRecursively()
        Log.i(TAG, "revision update landed for ${liveDir.name} (${drifted.size} file(s))")
        return liveDir
    }

    /**
     * Every failure arm's one cleanup: roll the swap back, then drop the
     * staging. When the rollback cannot complete (a rename refused), the
     * staging may hold the ONLY copies of the files c1 already moved out
     * of the live dir, so BOTH twins stay on disk for the startup sweep
     * (code-review F1: deleting them here would make the variant
     * unrecoverable short of a full re-download).
     */
    private fun abortAttempt() {
        if (swapUnderway &&
            !RevisionUpdateRecovery.rollbackTowardLive(
                liveDir, old, staging, skip = driftedSkipSet())) {
            Log.e(TAG, "update rollback incomplete for ${liveDir.name}; " +
                "leaving BOTH twins to startup recovery")
            return
        }
        discardStaging()
    }

    /**
     * The in-process rollback must never drag a DOWNLOADED drifted file
     * back into the live dir (code-review F2): a drifted file with no
     * live homonym (added upstream, or a vanished file the probe re-offers)
     * sits in the staging as NEW-revision bytes, and restoring it would
     * complete the live dir with MIXED revisions. The sweep's crash
     * windows carry the same exposure and CANNOT derive this set from
     * disk (the no-markers design); the gap and its fix options are
     * recorded in the TASK-1351 notes for the coordinator.
     */
    private fun driftedSkipSet(): Set<String> = buildSet {
        drifted.keys.forEach { name ->
            add(name)
            add(name + ResumeDownloadHelper.SIZE_SIDECAR_SUFFIX)
        }
    }

    private fun checkCancelled(isCancelled: () -> Boolean, onStateChange: (DownloadState) -> Unit) {
        if (isCancelled()) {
            onStateChange(DownloadState.Cancelled("User cancelled"))
            throw CancelledSignal()
        }
    }

    private fun discardStaging() {
        runCatching { staging.deleteRecursively() }
    }

    private class CancelledSignal : Exception()
    private class UpdateFailure(message: String) : Exception(message)

    companion object {
        private const val TAG = "RevisionUpdateRunner"
        private const val SPACE_HEADROOM = 1.1
        private val activeDirs: MutableSet<String> =
            java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

        /**
         * TASK-1351 (condition a): true while THIS process is running an
         * update for [dirName]. The write lanes consult it through
         * [RevisionUpdateRecovery.settle] to fail closed instead of
         * settling a twin a live runner still owns.
         */
        fun isActiveFor(dirName: String): Boolean = dirName in activeDirs
    }
}

/**
 * The staging/old sibling names an in-flight update owns, and the guard the
 * built-in orphan cleaner's valid set must grow so a sweep can never eat
 * them mid-update (P2: that cleaner is name-based with NO grace period).
 */
object UpdateDirNames {
    const val STAGING_SUFFIX = "-update"
    const val OLD_SUFFIX = "-old"

    fun stagingName(dirName: String): String = dirName + STAGING_SUFFIX
    fun oldName(dirName: String): String = dirName + OLD_SUFFIX

    /** The orphan-cleaner guard: valid names plus their update twins. */
    fun guarded(valid: Set<String>): Set<String> =
        valid + valid.flatMap { listOf(stagingName(it), oldName(it)) }

    /** TASK-1351 (condition a): true when an update twin sits beside [liveDir]. */
    fun hasTwin(liveDir: File): Boolean =
        File(liveDir.parentFile, stagingName(liveDir.name)).isDirectory ||
            File(liveDir.parentFile, oldName(liveDir.name)).isDirectory

    /**
     * TASK-1351 (condition a): the DELETE lanes' twin consumption. A
     * deleted variant must take its update twins with it: a surviving -old
     * twin would make the startup recovery RESTORE the variant onto a dir
     * the user just deleted (the resurrection arm of R1), and a surviving
     * staging would outlive the variant it belonged to. Idempotent.
     */
    fun deleteTwinsOf(liveDir: File) {
        if (!hasTwin(liveDir)) return
        val parent = liveDir.parentFile ?: return
        runCatching {
            File(parent, stagingName(liveDir.name)).deleteRecursively()
            File(parent, oldName(liveDir.name)).deleteRecursively()
        }
    }
}

/**
 * P2: the startup recovery for the swap's crash windows, and the shared
 * restore core the runner's in-process rollback arms reuse. For every
 * valid dir name under one storage root:
 * - live missing and old present: the kill landed BETWEEN the two renames;
 *   the old bytes are the last good live revision, rename them back (R1);
 * - a staging dir present: an update that never landed; every staging
 *   file ABSENT in the live dir moves back into it (R2 - the c1 moves
 *   undone; the downloaded drifted files all have homonyms in the live
 *   dir and stay put), then the staging is deleted and the acceptance
 *   rows whose sha matches no live byte are pruned (P3). When NO live dir
 *   and no old twin exist, nothing is resurrected: every row of the dir
 *   goes (the residual state another lane's delete left behind);
 * - live and old both present: a COMPLETED swap whose cleanup died; delete
 *   the old dir, keep the records (the live bytes need them).
 *
 * Runs on [RevisionAcceptanceStore]'s initialized state (the caller owns
 * [RevisionAcceptanceStore.init]); every step is individually contained so
 * one unreadable dir cannot abort the sweep.
 */
object RevisionUpdateRecovery {

    private const val TAG = "RevisionUpdateRecovery"

    fun sweep(storageDir: File, validDirNames: Set<String>) {
        if (!storageDir.isDirectory) return
        for (name in validDirNames) {
            runCatching { recoverOne(storageDir, name) }
                .onFailure { Log.w(TAG, "recovery failed for $name", it) }
        }
    }

    /**
     * TASK-1351 (condition a): the WRITE lanes' pre-flight (the
     * re-download arm of [SherpaOnnxModelDownloader.downloadModel]). True
     * when [modelDir] carries no update twin, or when the twins were a
     * crash leftover and were just settled through the sweep's own
     * [recoverOne] (deferred-to-the-sweep semantics, run inline). False
     * when an update for this dir is RUNNING in this process: the caller
     * must fail closed, never rebuild a live dir a runner still owns.
     */
    fun settle(modelDir: File): Boolean {
        if (!UpdateDirNames.hasTwin(modelDir)) return true
        if (RevisionUpdateRunner.isActiveFor(modelDir.name)) return false
        val parent = modelDir.parentFile ?: return false
        // Code-review F3: recoverOne swallows its own rename refusals, so
        // the verdict is the DISK, not the call's success.
        runCatching { recoverOne(parent, modelDir.name) }
        return !UpdateDirNames.hasTwin(modelDir)
    }

    /**
     * The R1+R2 core the sweep and the runner's rollback arms share:
     * restore old -> live when the live dir is absent, then move every
     * staging file that is absent in the live dir back into it. False when
     * a rename refused (the caller logs and leaves the state to the next
     * sweep; every step is conditional, so a retry converges). The
     * staging's deletion and the row pruning stay with the callers (the
     * runner's arms must NOT prune rows: the service removes the exact
     * rows the tap wrote).
     */
    internal fun rollbackTowardLive(
        live: File,
        old: File,
        staging: File,
        /** Rels never restored into the live dir (the runner passes its drifted set). */
        skip: Set<String> = emptySet(),
    ): Boolean {
        if (!live.isDirectory && old.isDirectory) {
            if (!old.renameTo(live)) return false
            Log.i(TAG, "restored ${live.name} from an interrupted swap")
        }
        if (staging.isDirectory && live.isDirectory) {
            staging.walkTopDown()
                .filter { it.isFile }
                .map { it to it.toRelativeString(staging) }
                .sortedBy { it.second }
                .forEach { (moved, rel) ->
                    if (rel in skip) return@forEach
                    val target = File(live, rel)
                    if (!target.exists()) {
                        target.parentFile?.mkdirs()
                        if (!moved.renameTo(target)) return false
                    }
                }
        }
        return true
    }

    private fun recoverOne(storageDir: File, name: String) {
        val live = File(storageDir, name)
        val old = File(storageDir, UpdateDirNames.oldName(name))
        val staging = File(storageDir, UpdateDirNames.stagingName(name))
        if (!old.isDirectory && !staging.isDirectory) return

        if (live.isDirectory && old.isDirectory) {
            // Completed swap whose cleanup died.
            old.deleteRecursively()
            Log.i(TAG, "removed the leftover old twin of $name")
        }
        if (!rollbackTowardLive(live, old, staging)) {
            Log.e(TAG, "could not settle the update twins of $name; leaving them to the next sweep")
            return
        }
        if (staging.isDirectory) {
            // An update that never landed: its rows are stale by
            // construction EXCEPT any older acceptance the live bytes
            // still match (retainMatching discriminates by content).
            staging.deleteRecursively()
            if (live.isDirectory) {
                RevisionAcceptanceStore.retainMatching(name, live)
            } else {
                // No live dir and no old twin left to restore: every row
                // for this dir describes bytes that are not on disk.
                RevisionAcceptanceStore.acceptedFor(name).forEach { (file, shas) ->
                    shas.forEach { RevisionAcceptanceStore.remove(name, file, it) }
                }
            }
            Log.i(TAG, "removed the interrupted update staging for $name")
        }
    }
}
