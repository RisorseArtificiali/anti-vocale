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
 * PUNTO 2 (the coordinator's round-2 decision): before the first
 * downloaded byte, the runner writes an fsynced MANIFEST into the staging
 * ([RevisionUpdateManifest]) listing the drifted names and their sidecars
 * - the names the recovery must NEVER restore into the live dir, because
 * they carry new-revision bytes. The manifest makes the restore rule
 * disk-derived for the runner's rollback arms AND the startup sweep alike
 * (a drifted file with no live homonym can never complete the live dir as
 * a mixed revision), and a staging without one cannot hold a moved file.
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
     * PUNTO 1: true once the staging dir belongs to THIS attempt (the
     * leftover closure consumed any previous state, or none existed).
     * While false, a failure arm must NOT delete the staging: it is a
     * previous attempt's leftover, possibly the only copy of moved files.
     */
    private var ownsStaging = false

    /**
     * Runs the update. [onStateChange]/[isCancelled] mirror the downloader's
     * reporting (aggregated drifted bytes, first emission with the first
     * downloaded byte); [isCancelled] is the same cooperative flag the
     * service's cancel path raises, honoured between every rename of the
     * swap. Returns the LIVE dir on success; every failure arm leaves the
     * live dir as the complete OLD revision (rolling the moves back once
     * the swap started) and deletes ONLY the staging, except the two
     * ENTRY refusals (an uncloseable leftover, a recovered dir still
     * missing files), which delete NOTHING and fail closed.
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
        if (drifted.isEmpty()) throw UpdateFailure("update without drifted files")
        // Coordinator round 2, PUNTO 1: leftovers from a previous attempt
        // or a crashed swap are CLOSED through the recovery's own core,
        // never deleted: after F1 the twins may be the ONLY copies of the
        // files a previous c1 moved out of the live dir. A retry (Riprova
        // in the same process, or Aggiorna before the startup sweep) that
        // swept them would leave a partial variant with no recovery. The
        // closure runs BEFORE the live-dir shape check so an UNCLOSEABLE
        // leftover fails with its own honest message instead of the
        // generic no-dir one.
        if (UpdateDirNames.hasTwin(liveDir)) {
            if (!RevisionUpdateRecovery.closeLeftoverTwins(liveDir, old, staging)) {
                throw UpdateFailure(
                    "could not recover the interrupted update state for ${liveDir.name}; " +
                        "nothing was deleted - retry after the next app start")
            }
            // The recovered dir is judged as the OLD revision it is: a
            // file this attempt's drift set ADDS upstream (no live homonym)
            // is this update's business, not a hole in the recovery (a
            // fresh attempt over the same state succeeds; only the retry
            // path would diverge). Code-review round 2, finding 1.
            val incomplete = requiredFiles.filterNot {
                it in drifted.keys || File(liveDir, it).isFile
            }
            if (incomplete.isNotEmpty()) {
                throw UpdateFailure(
                    "the interrupted update state for ${liveDir.name} was recovered and its " +
                        "staging downloads discarded, but the dir is still missing files " +
                        "(${incomplete.joinToString()}): re-download the variant")
            }
        }
        if (!liveDir.isDirectory) throw UpdateFailure("no installed model dir to update: ${liveDir.name}")
        // The twins (if any) are closed and the live dir stands on its own:
        // from here the staging dir is this attempt's.
        ownsStaging = true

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
        // PUNTO 2 (coordinator decision): the manifest lands on disk,
        // fsynced, BEFORE the first downloaded byte, so every state the
        // update can later crash into carries the list of names the
        // recovery must NEVER restore into the live dir (the drifted
        // downloads and their sidecars). One rule, derived from disk, for
        // the runner's rollback arms and the startup sweep alike.
        if (!RevisionUpdateManifest.write(staging, drifted.keys)) {
            throw UpdateFailure("could not write the update manifest for ${liveDir.name}")
        }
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
        val skip = RevisionUpdateManifest.plusSidecars(drifted.keys)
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
        // The reserved manifest name needs no exclusion here: the catalog
        // never lists it and the set is only ever SUBTRACTED from, so its
        // presence cannot change the verdict (by construction, the same
        // story the manifest object's KDoc tells).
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
        // The manifest rode the c3 rename into the live: remove it BEFORE
        // the old twin's cleanup, so a kill in between always leaves the
        // old twin for the sweep's stray-removal arm to pair with.
        RevisionUpdateManifest.removeStray(liveDir)
        old.deleteRecursively()
        Log.i(TAG, "revision update landed for ${liveDir.name} (${drifted.size} file(s))")
        return liveDir
    }

    /**
     * Every failure arm's one cleanup: roll the swap back, then drop the
     * staging. When the rollback cannot complete (a rename refused, or the
     * staging's manifest is unreadable), the staging may hold the ONLY
     * copies of the files c1 already moved out of the live dir, so BOTH
     * twins stay on disk for the startup sweep (code-review F1: deleting
     * them here would make the variant unrecoverable short of a full
     * re-download).
     */
    private fun abortAttempt() {
        if (swapUnderway && !RevisionUpdateRecovery.rollbackTowardLive(liveDir, old, staging)) {
            Log.e(TAG, "update rollback incomplete for ${liveDir.name}; " +
                "leaving BOTH twins to startup recovery")
            return
        }
        if (ownsStaging) discardStaging()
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
 * TASK-1351 round 2 (the coordinator's PUNTO 2 decision): the staging's
 * reserved MANIFEST. The runner writes it - fsynced - before the first
 * downloaded byte, listing the drifted names and their .size sidecars: the
 * names the recovery must NEVER restore into the live dir, because they
 * carry NEW-revision bytes (a drifted file with no live homonym - added
 * upstream, or a vanished file the probe re-offers - would otherwise be
 * moved back as though c1 had moved it, completing the live dir with MIXED
 * revisions). One disk-derived rule serves the runner's rollback arms and
 * the startup sweep alike.
 *
 * THE INVARIANT the whole design rests on: a staging dir WITHOUT a
 * manifest cannot contain a moved file (the manifest is born before the
 * first download, long before c1), so its contents are downloads only and
 * the restore step moves NOTHING; no code path may ever move a file into
 * the staging before the manifest exists. An UNREADABLE or malformed
 * manifest is never guessed at: the reader answers [Read.Unreadable] and
 * every caller fails closed, leaving the twins on disk - except the ONE
 * provable shape (TASK-1355 AC#4): a staging whose only file IS the
 * broken manifest, a crash during the manifest's own write, which holds
 * nothing anyone can lose and is discarded.
 *
 * The reserved name is dot-prefixed and matches no catalog file name, so
 * the completeness layer (catalog-name driven) and the structural
 * validator (extension driven; unknown extensions are existence-checked
 * only) both ignore it by construction.
 */
internal object RevisionUpdateManifest {

    const val FILE_NAME = ".revision-update-manifest"
    private const val END_SENTINEL = "END"
    private const val HEADER_PREFIX = "v1 "

    /**
     * The ONE expansion of "the drifted names plus their .size sidecars"
     * (the set this update OWNS on the staging side): the manifest lists
     * it and c1's move plan skips it - one spelling, so the never-restore
     * rule and the move rule can never drift apart.
     */
    fun plusSidecars(names: Set<String>): Set<String> =
        names + names.map { it + ResumeDownloadHelper.SIZE_SIDECAR_SUFFIX }

    /** Writes and fsyncs the manifest; false when the write failed. */
    fun write(staging: File, driftedNames: Set<String>): Boolean = try {
        val names = plusSidecars(driftedNames).filter { it.isNotBlank() }.sorted()
        val body = buildString {
            append(HEADER_PREFIX).append(names.size).append('\n')
            names.forEach { append(it).append('\n') }
            append(END_SENTINEL).append('\n')
        }
        java.io.FileOutputStream(File(staging, FILE_NAME)).use { out ->
            out.write(body.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        true
    } catch (e: Exception) {
        Log.w("RevisionUpdateManifest", "manifest write failed", e)
        false
    }

    /**
     * The manifest's full three-state read, owned HERE so no caller can
     * misread it: [Read.Absent] means the no-moved-files invariant (the
     * restore step must move NOTHING and succeed); [Read.Unreadable]
     * (malformed, truncated, IO error) means fail closed leaving the
     * twins, never guess - with the ONE caller-level exception the
     * object KDoc states (TASK-1355: a staging holding nothing but the
     * broken manifest is a crashed write and is discarded); [Read.Names] carries the never-restore set
     * (the listed names plus the manifest's own name).
     */
    sealed interface Read {
        data object Absent : Read
        data object Unreadable : Read
        data class Names(val neverRestore: Set<String>) : Read
    }

    fun read(staging: File): Read {
        val f = File(staging, FILE_NAME)
        if (!f.isFile) return Read.Absent
        return try {
            val lines = f.readText(Charsets.UTF_8).trim().split('\n').map { it.trim() }
            val header = lines.firstOrNull() ?: return Read.Unreadable
            if (!header.startsWith(HEADER_PREFIX)) return Read.Unreadable
            val count = header.removePrefix(HEADER_PREFIX).toIntOrNull() ?: return Read.Unreadable
            if (lines.size != count + 2) return Read.Unreadable
            if (lines.last() != END_SENTINEL) return Read.Unreadable
            val names = lines.subList(1, count + 1)
            if (names.any { it.isEmpty() || it == END_SENTINEL }) return Read.Unreadable
            Read.Names(names.toSet() + FILE_NAME)
        } catch (e: Exception) {
            Read.Unreadable
        }
    }

    /** Removes a stray manifest from a live dir (post-c3 kill window). */
    fun removeStray(live: File) {
        runCatching { File(live, FILE_NAME).delete() }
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
 *   file ABSENT in the live dir moves back into it (R2, the c1 moves
 *   undone) EXCEPT the names the staging's manifest lists (PUNTO 2: the
 *   downloaded drifted files and their sidecars carry new-revision bytes
 *   and must never complete the live dir as a mixed revision), then the
 *   staging is deleted and the acceptance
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
     * staging file that is absent in the live dir back into it, EXCEPT
     * the names the staging's manifest lists (the drifted downloads and
     * their sidecars: NEW-revision bytes that must never complete the live
     * dir as a mixed revision, PUNTO 2). A staging with NO manifest moves
     * nothing at all (the manifest is born before the first download, so
     * no moved file can exist without one). An UNREADABLE manifest moves
     * nothing and answers false: fail closed, leave the twins, no
     * guessing - with ONE self-heal exception (TASK-1355 AC#4): a staging
     * holding nothing but the broken manifest is a crash during the
     * manifest's own write (it precedes every download), so it is
     * discarded through the callers' own staging deletion instead of
     * wedging the variant behind a forever-failing state.
     * False also when a rename refused (the caller logs and leaves the
     * state to the next sweep; every step is conditional, so a retry
     * converges). The staging's deletion and the row pruning stay with the
     * callers (the runner's arms must NOT prune rows: the service removes
     * the exact rows the tap wrote).
     */
    internal fun rollbackTowardLive(live: File, old: File, staging: File): Boolean {
        if (!live.isDirectory && old.isDirectory) {
            if (!old.renameTo(live)) return false
            Log.i(TAG, "restored ${live.name} from an interrupted swap")
        }
        if (!staging.isDirectory || !live.isDirectory) return true
        // ONE listing, consumed by exactly one arm below (each arm reads
        // it differently; exactly one arm runs).
        val stagingFiles = staging.walkTopDown().filter { it.isFile }
        when (val manifest = RevisionUpdateManifest.read(staging)) {
            // THE INVARIANT (PUNTO 2): a staging with NO manifest cannot
            // hold a moved file (the manifest is fsynced before the first
            // downloaded byte, c1 comes much later), so there is nothing
            // to restore. Interim build 9e398541 violated the invariant
            // (c1 moves with no manifest), so a manifest-less staging that
            // holds files the live dir LACKS is treated as SUSPECT: fail
            // closed leaving the twins, never delete what may be the only
            // copies (code-review round 2, finding 3).
            RevisionUpdateManifest.Read.Absent -> {
                val suspect = stagingFiles
                    .any { !File(live, it.toRelativeString(staging)).exists() }
                if (suspect) {
                    Log.e(TAG, "manifest-less staging for ${live.name} holds files the live " +
                        "dir lacks; failing closed")
                    return false
                }
                return true
            }
            RevisionUpdateManifest.Read.Unreadable -> {
                // TASK-1355 (AC#4): an unreadable manifest whose staging
                // holds NOTHING but the manifest itself is a crash during
                // the manifest's own write - the runner writes it fsynced
                // BEFORE the first downloaded byte, so no download and no
                // c1 move can exist, and the staging holds nothing the
                // live dir could ever need. Discard is safe: answer true
                // with nothing restored (the callers own the staging's
                // deletion). Any other file beside the broken manifest
                // keeps the fail-closed posture below: bitrot over a
                // staging that may hold the only copies of moved files.
                val holdsOnlyTheBrokenManifest = stagingFiles
                    .all { it.name == RevisionUpdateManifest.FILE_NAME }
                if (!holdsOnlyTheBrokenManifest) {
                    Log.e(TAG, "unreadable update manifest in ${staging.name}; failing closed")
                    return false
                }
                Log.w(TAG, "unreadable update manifest with an empty staging for ${live.name}; " +
                    "discarding the crashed manifest write")
            }
            is RevisionUpdateManifest.Read.Names -> {
                val neverRestore = manifest.neverRestore
                stagingFiles
                    .map { it to it.toRelativeString(staging) }
                    .sortedBy { it.second }
                    .forEach { (moved, rel) ->
                        if (rel in neverRestore) return@forEach
                        val target = File(live, rel)
                        if (!target.exists()) {
                            target.parentFile?.mkdirs()
                            if (!moved.renameTo(target)) return false
                        }
                    }
            }
        }
        return true
    }

    /**
     * PUNTO 1: the runner's ENTRY closure of leftover twins - the same
     * restore core and cleanup order [recoverOne] runs, minus the
     * acceptance-row prune: a retry's tap rows describe the very revision
     * this attempt is about to land, and pruning them here would break the
     * post-update load gate whenever the branch runs ahead of the catalog
     * pin. True when the twins are gone and the live dir stands on its
     * own; false = fail closed, the caller must delete nothing.
     */
    internal fun closeLeftoverTwins(live: File, old: File, staging: File): Boolean {
        if (live.isDirectory && old.isDirectory) {
            // A completed swap whose cleanup died; the stray manifest that
            // rode c3 into this live goes with it (PUNTO 2 - unconditional
            // here: every shape reaching this point has no manifest in the
            // live, so this is the S4 arm's twin and stray in one step).
            old.deleteRecursively()
            RevisionUpdateManifest.removeStray(live)
            Log.i(TAG, "removed the leftover old twin of ${live.name}")
        }
        if (!rollbackTowardLive(live, old, staging)) return false
        if (staging.isDirectory) staging.deleteRecursively()
        RevisionUpdateManifest.removeStray(live)
        return !old.isDirectory && !staging.isDirectory
    }

    private fun recoverOne(storageDir: File, name: String) {
        val live = File(storageDir, name)
        val old = File(storageDir, UpdateDirNames.oldName(name))
        val staging = File(storageDir, UpdateDirNames.stagingName(name))
        if (!old.isDirectory && !staging.isDirectory) {
            // PUNTO 2: a stray manifest in an otherwise healthy live (a
            // kill between c3 and the removal) has no twin to key on; take
            // it when no runner in THIS process owns the dir (a restarted
            // update's manifest is not stray).
            if (!RevisionUpdateRunner.isActiveFor(name)) {
                RevisionUpdateManifest.removeStray(live)
            }
            return
        }

        // Code-review round 2, finding 2: an update RUNNING in this
        // process owns its twins (the sweep can race a tap that started
        // mid-iteration); leave them to the runner, exactly as settle
        // does. The runner's own entry closure bypasses recoverOne, so
        // the retry path is unaffected.
        if (RevisionUpdateRunner.isActiveFor(name)) {
            Log.i(TAG, "an update of $name is running in this process; leaving its twins alone")
            return
        }
        // ONE closure choreography (the same steps the runner's entry
        // rides); recoverOne adds only the row policy on top. The staging
        // snapshot survives the closure's own deletion of it.
        val hadStaging = staging.isDirectory
        if (!closeLeftoverTwins(live, old, staging)) {
            Log.e(TAG, "could not settle the update twins of $name; leaving them to the next sweep")
            return
        }
        if (hadStaging) {
            // An update that never landed: its rows are stale by
            // construction EXCEPT any older acceptance the live bytes
            // still match (retainMatching discriminates by content).
            if (live.isDirectory) {
                RevisionAcceptanceStore.retainMatching(name, live)
            } else {
                // No live dir and no old twin left to restore: every row
                // for this dir describes bytes that are not on disk.
                // TASK-1352: one call, not a loop (removeAllFor removes
                // exactly every file-sha pair acceptedFor would return).
                RevisionAcceptanceStore.removeAllFor(name)
            }
            Log.i(TAG, "removed the interrupted update staging for $name")
        }
    }
}
