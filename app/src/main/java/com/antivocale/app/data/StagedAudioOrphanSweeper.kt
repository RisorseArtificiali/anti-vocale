package com.antivocale.app.data

import android.content.Context
import com.antivocale.app.data.local.LogDao
import com.antivocale.app.data.local.SessionDao
import com.antivocale.app.service.InferenceService
import com.antivocale.app.util.SharedAudioHandler
import com.antivocale.app.util.onFailureRethrowingCancel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * TASK-1335 (premortem-revised): the deferred orphan sweep for staged
 * copies under files/shared_audio. Deleting a History row does NOT unlink
 * the row's staged copy at deletion time: an Undo restores the row, a
 * queued or mid-drain request still consumes the file, and a retranscribe
 * or a fixed-name voice-note restage holds it before any row exists. So
 * every row-deletion arm arms THIS component instead; a debounced pass
 * runs [ORPHAN_SWEEP_GRACE_MS] after the last arm (and at every app
 * start) and reclaims a file only when ALL hold:
 *
 *  (a) the app staged it: [SharedAudioHandler.isAppStagedName], so a clip
 *      an operator copied in by hand is never ours to take;
 *  (b) no row references it, CANONICAL on both sides: TaskerRequestReceiver
 *      forwards the caller's raw string and the Tasker guide teaches the
 *      /data/data spelling while the app stamps /data/user/0, so a raw
 *      string comparison would miss the real owner (and take their file);
 *  (c) no live or parked session and no queued-or-mid-drain service request
 *      holds it: the 24h sweep's live-set exemption plus
 *      [InferenceService.inFlightSourcePaths];
 *  (d) the grace has elapsed: by construction, the pass never runs closer
 *      than the grace to the arm (or startup) that scheduled it, and a
 *      startup pass therefore clears every file whose deletion happened
 *      before that start.
 *
 * The 24h cleanup ([SharedAudioHandler.cleanupOldFiles]) stays exactly as
 * it is: the net for anything this pass defers past a day. Best-effort
 * and fail-safe: ANY unknown aborts the pass whole (a failed ownership
 * read, a row or holder path that fails to canonicalize: never sweep
 * blind, the 24h net stays the reclaimer); only the file side skips
 * alone, the safe direction. A failed delete parks the file for the net.
 */
@Singleton
class StagedAudioOrphanSweeper @Inject constructor(
    @ApplicationContext private val context: Context,
    private val logDao: LogDao,
    private val sessionDao: SessionDao,
    @com.antivocale.app.di.ApplicationScope private val appScope: CoroutineScope,
) {
    /**
     * The production source of exemption (c)'s request half; the tests
     * substitute their own so the stories never drive a live service
     * (the TranscriptionOrchestrator.throttleClock seam idiom).
     */
    internal var inFlightRequestPaths: () -> Set<String> = {
        InferenceService.inFlightSourcePaths()
    }

    /**
     * Where the pass launches. The @ApplicationScope contract leaves the
     * scope itself without a dispatcher and the pass is blocking
     * filesystem work, so production rides IO; the TEST seam assigns
     * EmptyCoroutineContext so the launch inherits the test scope's
     * scheduler and the grace stays virtual time.
     */
    internal var sweepLaunchContext: CoroutineContext = Dispatchers.IO

    private val lock = Any()
    private var pendingSweep: Job? = null

    companion object {
        /**
         * The ONE grace constant (premortem mandate): the pass never runs
         * closer than this to the deletion or startup that scheduled it.
         * Ten minutes past the last arm, against the Undo window and the
         * owners-without-a-row-yet window; the 24h net bounds the rest.
         *
         * A LOWER bound, not a deadline (TASK-1336, accepted limit, maintainer
         * decision 2026-12-28): the delay is an in-process coroutine, so
         * while the system keeps the app frozen in the background the pass
         * does not fire at the grace; it runs at the next wake of the
         * process (measured on the emulator: due at ten minutes, ran three
         * seconds after the first wake). Do not move it to WorkManager to
         * "fix" this without a new decision.
         */
        const val ORPHAN_SWEEP_GRACE_MS: Long = 10 * 60 * 1000L
    }

    /** The row-deletion arms' entry (deleteLog, clearLogs, both SPI arms). */
    fun scheduleAfterRowDeletion() = schedule()

    /** The app-start arm's entry (BridgeApplication). */
    fun scheduleAtStartup() = schedule()

    /**
     * The ONE trailing debounce: a single pending pass, every new arm
     * re-arms it, so the pass runs at least [ORPHAN_SWEEP_GRACE_MS] after
     * the LAST arm and therefore after each earlier one; a startup arm
     * inherits the same law, so a file orphaned before the process died
     * is never taken closer than the grace to that start.
     */
    private fun schedule() {
        synchronized(lock) {
            pendingSweep?.cancel()
            pendingSweep = appScope.launch(sweepLaunchContext) {
                delay(ORPHAN_SWEEP_GRACE_MS)
                sweepOrphans()
            }
        }
    }

    private fun canonical(path: String): String? =
        runCatching { File(path).canonicalFile.path }.getOrNull()

    /**
     * One pass. Internal so the law tests drive it directly; the
     * scheduled path is the same body behind the grace. Unknowns abort
     * the pass whole (see the class law); the per-file loop is the only
     * place a failure skips one item, and that is the safe direction.
     */
    internal suspend fun sweepOrphans() {
        val dir = SharedAudioHandler.stagedCopyDir(context)
        val files = runCatching { dir.listFiles()?.toList() }
            .onFailureRethrowingCancel()
            .getOrNull() ?: return
        if (files.isEmpty()) return

        // (b): every row's path, CANONICAL on both sides. A path that
        // fails to canonicalize aborts the pass: dropping it would blind
        // the pass to a row that may still own the file.
        val rowPathSet = mutableSetOf<String>()
        for (path in runCatching { logDao.distinctFilePaths() }
                .onFailureRethrowingCancel()
                .getOrNull() ?: return) {
            rowPathSet += canonical(path) ?: return
        }
        // (c): the 24h sweep's live-set exemption plus the service's
        // queued-or-mid-drain paths; the same abort-on-unknown law.
        val heldPathSet = mutableSetOf<String>()
        val sessions = runCatching { sessionDao.getLiveSourcePaths() }
            .onFailureRethrowingCancel()
            .getOrNull() ?: return
        for (path in sessions) heldPathSet += canonical(path) ?: return
        val requests = runCatching { inFlightRequestPaths() }
            .onFailureRethrowingCancel()
            .getOrNull() ?: return
        for (path in requests) heldPathSet += canonical(path) ?: return

        for (file in files) {
            if (!SharedAudioHandler.isAppStagedName(file.name)) continue
            // (d) holds by schedule construction.
            val path = canonical(file.path) ?: continue
            if (path in rowPathSet) continue
            if (path in heldPathSet) continue
            SharedAudioHandler.deleteStagedCopy(file.absolutePath)
        }
    }
}
