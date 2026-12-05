package com.antivocale.app.work

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.documentfile.provider.DocumentFile
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.antivocale.app.R
import com.antivocale.app.data.CallRecordingFilenames
import com.antivocale.app.data.FileSnapshot
import com.antivocale.app.data.FolderScanPlanner
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.ScheduledFolderStore
import com.antivocale.app.service.AudioRequestIntent
import com.antivocale.app.service.InferenceEnqueue
import com.antivocale.app.service.InferenceService
import com.antivocale.app.service.ResultNotificationFactory
import com.antivocale.app.transcription.BackendRegistry
import com.antivocale.app.transcription.TranscriptionBackendManager
import com.antivocale.app.transcription.preCopyGateFor
import com.antivocale.app.util.AppNotificationChannel
import com.antivocale.app.util.SharedAudioHandler
import com.antivocale.app.util.canPostNotification
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.TimeUnit

/**
 * TASK-741 (GH #125) slice 3: the scheduled folder scan. One run lists one
 * watched folder through SAF, feeds the listing to [FolderScanPlanner],
 * copies every stable unenqueued file into app storage (the service
 * consumes LOCAL paths, exactly like a share), and enqueues it through
 * [InferenceEnqueue] with [InferenceService.SOURCE_FOLDER_WATCH]. The
 * demoted snapshot (Failed enqueues back to enqueuedAt = null, per the
 * planner's worker-duty contract) is persisted before returning.
 *
 * The worker duties the planner's KDoc names as contract:
 *  - an empty or failed listing is scan-abandoned: the persisted-grant
 *    check below skips folders whose tree permission is gone, and a grant
 *    that is held but lists nothing is treated as a genuinely-empty
 *    folder (the enqueued-facts-kept policy bounds the damage of a
 *    provider hiccup to the awaiting entries' stability wait);
 *  - overlapping scans of the SAME folder must not run: [scanMutexes]
 *    serializes per folder across the periodic run and the manual
 *    scan-now (a second arrival returns success; the in-flight scan
 *    covers it).
 *
 * Wired for DI via [HiltWorker] like [SubtitleChoiceTimeoutWorker].
 */
@HiltWorker
class ScheduledFolderWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val store: ScheduledFolderStore,
    /** TASK-1037: the live-session sources the share-dir sweep must exempt. */
    private val sessionDao: com.antivocale.app.data.local.SessionDao,
    private val transcriptionBackendManager: TranscriptionBackendManager,
    private val backendRegistry: BackendRegistry,
    private val preferencesManager: PreferencesManager,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val treeUri = inputData.getString(KEY_TREE_URI)
            ?: return Result.failure()
        val scanNow = inputData.getBoolean(KEY_SCAN_NOW, false)
        return scanFolder(treeUri, scanNow)
    }

    /** scanNow is slice 4's seam: the manual trigger distinguishes its runs
     *  (logging/UX); the serialization treats both identically. */
    private suspend fun scanFolder(treeUriString: String, scanNow: Boolean): Result {
        // Per-folder serialization: the planner's read-plan-write window is
        // not protected by the store's mutation mutex, so a periodic run and
        // a manual scan-now of the same folder must not interleave.
        val mutex = scanMutexes.computeIfAbsent(treeUriString) { Mutex() }
        if (!mutex.tryLock()) {
            Log.i(TAG, "Scan of $treeUriString already in flight; skipping this run")
            return Result.success()
        }
        try {
            val folder = store.byUri(treeUriString) ?: run {
                // Removed between schedule and run: drop the schedule with it.
                ScheduledFolderScheduler.cancel(applicationContext, treeUriString)
                return Result.success()
            }
            // Uri.parse is lenient (never throws for non-null); a garbage
            // string simply matches no persisted grant below.
            val treeUri = Uri.parse(treeUriString)
            if (!grantHeld(treeUri)) {
                Log.w(TAG, "Persisted grant lost for $treeUriString; scan abandoned (record kept)")
                return Result.success()
            }
            // ONE projection query replaces DocumentFile's 4N+1 binder
            // round trips, and (the load-bearing part) makes a BROKEN
            // listing distinguishable from an EMPTY folder: a null cursor
            // or a throwing query is scan-abandoned with the snapshot kept
            // verbatim, while an empty cursor with the grant held is a
            // genuinely-empty folder and plans normally (review F1).
            val childrenWithUris = try {
                listChildren(treeUri) ?: run {
                    Log.w(TAG, "Listing failed for $treeUriString; scan abandoned, snapshot kept")
                    return Result.success()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Listing threw for $treeUriString; scan abandoned, snapshot kept", e)
                return Result.success()
            }
            // The record already carries the snapshot; a second store read
            // would re-decode the same JSON for one field.
            val previous = folder.snapshot
            // ONE backend identity per scan: the SELECTED preference id
            // (the backend a folder-watch request will run on, no override
            // here; the TASK-873 rule keys on the selection, not the
            // resident engine, which can lag the selection or sit
            // unloaded). It feeds the planner's re-arm key, the pre-copy
            // gate below, and the refusal stamp, so a mid-scan flip cannot
            // split any of the three.
            val selectedBackendId = preferencesManager.transcriptionBackend.first()
            val plan = FolderScanPlanner.plan(
                childrenWithUris.map { it.first }, previous, now = System.currentTimeMillis(),
                selectedBackendId = selectedBackendId,
            )
            if (plan.toEnqueue.isEmpty()) {
                // Quiet scan: skip the no-op write when nothing moved.
                if (plan.nextSnapshot != previous) {
                    store.saveSnapshot(treeUriString, plan.nextSnapshot)
                }
                return Result.success()
            }

            // The snapshot is persisted per successful enqueue, not once at
            // the end: a worker cancellation (the 10-minute stop limit, an
            // OEM freezer kill) mid-batch must not re-open the double-
            // transcription race the per-folder mutex closed (review F2).
            val working = plan.nextSnapshot.toMutableList()
            var enqueued = 0
            var failed = 0
            var refused = 0
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                // TASK-1129: the gate rides the SAME per-scan selected id
                // the planner re-arm key and the refusal stamp use (the
                // one-source rule above). A blank selection (auto) or an
                // id the registry lacks resolves no descriptor, so the
                // probe is skipped (fail-open: the post-copy decode gates
                // still refuse the staged file).
                val preCopyGate = if (plan.toEnqueue.isNotEmpty()) {
                    transcriptionBackendManager.preCopyGateFor(
                        selectedBackendId, backendRegistry, preferencesManager)
                } else null
                for (child in plan.toEnqueue) {
                    val uri = childrenWithUris.firstOrNull { it.first.name == child.name }?.second
                    val stamped: com.antivocale.app.data.FileSnapshot
                    if (uri == null) {
                        // Defensive: a planner name the listing lacks is a
                        // retry, never a silent consume of the dedup fact.
                        Log.w(TAG, "No uri for planned ${child.name}; demoting")
                        stamped = FileSnapshot(child.name, child.size, null)
                        failed++
                    } else {
                        val copy = SharedAudioHandler.copyToAppStorage(
                            applicationContext, uri, preCopyGate = preCopyGate)
                        val outcome = (copy as? SharedAudioHandler.CopyResult.Success)
                            ?.let { InferenceEnqueue.start(applicationContext, buildServiceIntent(it.path, child.name, treeUriString)) }
                        when (val settled = scanFileOutcome(
                            child.name, child.size, System.currentTimeMillis(), copy, outcome,
                            refusedBy = selectedBackendId)
                        ) {
                            is ScanFileOutcome.Enqueued -> {
                                stamped = settled.snapshot
                                enqueued++
                            }
                            is ScanFileOutcome.Refused -> {
                                stamped = settled.snapshot
                                refused++
                                Log.i(TAG, "Pre-copy gate refused ${child.name}; " +
                                    "stamped terminal under backend ${settled.snapshot.refusedBy}")
                            }
                            is ScanFileOutcome.Retry -> {
                                // The demote-not-drop contract: the entry keeps
                                // its size baseline and retries next scan.
                                Log.w(TAG, "Copy/enqueue failed or memory-ceiling refused for ${child.name}; demoting to retry next scan")
                                stamped = settled.snapshot
                                failed++
                            }
                        }
                    }
                    val idx = working.indexOfFirst { it.name == child.name }
                    if (idx >= 0) working[idx] = stamped
                    store.saveSnapshot(treeUriString, working)
                }
            }
            // In the background-only regime weeks can pass without an app
            // open, and the share-dir cleanup runs only at process start:
            // the scan tail owns its copies' hygiene.
            runCatching {
                val exempt = runCatching { sessionDao.getLiveSourcePaths().toSet() }
                    .getOrDefault(emptySet())
                SharedAudioHandler.cleanupOldFiles(applicationContext, exemptPaths = exempt)
            }
            // The visible trace for terminally refused files: where a
            // copied-and-enqueued file got a History ERROR row, a pre-copy
            // refusal enqueues nothing and leaves none. One quiet,
            // self-replacing summary per refusing scan.
            if (refused > 0) {
                postRefusedFilesSummary(applicationContext, refused)
            }
            Log.i(
                TAG,
                "Scanned $treeUriString${if (scanNow) " (manual)" else ""}: " +
                    "$enqueued enqueued, $failed failed and demoted" +
                    (if (refused > 0) ", $refused refused (terminal)" else "") +
                    ", ${plan.awaitingStability.size} awaiting stability" +
                    if (plan.morePending) ", batch cap deferred the tail" else "",
            )
            return Result.success()
        } finally {
            mutex.unlock()
        }
    }

    /**
     * The single-query listing: (child, uri) pairs, or NULL when the
     * provider answered nothing (scan-abandoned). A directory MIME or a
     * missing name filters the row; the document id builds the child uri
     * for the copy.
     */
    private fun listChildren(treeUri: Uri): List<Pair<FolderScanPlanner.Child, Uri>>? {
        val root = DocumentsContract.getTreeDocumentId(treeUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, root)
        val cursor = applicationContext.contentResolver.query(
            childrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            ),
            null, null, null,
        ) ?: return null
        cursor.use { c ->
            val nameIx = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIx = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeIx = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_SIZE)
            val mtimeIx = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            val idIx = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val out = ArrayList<Pair<FolderScanPlanner.Child, Uri>>(c.count)
            while (c.moveToNext()) {
                val name = c.getString(nameIx) ?: continue
                val mime = c.getString(mimeIx) ?: continue
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
                val size = if (c.isNull(sizeIx)) 0L else c.getLong(sizeIx)
                val mtime = if (c.isNull(mtimeIx)) 0L else c.getLong(mtimeIx)
                val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, c.getString(idIx))
                out += FolderScanPlanner.Child(name, size, mtime) to uri
            }
            return out
        }
    }

    private fun grantHeld(treeUri: Uri): Boolean =
        com.antivocale.app.util.TreeUris.holdsPersistableReadGrant(applicationContext, treeUri)

    /**
     * The share-shaped request (local path + request type), with the folder
     * watch as the source so History rows and the skip logic can tell the
     * origin apart; no source package (no calling app).
     */
    private fun buildServiceIntent(localPath: String, fileName: String, treeUri: String): Intent =
        // TASK-776: the shared audio-request factory; the taskId stays
        // local because its derivation is this worker's contract.
        AudioRequestIntent.make(
            applicationContext,
            InferenceService.SOURCE_FOLDER_WATCH,
            // The tree uri rides the id: two folders holding a
            // same-named file scanned in the same millisecond must not
            // collide (the service drops duplicate task ids silently).
            "fwatch_${treeUri.hashCode().toUInt()}_${System.currentTimeMillis()}_${fileName.hashCode().toUInt()}",
            localPath,
            senderName = CallRecordingFilenames.callerFromFileName(fileName))

    companion object {
        private const val TAG = "ScheduledFolderWorker"
        const val KEY_TREE_URI = "tree_uri"
        const val KEY_SCAN_NOW = "scan_now"

        /**
         * The refused-files summary's fixed id (2506, documented free
         * headroom under the allocator base; see
         * ResultNotificationFactory's reserved-range table).
         * Self-replacing: one live summary at a time, re-posted only when
         * a later scan refuses NEW files (a terminal refusal never
         * re-enters the eligible pool while the refusing backend stays
         * selected, so each file refuses at most once per backend).
         */
        const val REFUSED_SUMMARY_NOTIFICATION_ID = 2506

        /**
         * The summary notification itself, separated from the post so the
         * JVM harness can pin its content without notification-permission
         * setup. The batch-summary family: the interrupted-runs channel
         * (one step below the result channel's heads-up), because this is
         * an informative "background work that will never complete"
         * trace, not a result.
         */
        internal fun refusedSummaryNotification(
            context: Context,
            refused: Int,
        ): Notification =
            ResultNotificationFactory(context).alertNotification(
                title = context.getString(R.string.folder_watch_title),
                text = context.resources.getQuantityString(
                    R.plurals.folder_watch_refused_files, refused, refused),
                priority = NotificationCompat.PRIORITY_DEFAULT,
                channel = AppNotificationChannel.INTERRUPTED_RUNS,
            )

        /** Posts [refusedSummaryNotification]. Best effort: the user's
         *  channel or app being silenced logs and skips (the refusal facts
         *  are already stamped either way, so a dropped post loses only
         *  the trace, never the dedup state). */
        internal fun postRefusedFilesSummary(context: Context, refused: Int) {
            val channel = AppNotificationChannel.INTERRUPTED_RUNS
            channel.create(context)
            if (!canPostNotification(context, channel)) {
                Log.w(TAG, "Refused-files summary skipped: notifications disabled")
                return
            }
            context.getSystemService(NotificationManager::class.java)?.notify(
                REFUSED_SUMMARY_NOTIFICATION_ID, refusedSummaryNotification(context, refused))
        }

        /** The per-folder serialization (see the class KDoc). */
        private val scanMutexes = java.util.concurrent.ConcurrentHashMap<String, Mutex>()
    }
}

/**
 * One planned file's scan-loop outcome (TASK-1129 review F3): the snapshot
 * entry to persist plus which counter the scan log credits. Pure, so the
 * terminal-vs-retry policy is JVM-testable without WorkManager (this
 * worker's only JVM harness covers its non-loop halves).
 */
internal sealed interface ScanFileOutcome {
    /** Handed over: the planner's never-again stamp (enqueuedAt). */
    data class Enqueued(val snapshot: FileSnapshot) : ScanFileOutcome

    /** A terminal policy pre-copy refusal
     *  ([SharedAudioHandler.CopyResult.isTerminalPolicyRefusal] owns which:
     *  the byte bound, and a duration over the heap-only per-device bound
     *  the producer stamps [SharedAudioHandler.CopyResult.DurationTooLong.exceedsStableCeiling]):
     *  the never-again stamp settles the file under the REFUSING backend
     *  (the stamp carries its id; a later scan under a different selected
     *  backend re-arms the entry), and the scan posts the refused-files
     *  summary so the silent-consume class stays visible. */
    data class Refused(val snapshot: FileSnapshot) : ScanFileOutcome

    /** A transient copy or enqueue failure - including a duration refused
     *  only by the RAM-derived ceiling (the volatile class; TASK-1130:
     *  [SharedAudioHandler.CopyResult.isTerminalPolicyRefusal] keeps it off
     *  the permanent list): keep the size baseline and retry next
     *  scan (enqueuedAt = null). */
    data class Retry(val snapshot: FileSnapshot) : ScanFileOutcome
}

internal fun scanFileOutcome(
    name: String,
    size: Long,
    now: Long,
    copy: SharedAudioHandler.CopyResult,
    enqueueOutcome: InferenceEnqueue.Outcome?,
    /** The backend id the scan's gate resolved for (the SELECTED
     *  preference id). Required: the Refused arm is reachable only through
     *  a gate, so its caller always has the id in hand. */
    refusedBy: String?,
): ScanFileOutcome = when {
    copy is SharedAudioHandler.CopyResult.Success &&
        enqueueOutcome !is InferenceEnqueue.Outcome.Failed ->
        ScanFileOutcome.Enqueued(FileSnapshot(name, size, now))
    // TASK-1130: [SharedAudioHandler.CopyResult.isTerminalPolicyRefusal]
    // owns which refusals stamp never-again. The stamp scopes the
    // never-again to [refusedBy]'s backend: every pre-copy refusal class
    // fires only through a gate whose backend could not stream, so a
    // streaming-capable successor re-offers the file.
    copy.isTerminalPolicyRefusal ->
        ScanFileOutcome.Refused(FileSnapshot(name, size, now, refusedBy))
    else -> ScanFileOutcome.Retry(FileSnapshot(name, size, null))
}

/**
 * The scheduling half of slice 3: keeps one unique periodic name per folder
 * (the store's period drives the interval), cancels schedules for removed
 * folders, and posts the manual scan-now one-shot under the same per-folder
 * name family.
 */
object ScheduledFolderScheduler {

    private const val TAG = "scheduled_folder_watch"
    private const val URI_TAG_PREFIX = "fw:"

    private fun uniqueName(treeUri: String) = "scheduled_folder_scan:$treeUri"

    /**
     * The two-directional reconcile: enqueues (or updates) one unique
     * periodic per watched folder AND cancels schedules whose folder record
     * is gone (a zombie wake per period otherwise survives every restart,
     * review F6; enumeration rides the TAG, the tree uri comes from the
     * work's own input data).
     */
    fun sync(context: Context, folders: List<com.antivocale.app.data.WatchedFolder>) {
        val wm = WorkManager.getInstance(context)
        val wanted = folders.associateBy { it.treeUri }
        for (folder in wanted.values) {
            enqueuePeriodic(wm, folder)
        }
        val infos: List<androidx.work.WorkInfo> = kotlinx.coroutines.runBlocking {
            wm.getWorkInfosByTag(TAG).get()
        }
        for (info in infos) {
            if (info.state.isFinished) continue
            val treeUri = info.tags.firstOrNull { it.startsWith(URI_TAG_PREFIX) }?.removePrefix(URI_TAG_PREFIX)
            if (treeUri != null && treeUri !in wanted) {
                Log.w(TAG, "Cancelling zombie folder-watch schedule (folder record gone): ${info.id}")
                wm.cancelWorkById(info.id)
            }
        }
    }

    /** Cancels one folder's schedule when its record goes away. */
    fun cancel(context: Context, treeUri: String) {
        WorkManager.getInstance(context).cancelUniqueWork(uniqueName(treeUri))
    }

    /**
     * The targeted reconcile for one mutation (TASK-741 slice 4): the caller
     * holds the changed folder, so the full sync (every folder re-enqueued
     * plus the zombie sweep) is strictly more work than the one enqueue.
     * The sweep stays owned by remove (a direct cancel) and by the app-start
     * self-heal.
     */
    fun enqueueFolder(context: Context, folder: com.antivocale.app.data.WatchedFolder) {
        enqueuePeriodic(WorkManager.getInstance(context), folder)
    }

    /**
     * The one enqueue arm [sync] and [enqueueFolder] share (review F3): the
     * unique name, the UPDATE policy, both tags, and the input data are one
     * contract with two callers - a future change landing in only one site
     * would silently break the other (the zombie sweep enumerates by TAG,
     * the worker resolves its folder from KEY_TREE_URI).
     */
    private fun enqueuePeriodic(wm: WorkManager, folder: com.antivocale.app.data.WatchedFolder) {
        wm.enqueueUniquePeriodicWork(
            uniqueName(folder.treeUri),
            ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<ScheduledFolderWorker>(folder.periodHours.toLong(), TimeUnit.HOURS)
                // The family tag enumerates every folder-watch work for
                // the zombie sweep; the per-uri tag identifies WHICH
                // folder (WorkInfo 2.10 exposes tags but not input data).
                .addTag(TAG)
                .addTag("$URI_TAG_PREFIX${folder.treeUri}")
                .setInputData(
                    Data.Builder().putString(ScheduledFolderWorker.KEY_TREE_URI, folder.treeUri).build(),
                )
                .build(),
        )
    }

    /**
     * The manual trigger (slice 4's Scan now button): a plain one-shot.
     * Deliberately NOT expedited (TASK-803): on API 26-30 WorkManager routes
     * every expedited request through the foreground fallback and calls
     * getForegroundInfo(), whose CoroutineWorker default throws; the work
     * then resolves FAILED and the tapped scan silently never runs. Expedited
     * buys nothing here (on 31+ this policy already falls back to a normal
     * request under quota pressure), and overlap with a running periodic
     * scan of the same folder is prevented by the worker's per-folder mutex,
     * not by the name (a one-shot cannot share a periodic's unique slot
     * without replacing the schedule).
     */
    fun scanNow(context: Context, treeUri: String) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            "${uniqueName(treeUri)}_now",
            ExistingWorkPolicy.KEEP,
            scanNowRequest(treeUri),
        )
    }

    internal fun scanNowRequest(treeUri: String): OneTimeWorkRequest =
        OneTimeWorkRequestBuilder<ScheduledFolderWorker>()
            .setInputData(
                Data.Builder()
                    .putString(ScheduledFolderWorker.KEY_TREE_URI, treeUri)
                    .putBoolean(ScheduledFolderWorker.KEY_SCAN_NOW, true)
                    .build(),
            )
            .build()
}
