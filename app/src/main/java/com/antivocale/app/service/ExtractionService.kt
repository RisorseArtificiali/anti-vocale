package com.antivocale.app.service

import android.app.Notification
import android.app.NotificationManager
import com.antivocale.app.util.AppNotificationChannel
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.antivocale.app.R
import com.antivocale.app.data.download.DownloadState
import com.antivocale.app.data.download.RevisionProbe
import com.antivocale.app.data.download.RevisionAcceptanceStore
import com.antivocale.app.data.download.RevisionUpdateRunner
import java.io.File
import com.antivocale.app.data.HuggingFaceTokenManager
import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.transcription.BuiltInBackendIds
import com.antivocale.app.transcription.standaloneVariantTitle
import com.antivocale.app.transcription.LlmTranscriptionBackend
import com.antivocale.app.transcription.SherpaModelDownloader
import com.antivocale.app.util.CrashReporter
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

/**
 * Foreground service that wraps model download + extraction so it survives
 * screen-off and background interruption.
 *
 * Supports concurrent downloads — each variant runs in its own coroutine job.
 * The ViewModel observes [progressState] to update per-variant UI state.
 *
 * The download target is identified by a plain model KEY string: a bundled
 * catalog entry id, the Gemma entry ([LlmTranscriptionBackend.BACKEND_ID])
 * included. There is no per-model dispatch: EVERY key routes through
 * [SherpaModelDownloader], whose completion carries the variant DIRECTORY
 * (the shape the ViewModel completion arm resolves; TASK-1241).
 *
 * Notification follows the same pattern as [InferenceService].
 */
@AndroidEntryPoint
class ExtractionService : Service() {

    @Inject lateinit var huggingFaceTokenManager: HuggingFaceTokenManager
    @Inject lateinit var biasingVocabSupplement: com.antivocale.app.data.download.BiasingVocabSupplement
    @Inject @com.antivocale.app.di.ApplicationScope lateinit var applicationScope: kotlinx.coroutines.CoroutineScope

    companion object {
        const val TAG = "ExtractionService"
        val CHANNEL_ID = AppNotificationChannel.EXTRACTION.id
        // Internal so the reserved-range contract test (ResultNotificationFactoryTest,
        // TASK-329) can pin the band's derived top instead of a stale-able literal.
        internal const val NOTIFICATION_ID_BASE = 2001
        internal const val NOTIFICATION_ID_RANGE = 100

        const val ACTION_CANCEL = "com.antivocale.app.CANCEL_EXTRACTION"

        /** Model key: a bundled catalog entry id, or [LlmTranscriptionBackend.BACKEND_ID]. */
        const val EXTRA_MODEL_KEY = "model_key"
        const val EXTRA_VARIANT = "variant"

        /**
         * TASK-365: the ONE download-dispatch intent (the UI confirm dialog
         * and the model_download SPI op share it; the extras contract lives
         * here, not in two hand-built sites).
         */
        fun downloadIntent(context: android.content.Context, entryId: String, variantName: String): Intent =
            Intent(context, ExtractionService::class.java).apply {
                putExtra(EXTRA_MODEL_KEY, entryId)
                putExtra(EXTRA_VARIANT, variantName)
            }
        const val EXTRA_CANCEL_VARIANT = "cancel_variant"

        /**
         * TASK-1226 slice 3: this dispatch is a REVISION UPDATE of an
         * installed variant, not a fresh download. The drifted files and
         * their probe-asserted shas ride along (parallel lists); sizes carry
         * -1 for files whose remote size the probe did not report.
         */
        const val EXTRA_REVISION_UPDATE = "revision_update"
        const val EXTRA_UPDATE_FILES = "update_files"
        const val EXTRA_UPDATE_SHAS = "update_shas"
        const val EXTRA_UPDATE_SIZES = "update_sizes"

        /**
         * TASK-1226 slice 3: the ONE revision-update dispatch intent (the
         * downloadIntent twin). [drifted] maps fileName -> probe-asserted
         * sha; [remoteSizes] the per-file remote byte size the probe
         * reported (null for unknown).
         */
        fun revisionUpdateIntent(
            context: android.content.Context,
            entryId: String,
            variantName: String,
            drifted: Map<String, String>,
            remoteSizes: Map<String, Long?>,
        ): Intent = Intent(context, ExtractionService::class.java).apply {
            putExtra(EXTRA_MODEL_KEY, entryId)
            putExtra(EXTRA_VARIANT, variantName)
            putExtra(EXTRA_REVISION_UPDATE, true)
            putStringArrayListExtra(EXTRA_UPDATE_FILES, ArrayList(drifted.keys))
            putStringArrayListExtra(EXTRA_UPDATE_SHAS, ArrayList(drifted.values))
            putExtra(EXTRA_UPDATE_SIZES, LongArray(drifted.size) { i ->
                remoteSizes[drifted.keys.elementAt(i)] ?: -1L })
        }

        /**
         * Shared progress state — ViewModel collects this.
         *
         * Uses [MutableSharedFlow] (not StateFlow) so that concurrent progress
         * emissions from parallel downloads are not lost due to conflation.
         */
        private val _progressState = MutableSharedFlow<ExtractionProgress>(
            extraBufferCapacity = 64,
            onBufferOverflow = BufferOverflow.DROP_OLDEST
        )
        val progressState = _progressState.asSharedFlow()

        /**
         * Test seam (TASK-1241): emits exactly as the service's download
         * arms do, so JVM tests drive the real ModelViewModel completion
         * arm (the catalog save + auto-select gate) without a running
         * service. The service itself never calls this.
         */
        @androidx.annotation.VisibleForTesting
        fun emitProgressForTest(progress: ExtractionProgress) {
            _progressState.tryEmit(progress)
        }

        /**
         * TASK-1352: the ONE owner of the in-flight transfer signal, the
         * same map that already tracked the running jobs (lifted from the
         * instance to the companion: the service outlives every ViewModel,
         * and the reader the delete guard needs must see it without having
         * started the transfer). Keyed "$modelKey:$variant" ([jobKey]) and
         * covering BOTH lanes, the fresh download and the revision update,
         * which share the key space (the reason a download dispatch must
         * refuse over a running update). Claimed at the job's launch in
         * onStartCommand (with an isCompleted recheck so a job that died
         * before the put cannot wedge the key) and released by IDENTITY
         * in the job's own finally AFTER the terminal emission has left
         * the flow: membership is exactly "this process is running a
         * transfer for this variant" on every path the guard can race,
         * including a cancel unwind (cancelJobByKey leaves the entry) and
         * a restart (the cancelled job's unwind strips nothing but its
         * own claim). The only earlier releases are teardown paths that
         * cancel everything (onDestroy, the bulk cancel), where no
         * transfer is meant to survive.
         */
        private val activeJobs = ConcurrentHashMap<String, ActiveTransfer>()

        /**
         * TASK-1359: the lane of the job holding the key, riding the SAME
         * map entry (no second registry). The fresh-download refusal needs
         * to know WHICH lane holds the key; storing it beside the Job the
         * claim already owns keeps the two facts from diverging.
         */
        private class ActiveTransfer(val job: Job, val isRevisionUpdate: Boolean)

        /** Builds the unique key of a transfer job/track pair. */
        private fun jobKey(modelKey: String, variant: String?): String =
            "$modelKey:${variant ?: ""}"

        /**
         * True while a transfer for [modelKey]:[variant] is running in
         * this process (either lane). The ViewModel's delete/clear guards
         * read this: it survives ViewModel recreation and sees transfers
         * the ViewModel never started (a download crossing a recreation,
         * the debug SPI's direct dispatch), the blindness TASK-1345's
         * ViewModel-local signals left open. NOT to be confused with
         * [com.antivocale.app.data.download.RevisionUpdateRunner.isActiveFor]
         * (dirName-keyed, update lane only, runner start to runner end):
         * that one guards the FILE lanes that consume swap twins; this is
         * the guard-level owner because only it covers plain downloads and
         * keys on the pair the UI lanes use.
         */
        fun isTransferInFlight(modelKey: String, variant: String?): Boolean =
            activeJobs.containsKey(jobKey(modelKey, variant))

        /**
         * TASK-1359: true while a REVISION-UPDATE job of
         * [modelKey]:[variant] runs in this process. The fresh-download
         * refusal reads this at onStartCommand and the debug SPI's
         * model_download pre-check answers its envelope from it; the
         * answer can change between the pre-check and the dispatch, which
         * is why the service-side refusal stays the authoritative guard.
         */
        fun isRevisionUpdateInFlight(modelKey: String, variant: String?): Boolean =
            revisionUpdateHoldsKey(jobKey(modelKey, variant))

        /** The lane probe [isRevisionUpdateInFlight] and onStartCommand's
         *  refusal share: ONE encoding of "the UPDATE lane holds this key". */
        private fun revisionUpdateHoldsKey(key: String): Boolean =
            activeJobs[key]?.isRevisionUpdate == true

        /** Test seam (the emitProgressForTest precedent): claims the SAME
         *  map the service claims at job launch, for a transfer the test
         *  drives by hand (the ViewModel never started it). Returns the
         *  claimed job so a test can observe a cancel (or its absence,
         *  TASK-1359); the added return type is source-compatible with
         *  the existing call sites. */
        @androidx.annotation.VisibleForTesting
        fun claimTransferForTest(
            modelKey: String,
            variant: String?,
            isRevisionUpdate: Boolean = false,
        ): Job {
            val job = Job()
            activeJobs[jobKey(modelKey, variant)] = ActiveTransfer(job, isRevisionUpdate)
            return job
        }

        /** Test seam: releases a [claimTransferForTest] claim. */
        @androidx.annotation.VisibleForTesting
        fun releaseTransferForTest(modelKey: String, variant: String?) {
            activeJobs.remove(jobKey(modelKey, variant))
        }

        /** Test seam (the house resetForTest precedent): the map
         *  is process-global, so a claiming test class must not leak its
         *  claims into the next class of the same fork. */
        @androidx.annotation.VisibleForTesting
        fun resetTransfersForTest() {
            activeJobs.clear()
        }
    }

    data class ExtractionProgress(
        val modelKey: String,
        val variant: String? = null,
        val downloadState: DownloadState,
        /**
         * TASK-1226 slice 3: this emission belongs to a REVISION UPDATE,
         * not a fresh download. The service outlives the ViewModel (a
         * foreground service with its own scope), so the routing
         * discriminator must ride the PAYLOAD, never ViewModel memory: a
         * ViewModel recreated mid-update reads the flag and keeps the
         * update's terminal arms (no saved-path rewrite, no auto-select).
         * TASK-1352: NO default: a construction site that omits the lane
         * must not silently claim the fresh-download lane (the footgun the
         * catch arms fell into; the service's one emit lambda derives it,
         * test sites name it).
         */
        val isRevisionUpdate: Boolean,
    )

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob() + CrashReporter.handler)

    /** Keys of downloads whose user-requested cancel is in progress. */
    private val cancellingKeys = mutableSetOf<String>()

    /** Per-download display names for notifications. */
    private val displayNames = ConcurrentHashMap<String, String>()

    /** Stable notification ID per download key (shared banded derivation: see
     *  ResultNotificationFactory.bandedNotificationId for the mask rationale). */
    private fun notificationIdForKey(key: String): Int =
        ResultNotificationFactory.bandedNotificationId(key.hashCode(), NOTIFICATION_ID_BASE, NOTIFICATION_ID_RANGE)

    /** Resolves a human-readable model name for the notification. */
    private fun resolveDisplayName(modelKey: String, variant: String?): String {
        // The llm key is a catalog key now (TASK-365): the catalog arm
        // covers every built-in, so no Gemma fallback remains.
        if (BundledCatalog.byId(modelKey) != null) {
            // TASK-947: a slotted title (whistle's size, qwen3's count)
            // formats its catalog args instead of leaking the literal %1$d;
            // TASK-1225: the standalone notification title rides the shared
            // resolver (a cohere variant title alone is a bare language name).
            return standaloneVariantTitle(modelKey, variant)
        }
        return modelKey
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        Log.i(TAG, "Service created")
    }

    /**
     * TASK-1032 A: the startId of the most recent delivery; teardown stops
     * are conditional on it so a startForegroundService delivery landing
     * during a teardown owns the service instead of dying to our
     * unconditional stop (the InferenceService comment documents the
     * ActiveServices mechanics).
     */
    @Volatile private var lastStartId = -1

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == ACTION_CANCEL) {
            val modelKey = intent.getStringExtra(EXTRA_MODEL_KEY)
            val variant = intent.getStringExtra(EXTRA_CANCEL_VARIANT)
            val key = modelKey?.let { jobKey(it, variant) }
            val nid = key?.let { notificationIdForKey(it) } ?: NOTIFICATION_ID_BASE
            promoteToForeground(nid, createNotification(
                getString(R.string.notification_cancelling),
                title = key?.let { displayNames[it] } ?: getString(R.string.app_name),
                notificationId = nid,
                indeterminate = true
            ))
            handleCancel(intent)
            return START_NOT_STICKY
        }

        if (intent == null) {
            Log.w(TAG, "Null intent, stopping")
            stopSelf(lastStartId)
            return START_NOT_STICKY
        }

        val modelKey = intent.getStringExtra(EXTRA_MODEL_KEY) ?: run {
            Log.w(TAG, "No model_key extra, stopping")
            stopSelf(lastStartId)
            return START_NOT_STICKY
        }
        val variant = intent.getStringExtra(EXTRA_VARIANT)
        val key = jobKey(modelKey, variant)
        val displayName = resolveDisplayName(modelKey, variant)
        displayNames[key] = displayName
        val nid = notificationIdForKey(key)

        promoteToForeground(nid, createNotification(
            getString(R.string.download_status_connecting),
            title = displayName,
            notificationId = nid,
            indeterminate = true,
            cancelModelKey = modelKey,
            cancelVariant = variant
        ))

        val revisionUpdateIntent = intent.getBooleanExtra(EXTRA_REVISION_UPDATE, false)

        // TASK-1365: the update payload parses, and a malformed one fails
        // loud, BEFORE any lane refusal and BEFORE the restart cancel
        // below, so a malformed delivery never touches a live job (the
        // old order cancelled the key's holder first and discovered the
        // unusable payload after: the running update died to an intent
        // that then launched nothing).
        val update = if (revisionUpdateIntent) {
            val files = intent.getStringArrayListExtra(EXTRA_UPDATE_FILES).orEmpty()
            val shas = intent.getStringArrayListExtra(EXTRA_UPDATE_SHAS).orEmpty()
            val sizes = intent.getLongArrayExtra(EXTRA_UPDATE_SIZES)
            if (files.size == shas.size && files.isNotEmpty()) {
                RevisionUpdateExtras(
                    drifted = files.indices.associate { files[it] to shas[it] },
                    remoteSizes = files.indices.associate {
                        files[it] to sizes?.getOrNull(it)?.takeIf { sz -> sz >= 0 } })
            } else {
                // A malformed update payload must FAIL LOUD, never degrade
                // to the fresh download lane: that lane writes in place
                // into the live dir, the exact shape this flow forbids.
                null
            }
        } else null
        if (revisionUpdateIntent && update == null) {
            // TASK-1365 round 2 (TASK-1374): on a key held by a LIVE
            // transfer of EITHER lane the failure goes quiet: one Log.w
            // line naming the malformed payload and the held key, and
            // nothing else. No progressState emission: an Error flagged
            // isRevisionUpdate routes into handleRevisionUpdateProgress'
            // failure arm, which would strip the RUNNING transfer's
            // acceptance records and flip its notice; the holder's lane is
            // irrelevant because the flag rides the PAYLOAD, so even a
            // fresh-held key would take the update arms. No ERROR
            // notification either (that is what the loud arm below posts);
            // the connecting-form promotion above has already touched the
            // shade with the same KNOWN WINDOW the sibling refusals carry.
            // No cancel, no stop. On a FREE key the failure stays loud
            // below, exactly as before the task.
            if (activeJobs.containsKey(key)) {
                Log.w(TAG, "Malformed revision-update extras for $key: a transfer is in flight, refusing silently")
                return START_NOT_STICKY
            }
            _progressState.tryEmit(ExtractionProgress(
                modelKey, variant,
                DownloadState.Error("malformed revision-update extras; refusing to run"),
                isRevisionUpdate = true))
            updateNotificationFromState(key, DownloadState.Error(
                "malformed revision-update extras; refusing to run"))
            // The idle rule of the job finally, applied to this arm: with
            // nothing else running the loud failure stops the service.
            if (activeJobs.isEmpty()) stopSelf(lastStartId)
            return START_NOT_STICKY
        }

        // TASK-1359: a fresh-download intent whose key is held by a
        // REVISION-UPDATE job is refused here, at the service, where every
        // dispatch site converges (the ViewModel's own refusal only covers
        // the UI tap; the debug SPI and any future non-ViewModel site
        // reach this one). Cancelling the update job to restart the plain
        // download would hand the live dir's bytes to SherpaOnnxModelDownloader
        // while the runner rollback and startup recovery still own them
        // (the TASK-1222 corruption class). The refusal touches nothing:
        // the update job keeps running under its own claim, and the
        // foreground promotion above already satisfied the
        // foreground-service contract for this delivery (the ids are keyed
        // alike). KNOWN WINDOW: the connecting-form promotion above already
        // overwrote the update's live notification shade, and it heals only
        // at the update's NEXT state emission; the runner's verify/swap
        // phases are emission-sparse, so the shade may read "connecting"
        // for a while, and its cancel action targets the update lane (the
        // shared keyed id has one cancel surface).
        // The extra, not the parsed payload, is the lane discriminator
        // here: a false extra is the fresh lane exactly, and every
        // true-extra delivery still standing carries a payload the parse
        // above already validated.
        if (!revisionUpdateIntent && revisionUpdateHoldsKey(key)) {
            Log.w(TAG, "Refusing fresh download of $key: a revision update is in flight")
            _progressState.tryEmit(ExtractionProgress(
                modelKey, variant,
                // The localized twin of the delete guard's transfer-active
                // refusal (this one reaches the fresh-lane error surface:
                // snackbar plus the variant row's red line).
                DownloadState.Error(getString(R.string.model_clear_transfer_active)),
                isRevisionUpdate = false))
            return START_NOT_STICKY
        }

        // TASK-1365: an update dispatch whose key is held by a RUNNING
        // update job refuses the same way, but silently. The restart
        // cancel below used to fire unconditionally, so a second update
        // delivery on a held key (system redelivery, a scripted am
        // dispatch, any future non-ViewModel site) killed the live swap
        // mid-flight; that is the same TASK-1222 corruption class the
        // refusal above closes for the fresh lane. REFUSE, not restart:
        // the running update is healthy, so there is nothing to replace,
        // and a replacement would race the staging twins under the same
        // key. The refusal is a LOG LINE on purpose: no progressState
        // emission exists that a terminal arm leaves unconsumed (an Error
        // flagged isRevisionUpdate routes into handleRevisionUpdateProgress'
        // failure arm, which strips the RUNNING update's acceptance
        // records; the fresh-lane refusal above emits because the
        // fresh-lane Error arm is its designed surface). The foreground
        // promotion above already satisfied the contract for this
        // delivery, with the same KNOWN WINDOW on the shade.
        if (revisionUpdateIntent && revisionUpdateHoldsKey(key)) {
            Log.w(TAG, "Refusing revision update of $key: one is already in flight")
            return START_NOT_STICKY
        }

        // Only restart if the exact same download is already running
        // (TASK-1365 narrowed the arrivals here to the lanes whose
        // restart is deliberate: fresh-over-fresh and update-over-fresh;
        // both update-held lanes refused above).
        activeJobs[key]?.job?.cancel()

        // The claim lifecycle is owned by ONE release site, the job's own
        // finally, which removes by IDENTITY (TASK-1352 review gate): a
        // restarted job's unwind must never strip its replacement's claim
        // (the deliberate double-dispatch restart semantics cancel job A
        // and launch job B under the same key), and a job that finished
        // before this put landed must not be resurrected as a permanent
        // wedge; hence the isCompleted recheck right after the put.
        val job = serviceScope.launch {
            executeDownload(modelKey, variant, update)
        }
        val transfer = ActiveTransfer(job, isRevisionUpdate = update != null)
        activeJobs[key] = transfer
        if (job.isCompleted) activeJobs.remove(key, transfer)

        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        activeJobs.keys.toList().forEach { key ->
            activeJobs[key]?.job?.cancel()
            activeJobs.remove(key)
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.cancelAll()
        displayNames.clear()
        serviceScope.cancel()
        Log.i(TAG, "Service destroyed")
    }

    private suspend fun executeDownload(
        modelKey: String,
        variant: String?,
        revisionUpdate: RevisionUpdateExtras? = null,
    ) {
        val key = jobKey(modelKey, variant)
        val nid = notificationIdForKey(key)
        // TASK-1352: the ONE flag construction of this job. The routing
        // discriminator is the payload and nothing else, so the lane rides
        // the lambda and no emission site can forget it (the catch arms
        // included: an update job's job-level failure must still reach the
        // update arms in a ViewModel that never saw the tap: an unflagged
        // emission misroutes to the fresh-download arms and would rewrite
        // the saved path; the per-instance latch used to paper over this
        // gap in the tapping ViewModel only).
        val emit: (DownloadState) -> Unit = { state ->
            _progressState.tryEmit(ExtractionProgress(
                modelKey, variant, state,
                isRevisionUpdate = revisionUpdate != null))
            updateNotificationFromState(key, state)
        }
        try {
            if (revisionUpdate != null) {
                executeRevisionUpdate(modelKey, variant, revisionUpdate, emit)
            } else if (BundledCatalog.byId(modelKey) != null) {
                SherpaModelDownloader.of(modelKey).downloadModel(
                    context = applicationContext,
                    variantName = variant,
                    onProgress = {},
                    onStateChange = emit,
                    tokenManager = huggingFaceTokenManager
                )
                // TASK-994.1: a fresh download carries no supplements (the
                // downloader fetches variant.files only); deliver them now
                // so biasing can arm in THIS session, not the next start.
                // Dictionary-gated and mutex-guarded inside the pass.
                applicationScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { biasingVocabSupplement.run(applicationContext) }
                }
            } else {
                emit(DownloadState.Error("Unknown model key: $modelKey"))
            }
        } catch (e: CancellationException) {
            Log.i(TAG, "Download cancelled: $key")
            emit(DownloadState.Cancelled("User cancelled"))
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error during download: $key", e)
            emit(DownloadState.Error(e.message ?: "Unknown error", e))
        } finally {
            // TASK-1352 review gate: release by IDENTITY. A restarted job
            // may own the key by the time this unwind runs; stripping by
            // key would blind the in-flight owner signal for a live
            // transfer (the double-dispatch restart path makes this the
            // common case, not a corner). The map value is the holder,
            // not the Job, so the identity compare rides computeIfPresent
            // (mapping to null removes); it stays atomic exactly like the
            // old two-arg remove did. Do not rewrite as get-then-remove.
            val self = kotlin.coroutines.coroutineContext[Job]
            activeJobs.computeIfPresent(key) { _, held ->
                if (held.job === self) null else held
            }
            cancellingKeys.remove(key)
            displayNames.remove(key)
            if (activeJobs.isEmpty()) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                getSystemService(NotificationManager::class.java).cancelAll()
                // TASK-1032 A: conditional stop; a delivery that landed
                // while this job finished owns the service now.
                stopSelf(lastStartId)
            }
        }
    }

    /** Cancels a single job by key, tracking it in [cancellingKeys] to suppress notifications.
     *  TASK-1352 review gate: the map entry is NOT removed here; the job's
     *  own finally owns every release (by identity), so the in-flight
     *  owner signal stays true for the whole unwind (a ViewModel rebuilt
     *  during a cancellation keeps its delete guard until the Cancelled
     *  emission lands, instead of riding nothing) and the finally's
     *  removal stays the only writer besides the launch claim and the
     *  destroy/bulk paths. */
    private fun cancelJobByKey(key: String) {
        cancellingKeys.add(key)
        activeJobs[key]?.job?.cancel()
        val nm = getSystemService(NotificationManager::class.java)
        nm.cancel(notificationIdForKey(key))
        displayNames.remove(key)
        // Note: cancellingKeys is NOT removed here — it stays active until the
        // coroutine's finally block runs, preventing stale state updates (e.g.
        // "Retrying") from being posted after cancellation.
    }

    /** Cancels the underlying downloader for a given model key and optional variant. */
    private fun cancelDownloaderFor(modelKey: String, variant: String? = null) {
        if (BundledCatalog.byId(modelKey) != null) {
            SherpaModelDownloader.of(modelKey).cancel(variant)
        }
        // Unknown/external keys: no service-driven downloader.
    }

    private fun handleCancel(intent: Intent) {
        val cancelVariant = intent.getStringExtra(EXTRA_CANCEL_VARIANT)
        val cancelModelKey = intent.getStringExtra(EXTRA_MODEL_KEY)

        if (cancelVariant != null && cancelModelKey != null) {
            val key = jobKey(cancelModelKey, cancelVariant)
            Log.i(TAG, "Cancel requested for: $key")
            cancelJobByKey(key)
            cancelDownloaderFor(cancelModelKey, cancelVariant)
        } else if (cancelModelKey != null) {
            Log.i(TAG, "Cancel all for model key: $cancelModelKey")
            val prefix = "$cancelModelKey:"
            activeJobs.keys.filter { it.startsWith(prefix) }.toList().forEach { cancelJobByKey(it) }
            cancelDownloaderFor(cancelModelKey)
        } else {
            Log.i(TAG, "Cancel all requested")
            cancellingKeys.addAll(activeJobs.keys)
            activeJobs.keys.toList().forEach { cancelJobByKey(it) }
            activeJobs.clear()
            // Don't clear cancellingKeys — each coroutine's finally block removes its key,
            // preventing stale notification updates during cancellation.
            (BuiltInBackendIds.ALL + LlmTranscriptionBackend.BACKEND_ID).forEach { cancelDownloaderFor(it) }
        }

        if (activeJobs.isEmpty()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            // TASK-1032 A: conditional stop, same as the finally's.
            stopSelf(lastStartId)
        }
    }

    private fun createNotificationChannel() {
        AppNotificationChannel.EXTRACTION.create(this)
    }

    /** TASK-1051: every promotion re-asserts the channel (idempotent), so a
     *  live-service re-delivery cannot land on a mid-lifetime-deleted
     *  channel (the async Bad-notification kill; see InferenceService's
     *  promoteToForeground for the full rationale, 8bd22a30 discipline). */
    private fun promoteToForeground(nid: Int, notification: Notification) {
        createNotificationChannel()
        foregroundStart(nid, notification)
    }

    /**
     * Test seam (the WipedImportRepairService.foregroundStart precedent):
     * production always calls the real startForeground; tests substitute a
     * recorder to observe the promotion (and the channel state at its
     * exact moment) or a throwing form to drive the rejection arm.
     */
    internal var foregroundStart: (Int, Notification) -> Unit = { nid, n ->
        startForeground(nid, n)
    }

    private fun createNotification(
        contentText: String,
        title: String,
        notificationId: Int,
        progress: Int = 0,
        maxProgress: Int = 0,
        indeterminate: Boolean = false,
        ongoing: Boolean = true,
        subText: String? = null,
        cancelModelKey: String? = null,
        cancelVariant: String? = null,
    ): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(ongoing)
            .setSilent(true)
            .setProgress(maxProgress, progress, indeterminate)
            .apply { subText?.let { setSubText(it) } }

        // TASK-385: per-key cancel on EVERY ongoing notification. The old
        // single-download-only guard left multi-download users with no way to
        // cancel anything from the shade; the intent already carries the key
        // via EXTRA_MODEL_KEY/EXTRA_CANCEL_VARIANT (same extras onStartCommand
        // reads), so each notification cancels exactly its own job.
        if (ongoing) {
            val cancelIntent = Intent(this, ExtractionService::class.java).apply {
                action = ACTION_CANCEL
                putExtra(EXTRA_MODEL_KEY, cancelModelKey)
                putExtra(EXTRA_CANCEL_VARIANT, cancelVariant)
            }
            val cancelPendingIntent = android.app.PendingIntent.getService(
                this,
                notificationId,
                cancelIntent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.action_cancel),
                cancelPendingIntent
            )
        }

        return builder.build()
    }

    private fun updateNotificationFromState(key: String, state: DownloadState) {
        // Don't update notification for a download that is being cancelled
        if (key in cancellingKeys) return

        val notificationManager = getSystemService(NotificationManager::class.java)
        val nid = notificationIdForKey(key)
        val title = displayNames[key] ?: ""
        // TASK-385: split the composite "model:variant" key back into the pair
        // the per-notification cancel action needs.
        val keyParts = key.split(':', limit = 2)
        val cancelModelKey = keyParts[0]
        val cancelVariant = keyParts.getOrNull(1)?.takeIf { it.isNotEmpty() }

        when (state) {
            is DownloadState.Connecting -> {
                notificationManager.notify(nid,
                    createNotification(getString(R.string.download_status_connecting), title, nid, indeterminate = true, cancelModelKey = cancelModelKey, cancelVariant = cancelVariant))
            }
            is DownloadState.CheckingAccess -> {
                notificationManager.notify(nid,
                    createNotification(getString(R.string.download_status_checking_access), title, nid, indeterminate = true, cancelModelKey = cancelModelKey, cancelVariant = cancelVariant))
            }
            is DownloadState.Downloading -> {
                val percent = state.progressPercent.toInt()
                val text = getString(R.string.notification_downloading_progress, percent)
                notificationManager.notify(nid,
                    createNotification(text, title, nid, progress = percent, maxProgress = 100, cancelModelKey = cancelModelKey, cancelVariant = cancelVariant))
            }
            is DownloadState.Retrying -> {
                val text = getString(R.string.download_status_retrying, state.attempt, state.maxRetries)
                notificationManager.notify(nid,
                    createNotification(text, title, nid, indeterminate = true, cancelModelKey = cancelModelKey, cancelVariant = cancelVariant))
            }
            is DownloadState.Extracting -> {
                val text = if (state.totalFiles > 0) {
                    getString(R.string.notification_extracting_progress, state.fileIndex, state.totalFiles)
                } else {
                    getString(R.string.download_status_extracting_files)
                }
                val maxProgress = if (state.totalFiles > 0) state.totalFiles else 0
                val progress = if (state.totalFiles > 0) state.fileIndex else 0
                notificationManager.notify(nid,
                    createNotification(text, title, nid, progress = progress, maxProgress = maxProgress,
                        indeterminate = state.totalFiles <= 0,
                        subText = getString(R.string.notification_extracting_hint),
                        cancelModelKey = cancelModelKey, cancelVariant = cancelVariant))
            }
            is DownloadState.Complete -> {
                notificationManager.notify(nid,
                    createNotification(getString(R.string.notification_download_complete), title, nid,
                        progress = 100, maxProgress = 100, ongoing = false,
                        cancelModelKey = cancelModelKey, cancelVariant = cancelVariant))
            }
            is DownloadState.Error -> {
                notificationManager.notify(nid,
                    createNotification("Error: ${state.message}", title, nid, ongoing = false, cancelModelKey = cancelModelKey, cancelVariant = cancelVariant))
            }
            is DownloadState.Cancelled -> {
                notificationManager.cancel(nid)
            }
            else -> {}
        }
    }

    /**
     * TASK-1226 slice 3: the revision-update arm. Derives the branch urls
     * from the catalog (the probe's own grammar: the file's own url when
     * the entry declares one, else the variant source's resolve url,
     * rewritten to the BRANCH form by [RevisionProbe.branchUrl] - never a
     * frozen resolve/<sha> pin), resolves the size fallback for files whose
     * remote size the probe did not report, and runs the staging-swap
     * runner with the job's cancelled state as the cooperative cancel flag.
     * Notifications reuse the existing texts and the existing banded ids.
     * The [emit] pair rides in from [executeDownload] (TASK-1352: one flag
     * construction per job; the F7 shape's tryEmit+notification pair is
     * the same one the download lane uses).
     */
    private suspend fun executeRevisionUpdate(
        modelKey: String,
        variant: String?,
        update: RevisionUpdateExtras,
        emit: (DownloadState) -> Unit,
    ) {
        val entry = BundledCatalog.byId(modelKey)
        val catalogVariant = entry?.variant(variant)
        if (catalogVariant == null) {
            emit(DownloadState.Error("Unknown model key: $modelKey"))
            return
        }
        val storageDir = File(applicationContext.filesDir, entry.storageDir ?: entry.id)
        // The ONE shared derivation (RevisionProbe.branchUrlFor): the
        // download fetches exactly what the probe offered.
        val urls = buildMap {
            for (name in update.drifted.keys) {
                val file = catalogVariant.files.firstOrNull { it.name == name } ?: continue
                val branch = RevisionProbe.branchUrlFor(catalogVariant, file)
                if (branch != null) put(name, branch)
            }
        }
        val missing = update.drifted.keys - urls.keys
        if (missing.isNotEmpty()) {
            removeAcceptanceRows(catalogVariant.dirName, update.drifted)
            emit(DownloadState.Error("no branch url for the drifted file(s): ${missing.joinToString()}"))
            return
        }
        // Unknown remote sizes fall back to the file's pinned size first;
        // files with neither share the WHOLE variant estimate ONCE (the
        // sum's ceiling, never multiplied per unknown file: two size-less
        // drifted files must not double a 3GB pre-flight on a 4GB-free
        // device). An over-estimate stays the safe direction for the
        // pre-flight; a failure is safe anyway, an under-estimate is not.
        val variantFallbackBytes = catalogVariant.estimatedSizeMB * 1024L * 1024L
        val known = update.drifted.keys.associateWith { name ->
            update.remoteSizes[name]
                ?: catalogVariant.files.firstOrNull { it.name == name }?.size
        }
        val unknown = update.drifted.keys.filter { known[it] == null }
        val sizes = if (unknown.isEmpty()) {
            known.mapValues { it.value!! }
        } else {
            // Ceiling arithmetic: the fallback tops the pre-flight up to
            // the whole-variant figure, spread over the unknown files.
            val knownSum = known.values.filterNotNull().sum()
            val perUnknown = ((variantFallbackBytes - knownSum).coerceAtLeast(0L)) / unknown.size
            known.mapValues { it.value ?: perUnknown }
        }
        // The cooperative cancel flag: the service's cancel path cancels
        // THIS job, and the runner's blocking steps poll it.
        val job = kotlin.coroutines.coroutineContext[Job]
        val runner = RevisionUpdateRunner(
            liveDir = File(storageDir, catalogVariant.dirName),
            drifted = update.drifted,
            branchUrls = urls,
            driftedSizes = sizes,
            requiredFiles = catalogVariant.files.map { it.name }.toSet(),
        )
        val result = runner.run(
            onStateChange = emit,
            isCancelled = { job?.isCancelled == true },
        )
        // P3 at the failure site: the service outlives any ViewModel, so
        // the tap's acceptance rows are removed HERE on failure or cancel
        // too (a user leaving the Models tab mid-update leaves no collector
        // for the terminal emission; stale rows would both hide the
        // re-offer from the probe baseline and linger in the load gate's
        // accepted set). Idempotent with the ViewModel-side removal.
        result.onFailure {
            removeAcceptanceRows(catalogVariant.dirName, update.drifted)
        }
        // The runner reports its own Downloading/Error/Cancelled states;
        // SUCCESS is this arm's to announce (the completion emission the
        // ViewModel's update arm clears the notice on, the same shape the
        // fresh lane's downloader emits).
        result.onSuccess { dir -> emit(DownloadState.Complete(dir)) }
    }

    /** P3's service-side arm: removes exactly this update's acceptance rows. */
    private fun removeAcceptanceRows(dirName: String, drifted: Map<String, String>) {
        runCatching {
            RevisionAcceptanceStore.init(applicationContext.filesDir)
            drifted.forEach { (name, sha) -> RevisionAcceptanceStore.remove(dirName, name, sha) }
        }
    }

    /** The parsed update extras of one dispatch (see [EXTRA_REVISION_UPDATE]). */
    internal data class RevisionUpdateExtras(
        val drifted: Map<String, String>,
        val remoteSizes: Map<String, Long?>,
    )

    // ---- Variant helpers ----


}