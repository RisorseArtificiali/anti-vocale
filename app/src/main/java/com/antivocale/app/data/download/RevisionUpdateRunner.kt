package com.antivocale.app.data.download

import android.util.Log
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * TASK-1226 slice 3 (AC#4, ACCETTARE): downloads a probe-offered revision
 * of an INSTALLED catalog variant without ever putting the working install
 * at risk. The old revision stays usable until the new one is fully
 * verified; a wrong byte fails with the old variant intact.
 *
 * WHY NOT [SherpaOnnxModelDownloader.downloadModel]: it early-returns when
 * the model is installed and skips already-complete files, so it can only
 * write IN PLACE into the live dir - the one shape this contract forbids.
 * The update instead materializes a STAGING sibling ([UpdateDirNames]
 * suffixes), lays the drifted files into it from the BRANCH url (the
 * slice-2 consummation warning: never the frozen resolve/<sha> pin, whose
 * bytes can only re-verify the old pin), and swaps the whole directory in
 * only after every drifted file's bytes verify against the probe-asserted
 * sha and the staging passes the structural validation.
 *
 * P1: the staging dir is NOT a copy of the model. Every live file that is
 * not drifted is HARD-LINKED into the staging dir (same filesystem, zero
 * bytes written, mtime preserved so the load gate's warm cache keeps
 * answering for the unchanged files after the swap), with a per-file copy
 * fallback for filesystems without links; the space pre-flight counts only
 * what is really written - the drifted bytes on the link branch, plus each
 * copy as the fallback makes it.
 *
 * P2: the swap is two renames (live -> old, staging -> live); a kill
 * between them is closed by [RevisionUpdateRecovery] at the next start,
 * and the built-in orphan cleaner's valid set grows the suffix names
 * ([UpdateDirNames.guarded]) so no sweep can eat the staging or old dirs
 * while an update is in flight.
 *
 * P3: the runner never writes acceptance records. The ViewModel writes
 * them at tap and removes the exact rows on failure or cancel; a process
 * death mid-update leaves them to the recovery prune.
 *
 * Pure-JVM testable: no Android types, the HTTP layer is the shared
 * [downloadWithRetry] seam, and both the link primitive and the space
 * oracle are constructor-injectable.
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
     * staging must contain every one of them, so an update can never swap
     * in a dir that drops a file the live dir had already lost. Empty =
     * only the live dir's own set is enforced.
     */
    private val requiredFiles: Set<String> = emptySet(),
    private val usableSpace: () -> Long = { liveDir.usableSpace },
    private val hardLink: (target: File, source: File) -> Boolean = ::linkOrFalse,
) {

    private val staging: File get() = File(liveDir.parentFile, UpdateDirNames.stagingName(liveDir.name))
    private val old: File get() = File(liveDir.parentFile, UpdateDirNames.oldName(liveDir.name))

    /**
     * Runs the update. [onProgress]/[onStateChange] mirror the downloader's
     * reporting (aggregated drifted bytes); [isCancelled] is the same
     * cooperative flag the service's cancel path raises. Returns the LIVE
     * dir on success; every failure arm deletes ONLY the staging and leaves
     * the live dir byte-identical.
     */
    suspend fun run(
        onStateChange: (DownloadState) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            Result.success(runInner(onStateChange, isCancelled))
        } catch (e: CancelledSignal) {
            discardStaging()
            Result.failure(DownloadException.Cancelled("Revision update cancelled"))
        } catch (e: CancellationException) {
            discardStaging()
            throw e
        } catch (e: Exception) {
            discardStaging()
            Log.w(TAG, "revision update failed for ${liveDir.name}: ${e.message}")
            onStateChange(DownloadState.Error(e.message ?: "Revision update failed"))
            Result.failure(e)
        }
    }

    private suspend fun runInner(
        onStateChange: (DownloadState) -> Unit,
        isCancelled: () -> Boolean,
    ): File {
        checkCancelled(isCancelled, onStateChange)
        if (!liveDir.isDirectory) throw UpdateFailure("no installed model dir to update: ${liveDir.name}")
        if (drifted.isEmpty()) throw UpdateFailure("update without drifted files")
        // Leftovers from a previous attempt or a crashed swap: the staging
        // is always rebuilt from the live dir, a completed swap's old dir
        // is always deleted here (the recovery's twin for the in-process
        // case).
        discardStaging()
        old.deleteRecursively()

        // P1: materialize the staging with hard links (copy fallback),
        // counting what is really written.
        materializeStaging()

        // The pre-flight covers ONLY the drifted bytes: the hard-linked
        // files cost nothing (P1's correction of the full-copy plan).
        val driftedBytes = driftedSizes.values.sum()
        val requiredBytes = (driftedBytes * SPACE_HEADROOM).toLong().coerceAtLeast(1L)
        val availableBytes = usableSpace()
        if (availableBytes < requiredBytes) {
            val mb = { v: Long -> v / (1024L * 1024L) }
            throw UpdateFailure(
                "Insufficient storage. Need ~${mb(requiredBytes)}MB, have ${mb(availableBytes)}MB available.")
        }

        downloadDrifted(onStateChange, isCancelled)
        verifyDrifted()
        validateStaging()
        return swap()
    }

    /** Links or copies every live file except the drifted ones and their sidecars. */
    private fun materializeStaging() {
        staging.mkdirs()
        val skip = buildSet {
            drifted.keys.forEach { name ->
                add(name)
                add(name + ResumeDownloadHelper.SIZE_SIDECAR_SUFFIX)
            }
        }
        liveDir.walkTopDown().forEach { source ->
            val rel = source.toRelativeString(liveDir)
            if (source.isDirectory) return@forEach
            if (rel in skip) return@forEach
            val target = File(staging, rel)
            target.parentFile?.mkdirs()
            if (hardLink(target, source)) return@forEach
            // Copy fallback: space-check what this branch really writes.
            if (usableSpace() < source.length()) {
                throw UpdateFailure(
                    "Insufficient storage to stage the update " +
                        "(need ${source.length()} bytes for $rel, have ${usableSpace()} available).")
            }
            source.copyTo(target, overwrite = true)
            // Keep the mtime so the load gate's warm cache keeps answering
            // for unchanged files after the swap (the link branch gets this
            // for free).
            runCatching {
                Files.setLastModifiedTime(
                    target.toPath(), Files.getLastModifiedTime(source.toPath()))
            }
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

    /** Structural validation on the whole staging plus a completeness pass. */
    private fun validateStaging() {
        // Content files only: the .size sidecars are downloader bookkeeping
        // (hard-linked for unchanged files, rewritten fresh by the drifted
        // files' own download), and a sidecar-less file still reads complete
        // to CatalogModelValidator's rules.
        fun contentFiles(root: File): Set<String> = root.walkTopDown().filter {
            it.isFile && !it.name.endsWith(ResumeDownloadHelper.SIZE_SIDECAR_SUFFIX)
        }.map { it.toRelativeString(root) }.toSortedSet()
        val liveFiles = contentFiles(liveDir)
        val stagingFiles = contentFiles(staging)
        val missing = (liveFiles + requiredFiles) - stagingFiles
        if (missing.isNotEmpty()) {
            throw UpdateFailure("staging is missing files the install had: ${missing.joinToString()}")
        }
        val findings = runCatching { DownloadedModelIntegrity.validate(staging) }.getOrDefault(emptyList())
        if (findings.isNotEmpty()) {
            throw UpdateFailure("Downloaded revision is incomplete or corrupt: " +
                findings.joinToString { it.describe() })
        }
    }

    /** The two-rename swap; failures roll back or leave the recovery's state. */
    private fun swap(): File {
        if (!liveDir.renameTo(old)) {
            throw UpdateFailure("could not move the installed dir aside for the swap")
        }
        if (!staging.renameTo(liveDir)) {
            // Roll the old bytes back; if even that fails, the startup
            // recovery owns the state (live absent, old present).
            if (!old.renameTo(liveDir)) {
                Log.e(TAG, "swap rollback failed for ${liveDir.name}; leaving the state to startup recovery")
            }
            throw UpdateFailure("could not swap the updated dir in")
        }
        old.deleteRecursively()
        Log.i(TAG, "revision update landed for ${liveDir.name} (${drifted.size} file(s))")
        return liveDir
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

    private companion object {
        const val TAG = "RevisionUpdateRunner"
        const val SPACE_HEADROOM = 1.1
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
}

/** The production hard-link primitive; false when the filesystem refuses. */
internal fun linkOrFalse(target: File, source: File): Boolean = try {
    Files.createLink(target.toPath(), source.toPath())
    true
} catch (e: Exception) {
    false
}

/**
 * P2: the startup recovery for the swap's crash windows. For every valid
 * dir name under one storage root:
 * - live missing and old present: the kill landed BETWEEN the two renames;
 *   the old bytes are the last good live revision, rename them back;
 * - a staging dir present: an update that never completed (crash during
 *   download or between verify and swap); delete it and prune the
 *   acceptance rows whose sha matches no live byte (P3);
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

    private fun recoverOne(storageDir: File, name: String) {
        val live = File(storageDir, name)
        val old = File(storageDir, UpdateDirNames.oldName(name))
        val staging = File(storageDir, UpdateDirNames.stagingName(name))
        val anyTwin = old.isDirectory || staging.isDirectory
        if (!anyTwin) return

        if (!live.isDirectory && old.isDirectory) {
            // Mid-swap kill: the old bytes are the live revision again.
            if (!old.renameTo(live)) {
                Log.e(TAG, "could not restore $name from its old twin")
                return
            }
            Log.i(TAG, "restored $name from an interrupted swap")
        } else if (live.isDirectory && old.isDirectory) {
            // Completed swap whose cleanup died.
            old.deleteRecursively()
            Log.i(TAG, "removed the leftover old twin of $name")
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
