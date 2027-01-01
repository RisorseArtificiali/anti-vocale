package com.antivocale.app.service

import android.app.Notification
import android.app.NotificationManager
import com.antivocale.app.util.AppNotificationChannel
import com.antivocale.app.util.TranscriptSignature
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.antivocale.app.R
import com.antivocale.app.MainActivity
import com.antivocale.app.data.PerAppPreferencesManager
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.ShareShortcutManager
import com.antivocale.app.data.TranscriptionCalibrator
import com.antivocale.app.data.local.LogDao
import com.antivocale.app.data.local.readEngineFallbackStamp
import com.antivocale.app.data.local.readSiblingStamp
import com.antivocale.app.receiver.TaskerRequestReceiver
import com.antivocale.app.ui.ReadingMode
import com.antivocale.app.transcription.DualRefinementPolicy
import com.antivocale.app.transcription.RequestOverrides
import com.antivocale.app.transcription.TimedSegment
import com.antivocale.app.transcription.TranscriptionBackendManager
import com.antivocale.app.transcription.TranscriptionOrchestrator
import com.antivocale.app.util.CrashReporter
import com.antivocale.app.util.ProgressThrottler
import com.antivocale.app.util.SubtitleFormatter
import com.antivocale.app.util.MarkdownExport
import com.antivocale.app.util.TranscriptFileSaver
import com.antivocale.app.util.ExportFileNamer
import com.antivocale.app.util.formatProcessingTime
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject

/**
 * Foreground service for handling inference requests.
 *
 * Delegates all business logic to [TranscriptionOrchestrator] and handles
 * only Android lifecycle concerns: notifications, broadcasts, clipboard,
 * and foreground service management.
 */
@AndroidEntryPoint
class InferenceService : Service(), TranscriptionListener {

    @Inject lateinit var preferencesManager: PreferencesManager
    @Inject lateinit var perAppPreferencesManager: PerAppPreferencesManager
    @Inject lateinit var orchestrator: TranscriptionOrchestrator
    @Inject lateinit var backendManager: TranscriptionBackendManager
    @Inject lateinit var logDao: LogDao
    @Inject lateinit var shareShortcutManager: ShareShortcutManager

    companion object {
        /** TASK-1074 review round 2: the wall the user-cancel settle waits
         * for the cancelled run's native exit before settling. Generous
         * against the measured window-exit latencies (99-179s worst window
         * pre-1072; the in-window checks cut the common case to seconds). */
        private const val SETTLE_JOIN_BOUND_MS = 180_000L

        const val TAG = "InferenceService"
        val CHANNEL_ID = AppNotificationChannel.INFERENCE.id
        val RESULT_CHANNEL_ID = AppNotificationChannel.TRANSCRIPTION_RESULT.id
        const val NOTIFICATION_ID = 1001

        private const val RC_LAUNCH_DEFAULT = 0
        private const val RC_LAUNCH_MODEL_TAB = 1
        private const val RC_LAUNCH_SETTINGS_ROW = 2
        private const val RC_NAV_PREV = 10
        private const val RC_NAV_NEXT = 11
        private const val RC_PAUSE_TASK = 12

        /** TASK-1203: the progressive interim's per-task Cancel. A FIXED
         * code is correct, not a band: the drain runs one task at a time,
         * so at most one progressive interim is ever live, and
         * FLAG_UPDATE_CURRENT re-points the cached intent at each task's
         * run. The result notification carries no Cancel, so no other
         * notification shares this code on this component. */
        private const val RC_CANCEL_TASK_PROGRESSIVE = 13

        // TaskId-hash request codes live above the small-constant band: a raw
        // hash can land on a constant's value, and PendingIntent matching
        // ignores extras, so a collision silently overwrites the other intent
        // (the slot-band comment in InferenceEnqueue documents the same class).

        const val EXTRA_SOURCE = "source"

        /**
         * TASK-1010: the dictionary-change re-arm gate. The supplement pass
         * and the collector may unload the active backend to re-arm biasing;
         * unloading under a request that is still PREPROCESSING kills it (the
         * TASK-1008 class: the 789 drain safety brackets decodes, not the
         * audio-prep that precedes them). The service owns the truth about
         * in-flight work, so re-arm requests land here as a pending flag
         * while a service instance is alive, and the drain checkpoints
         * perform the unload only once the batch is idle. A flag left set by
         * a dying service is moot: the next construction reads the vocab
         * file from disk anyway.
         */
        @Volatile
        var alive: Boolean = false
            internal set

        private val pendingRearm = java.util.concurrent.atomic.AtomicBoolean(false)

        /** TASK-1335: the live instance pointer the deferred orphan sweep's
         *  exemption (c) reads. Same truth-owner shape as [alive] and the
         *  re-arm pair: the service owns the facts about its own work. */
        @Volatile
        private var liveInstance: InferenceService? = null

        /**
         * TASK-1335: the source paths of every request the service could
         * still consume, queued or mid-drain. requesterByTask retains each
         * request from enqueue until the success-or-error forget; a cancel
         * deliberately never forgets, so its entry lingers to service
         * teardown, one more way this set errs toward keeping (the sweep's
         * exemption direction; the 24h sweep remains the net for anything
         * kept too long). The map's weakly consistent iteration is a
         * snapshot: a request enqueued in the millisecond window between
         * this read and the sweep's delete loop can be missed, the same
         * snapshot-window shape the 24h sweep already carries against
         * sessions.
         */
        fun inFlightSourcePaths(): Set<String> =
            liveInstance?.requesterByTask?.values?.mapNotNull { it.filePath }?.toSet()
                ?: emptySet()

        /**
         * TASK-1335 follow-up: the ONE remember decision for a same-id
         * arrival, pure so the tests pin both stories without driving the
         * live service. The discriminator is whether the id is STILL
         * queued or mid-drain: a same-id arrival the duplicate guard will
         * reject must keep the live entry (the rejected twin never
         * consumes anything, and the live entry's path, source and
         * requester package are what the run consumes and the reply
         * routes by), while an id whose previous arrival was cancelled
         * (a cancel removes the id from the in-flight set but never
         * forgets the entry) must REPLACE the stale entry, whose old
         * staged path would blind the orphan sweep's exemption (c) to
         * the new run's file and whose old source and package would
         * misroute the new run's reply. Residual snapshot window, the same
         * class the file documents twice: a drain path removes the id from
         * the in-flight set before its terminal read and forget, so a
         * same-id arrival inside that window replaces the entry and the
         * still-draining old run's reply reads the new pin and source.
         * The ONE-claim has one sanctioned exception: the resume
         * hydration's direct overwrite (it must carry the HYDRATED source,
         * the TASK-274(f) shape) replaces even in flight, on purpose.
         */
        internal fun rememberedRequest(
            existing: PendingRequest?,
            request: PendingRequest,
            idInFlight: Boolean,
        ): PendingRequest = if (existing != null && idInFlight) existing else request

        /** Defer a backend re-arm unload to the next idle drain (TASK-1010). */
        fun requestRearm() {
            pendingRearm.set(true)
        }

        /** True when a re-arm was pending; the caller performs the unload under its own idle check. */
        fun takePendingRearm(): Boolean = pendingRearm.getAndSet(false)

        /** TASK-889: the cold-start catch-up sweep's flag (the per-note
         *  SUCCESS notification is suppressed; the digest replaces it). */
        const val EXTRA_CATCHUP = "catchup"
        const val EXTRA_SOURCE_PACKAGE = "source_package"
        /** TASK-736: the matched voice-note sender (share flow only). */
        const val EXTRA_SENDER_NAME = "sender_name"
        /** TASK-842: the intake content hash, from the interactive guard's
         *  share flow; rides the row so FUTURE intakes can match it. */
        const val EXTRA_CONTENT_HASH = "content_hash"
        /** TASK-1040: the original-message moment (see LogEntity's twin). */
        const val EXTRA_ORIGIN_TIMESTAMP_MS = "origin_timestamp_ms"
        /** TASK-1316: the moment knows the day alone (see LogEntity's twin). */
        const val EXTRA_ORIGIN_DAY_ONLY = "origin_day_only"

        /**
         * TASK-1037 (GH #190) phase 3: the resume marker. With it set the
         * intent carries only a task id ([TaskerRequestReceiver.EXTRA_TASK_ID]);
         * the drain hydrates every other field from the transcription-session
         * row and validates its frozen identity BEFORE any work starts.
         */
        const val EXTRA_RESUME_SESSION = "resume_session"
        const val SOURCE_SHARE = "share"

        /** TASK-500: the History browse FAB; not a share request. */
        const val SOURCE_BROWSE = "browse"

        /** TASK-741: the scheduled folder watch worker; not a share request. */
        const val SOURCE_FOLDER_WATCH = "folder_watch"

        /** The History re-run arm (chip and notification actions). */
        const val SOURCE_RETRANSCRIBE = "retranscribe"

        /** The on-device model benchmark screen. */
        const val SOURCE_BENCHMARK = "benchmark"

        /** TASK-271: the detected voice-note offer's Transcribe action; not a share request. */
        const val SOURCE_VOICE_NOTE = "voice_note"

        /**
         * Which completed requests post the result notification: shares
         * (TASK-688's design) and automatic voice notes. A voice note is
         * transcribed with zero taps, so without the notification the
         * result is only discoverable by opening History; the README and
         * FAQ promise it, and the automatic route is the one origin where
         * the user is not already looking at the app. Everything else
         * share-gated (auto-copy, partial saves, the filter seed) stays
         * share-only.
         *
         * TASK-889: a catch-up-sweep note suppresses its per-note SUCCESS
         * post (the burst's digest replaces N posts on a 3-slot shade);
         * the History row and the auto-save still happen, and a save
         * failure still surfaces through the !postsResult notice.
         */
        internal fun postsResultNotification(
            isShareRequest: Boolean,
            source: String?,
            catchup: Boolean = false,
        ): Boolean = (isShareRequest || source == null || source == SOURCE_VOICE_NOTE) && !catchup
            // TASK-1109 (pikatchu2k3 c2236bf0, scoped): a null source is the
            // Tasker/broadcast origin (the one shape with a reply listener),
            // which was silent on success; it now gets the result
            // notification too. Auto-copy stays share-only and the auto-save
            // keeps its own TASK-820 gate, so nothing else moves.

        /** Sources that never get a Tasker-style reply broadcast: every
         *  in-app origin has no legitimate listener, so the reply would be
         *  a world-visible broadcast carrying the full transcript (the
         *  TASK-274(f) exfiltration argument, which holds for all of them).
         *  Tasker requests carry NO source (null), which is why null still
         *  replies: that is the one origin with a listener. */
        private val NON_REPLY_SOURCES = setOf(
            SOURCE_SHARE, SOURCE_BROWSE, SOURCE_FOLDER_WATCH,
            SOURCE_RETRANSCRIBE, SOURCE_BENCHMARK, SOURCE_VOICE_NOTE,
        )

        const val EXTRA_SHARED_URI = "shared_uri"
        const val EXTRA_MIME_TYPE = "mime_type"
        const val EXTRA_BACKEND_OVERRIDE = "backend_override"
        /** TASK-1084: the retranscribe speaker-count hint (0 = auto). */
        const val EXTRA_SPEAKER_COUNT_HINT = "speaker_count_hint"
        /** TASK-1060.6: force the speaker-labeling pass for THIS one request
         *  (the History row's identify-speakers action); absent/false reads
         *  the speakerLabelsEnabled preference as always. */
        const val EXTRA_SPEAKER_LABELS = "speaker_labels"

        /**
         * TASK-546 AC3: transient per-request language override (the chip's
         * re-run arm). Speaks the preference vocabulary ("auto" or a concrete
         * code); never persists, unlike a Settings pin.
         */
        const val EXTRA_LANGUAGE_OVERRIDE = "language_override"
        /** TASK-274(f): the broadcast sender's package, pinned onto replies. */
        const val EXTRA_REQUESTER_PACKAGE = "requester_package"

        const val ACTION_CANCEL = "com.antivocale.app.CANCEL_TRANSCRIPTION"

        /** Per-task cancel (GH #52 follow-up): cancels one queued or in-flight request. */
        const val ACTION_CANCEL_TASK = "com.antivocale.app.CANCEL_TRANSCRIPTION_TASK"
        const val EXTRA_CANCEL_TASK_ID = "cancel_task_id"

        /**
         * TASK-1037 phase 4: per-task cooperative pause of a live session
         * stint. A control delivery in the ACTION_CANCEL_TASK family: it
         * carries no request identity, must never become a fallback
         * notification, and retires an idle revival. The extra is optional
         * (the notification's button sends none; the handler then pauses
         * whichever session stint is live).
         */
        const val ACTION_PAUSE_TASK = "com.antivocale.app.PAUSE_TRANSCRIPTION_TASK"
        const val EXTRA_PAUSE_TASK_ID = "pause_task_id"

        // Chunk navigation actions for the in-progress notification (TASK-242).
        // Target the service directly — navigation is stateful (mutates the live cursor the
        // producer also writes to), unlike the stateless copy/share actions in
        // NotificationActionReceiver. Mirrors how ACTION_CANCEL is wired.
        const val ACTION_NAV_PREV = "com.antivocale.app.NAV_CHUNK_PREV"
        const val ACTION_NAV_NEXT = "com.antivocale.app.NAV_CHUNK_NEXT"
        const val ACTION_NAV_LIVE = "com.antivocale.app.NAV_CHUNK_LIVE"

        /**
         * TASK-1030: the ONE delivery-kind predicate, for the failure arm's
         * preserve decision. It mirrors onStartCommand's control arms
         * exactly: anything that is not a control action falls through to
         * the request parse there, so here it is preservable. Keep it in
         * sync with those arms (the arms own the constants; this owns the
         * membership question).
         */
        fun isControlDelivery(intent: Intent): Boolean = intent.action in setOf(
            ACTION_CANCEL, ACTION_CANCEL_TASK, ACTION_PAUSE_TASK,
            ACTION_NAV_PREV, ACTION_NAV_NEXT, ACTION_NAV_LIVE,
        )

        private val _isTranscribing = MutableStateFlow(false)
        val isTranscribing: kotlinx.coroutines.flow.StateFlow<Boolean> = _isTranscribing.asStateFlow()

        /** Maintainer decision 2026-12-18: the PiP-eligible fact, distinct
         *  from [isTranscribing] (which keeps meaning "a model is busy"
         *  for the unload gate and friends). Only a run the LOCAL user
         *  started from a foreground gesture may take the screen when they
         *  leave the app; automation origins transcribe silently in the
         *  background and must never hijack the screen the user moved to
         *  (the WhatsApp-detection cadence keeps a voice-note run in
         *  flight almost continuously, so the old global flag popped the
         *  Transcribing window on nearly every app switch). */
        private val _pipEligibleTranscribing = MutableStateFlow(false)
        val pipEligibleTranscribing: kotlinx.coroutines.flow.StateFlow<Boolean> =
            _pipEligibleTranscribing.asStateFlow()

        /** The PiP gate's source truth table: the user-gesture origins
         *  only. null is the Tasker/broadcast shape, voice_note and
         *  folder_watch are automations, opentranscribe serves another
         *  app's user (their reading happens in their app). */
        private val PIP_ELIGIBLE_SOURCES = setOf(
            SOURCE_SHARE, SOURCE_BROWSE, SOURCE_RETRANSCRIBE, SOURCE_BENCHMARK,
        )

        internal fun mayPip(source: String?): Boolean = source in PIP_ELIGIBLE_SOURCES
    }

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob() + CrashReporter.handler)

    /**
     * In-flight result-notification jobs (onSuccess's auto-copy + save + notify
     * coroutine). processQueue() awaits these before tearing the service down;
     * see onSuccess for the race this closes.
     */
    private val pendingResultNotifications = java.util.Collections.synchronizedList(mutableListOf<Job>())
    private val requestQueue = ConcurrentLinkedQueue<PendingRequest>()
    private val inFlightTaskIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private var currentProcessingJob: Job? = null
    /** taskId currently being processed (null while idle); per-task cancel targets this. */
    @Volatile private var currentTaskId: String? = null
    /** TASK-1045: per-task Cancels that arrived while their target was
     *  neither current nor queued, i.e. inside the dispatch window (the
     *  request is already polled out of the queue, currentTaskId has not
     *  taken it yet; the resume hydration is the long stretch). TASK-1140:
     *  the DRAIN is the marker's only consumer, at three points around the
     *  dispatch (the pre-assignment check, the post-assignment re-consume,
     *  and the launch-bound gate); a marker recorded anywhere before the
     *  run launches drops it. The cancel arm never takes the marker back: a
     *  cancel-side settle racing the launch would join a null job while the
     *  live run's existence-gated terminal write later flips the Cancelled
     *  row back to SUCCESS. */
    // var: test injection only (the drain-race test swaps in a hooking set
    // through the reflection seam; production never reassigns it). The
    // MutableSet annotation is load-bearing: without it the declared type
    // collapses to the final KeySetView class and the injected hook rejects.
    private var pendingUserCancels: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** Child job running the current task's processRequest; per-task cancel target. */
    @Volatile private var currentTaskJob: Job? = null
    @Volatile private var transcriptionStartTime: Long = 0
    private val pendingCount = AtomicInteger(0)
    // The drain's single-entry gate (see processQueue): compareAndSet, never a
    // check-then-act on _isTranscribing, which a suspend read can interleave.
    private val drainEntered = AtomicBoolean(false)

    // GH #67 core mechanism (scoped extraction): held while a batch runs,
    // released when the queue drains; see the class KDoc for why a silent
    // track is what an OEM freezer respects.
    // var for the service-level tests (reflection injection, the same seam
    // the race tests use for preferencesManager/orchestrator).
    private var silentKeepalive = SilentAudioKeepalive(TAG)

    /**
     * The ONE 'no batch remains' predicate (review: the invariant had
     * four call sites and no owner). Both teardown paths (the drain's
     * post-join stop and the cancel path's) route through it, so a
     * batch enqueued during a join window keeps its service, its
     * notification, and its keepalive.
     */
    private fun batchIdle(): Boolean =
        requestQueue.isEmpty() && pendingCount.get() == 0 && !_isTranscribing.value
    private val resultNotificationFactory: ResultNotificationFactory by lazy { ResultNotificationFactory(this) }


    // ---- Chunk navigation state (TASK-242) ----
    // Null outside a multi-chunk progressive job; created on the first interim chunk result
    // and cleared when the next job starts. Single-chunk jobs never create one (nav is a no-op).
    @Volatile private var chunkNavState: ChunkNavState? = null

    /**
     * TASK-1203: the current task's progressive-reading context, resolved
     * ONCE per task in the drain coroutine (a suspend preference read; the
     * chunk callback below is synchronous and must not block on DataStore).
     * Null when the reading mode is NOTIFICATION or the request never
     * posts a result notification, the two shapes with no preview to grow.
     */
    @Volatile private var readingInterim: ReadingInterimContext? = null

    /**
     * TASK-1203: the result notification id the current task's progressive
     * preview posts on. The FIRST multi-chunk preview draws it from the
     * same allocator the result uses, so the completed result re-posts
     * that exact id and the system replaces the growing preview in place.
     * A single field, not a map: the drain serializes tasks, so at most
     * one preview is ever live (the same invariant the fixed cancel
     * request code leans on). Consumed by [onSuccess] (handed to
     * postResult); every path that ends a task without a result (error,
     * cancel, the per-task finally's belt) goes through
     * [cancelProgressiveReading].
     */
    @Volatile private var progressivePreviewId: Int? = null

    /** TASK-1203: the per-task facts the progressive preview needs. */
    private data class ReadingInterimContext(
        val taskId: String,
        val readingMode: ReadingMode,
        /** The conversation identity facts, derived exactly as onSuccess
         *  derives them so the interim and the result are one conversation. */
        val senderName: String?,
        val sourcePackage: String?,
        /** Built ONCE per task: the cancel action's intent is constant for
         *  the whole run, and a per-chunk rebuild was one binder round trip
         *  per chunk for nothing. */
        val cancelIntent: android.app.PendingIntent,
    )

    /** TASK-1203/736: the voice-note sender label, ONE derivation shared by
     *  the progressive preview and the result post so the two surfaces name
     *  the same person (a labeled note reads like the message it
     *  transcribes; every other origin has no label). */
    private fun PendingRequest.voiceNoteSender(): String? =
        senderName.takeIf { source == SOURCE_VOICE_NOTE }

    // Latest progress tick cached so renderChunkNavNotification() can refresh ETA/queue subtext
    // without wiping the user's pinned chunk view on a progress-bar update.
    @Volatile private var latestEtaText = ""
    @Volatile private var latestDurationSeconds = 0
    @Volatile private var latestQueuedCount = 0

    /**
     * The startId of the most recent delivery, consulted by every teardown
     * stopSelf. onStartCommand writes it as its FIRST statement, before its
     * promotion and before anything is enqueued. TASK-1032 A made the stops
     * conditional (the plain stopSelf() is UNCONDITIONAL in ActiveServices,
     * stopServiceTokenLocked with startId -1, so an IO teardown could bring
     * the service down while a startForegroundService delivery that
     * re-armed fgRequired was still in flight). TASK-1227 closed the window
     * that fix still left open: reading the field LIVE at stop time races
     * that first-statement write, so a delivery landing between a drain's
     * idle check and its stop made the drain stop the NEWEST delivery's
     * service with its own id while its fgRequired expectation was armed
     * (the ForegroundServiceDidNotStartInTimeException teardown shape, no
     * main-thread stall, no non-fatal alongside). Every stop now carries an
     * id captured BEFORE its idleness decision ([stopIfIdle]; the two
     * preserveFailedDelivery bail arms stop inline with their own
     * entry-captured bailStartId): the drain captures at tail entry, the
     * control arms at entry on the delivery thread, so a delivery landing
     * after any capture degrades our stop to one the system ignores
     * ([stopIfIdle] re-verifies the capture against the field and hands
     * teardown to the newer delivery's own drain).
     */
    @Volatile private var lastStartId = -1
    // Signature of the last rendered nav notification; when unchanged we skip the rebuild+notify
    // to avoid re-posting on every 200ms progress tick while the viewed chunk is stable.
    @Volatile private var lastNavSignature: String? = null
    // TASK-266: gate progress-bar notification posts to ~1/sec (the orchestrator ticks
    // every ~200ms), reusing the download ProgressThrottler. Only the smooth-progress
    // path consults it: terminal notifications (result/error/no-model) post on separate
    // ids, and chunk-nav rendering keeps its signature-based dedup. Swappable so tests
    // can inject a fake clock (same seam idea as orchestrator.throttleClock).
    internal var progressNotifyThrottler = ProgressThrottler()

    data class PendingRequest(
        val taskId: String,
        val requestType: String,
        val prompt: String,
        val filePath: String?,
        val startTime: Long = System.currentTimeMillis(),
        val source: String? = null,
        val sourcePackage: String? = null,
        /** TASK-736: the matched voice-note sender, written on the row at enqueue. */
        val senderName: String? = null,
        val backendOverride: String? = null,
        /** TASK-546 AC3: request-scoped language override, like [backendOverride]. */
        val languageOverride: String? = null,
        /** TASK-1084: the retranscribe speaker-count hint (0 = auto). */
        val speakerCountHint: Int = 0,
        /** TASK-1060.6: the identify-speakers action's one-request pass
         *  force; false (every other caller) reads the preference. */
        val speakerLabels: Boolean = false,
        val trackIndex: Int = -1,
        /** TASK-274(f): reply-sink pin (null = pre-34 sender, unpinned reply). */
        val requesterPackage: String? = null,
        /** TASK-842: the intake content hash, onto the row at enqueue. */
        val contentHash: String? = null,
        /** TASK-889: the cold-start sweep origin (suppresses the per-note
         *  SUCCESS result notification; the digest covers the burst). */
        val catchup: Boolean = false,
        /** TASK-1040: the ORIGINAL message moment (null when the source
         *  has none); onto the row at enqueue, into the auto-save filename
         *  at completion. TASK-1316: [originDayOnly] true means the day
         *  alone (the filename and the History detail render date-only). */
        val originTimestampMs: Long? = null,
        val originDayOnly: Boolean = false,
        /** TASK-1037: a session-resume request. The placeholder fields are
         *  meaningless; the drain hydrates them from the session row
         *  ([TranscriptionOrchestrator.prepareSessionResume]) before the
         *  run starts. No logQueued call happens for such a request (the
         *  row exists in PAUSED). */
        val resumeSession: Boolean = false,
        /** TASK-1409 B1-fix3 (review rule 6): the session's FROZEN tinyasr
         *  pack, hydrated from the plan; null for every other request. */
        val tinyasrPackDir: String? = null,
    )

    // ---- Android Lifecycle ----

    /**
     * TASK-978/1014: satisfy the system's fgRequired expectation with the
     * best-shape notification. The NAV shape wins when a chunk view is live
     * (F3: a single-chunk job's file/progress/ETA/chronometer survives the
     * promotion instead of degrading to the bare form), then the last
     * foreground notification, then the bare "Processing audio" form.
     *
     * The failure arm records through CrashReporter (TASK-1014): the review
     * round's warning that "a silent swallow would turn an OEM FGS
     * restriction into an unattributable ForegroundServiceDidNotStartInTime
     * kill" proved out in the field (1.16.1, two Samsung issue groups,
     * TASK-1014), where Log.w alone left the swallow undiscriminable from a
     * pre-delivery process stall. A REQUIRED delivery that throws here still
     * ends in that kill class ten seconds later; the report is what makes
     * the next event attributable.
     */
    private fun promoteToForeground(origin: String): Boolean =
        runCatching {
            // TASK-1051 class hardening (the canonical rationale; the other
            // promotion sites point here): the promotion channel was created
            // in onCreate, and a re-delivery to a LIVE service re-arms
            // fgRequired without re-running onCreate; if the channel is gone
            // by then (OEM cleanup, a failed post-side create), the promotion
            // lands on an unregistered id and the system kills the process
            // asynchronously ("Bad notification for startForeground", the
            // 1.17.1 WipedImportRepairService field events). The create is
            // idempotent. Scoped claim: this re-asserts the PROMOTION channel
            // only (TRANSCRIPTION_RESULT stays onCreate-only and is safe
            // because no promotion posts on it); a future promotion variant
            // on another channel must join this call (the 8bd22a30
            // discipline).
            createNotificationChannel()
            foregroundPromotion(
                deriveChunkNavView()?.let { assembleChunkNavNotification(it) }
                    ?: lastForegroundNotification
                    ?: createNotification(getString(R.string.processing_audio)))
        }.onFailure {
            Log.w(TAG, "startForeground promotion failed ($origin)", it)
            // The failure arm runs OUTSIDE the catch: reporting infra (the
            // playStore Firebase path during early process start) throwing
            // here must not convert a promotion failure into a service
            // crash from onCreate.
            runCatching { CrashReporter.report(it, "InferenceService.startForeground/$origin") }
        }.isSuccess

    /**
     * Test seam (the progressNotifyThrottler precedent): production always
     * calls the real [android.app.Service.startForeground]; tests substitute
     * a recorder (to observe the promotion's interleaving with the re-arm
     * drain) or a throwing form (to drive the failed-promotion arm).
     */
    internal var foregroundPromotion: (android.app.Notification) -> Unit = {
        startForeground(NOTIFICATION_ID, it)
    }

    override fun onCreate() {
        super.onCreate()
        alive = true
        liveInstance = this
        createNotificationChannel()
        createResultNotificationChannel()
        // TASK-1014: promote before the delivery. The onStartCommand
        // promotion covers every delivery that RUNS; it cannot cover the gap
        // between service construction and that delivery, where the 1.16.1
        // events landed. The promotion below upgrades the shape when a live
        // chunk-nav view exists.
        promoteToForeground("onCreate")
        CrashReporter.breadcrumb("$TAG onCreate")
        Log.i(TAG, "Service created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        CrashReporter.breadcrumb("$TAG onStartCommand id=$startId action=${intent?.action}")
        Log.i(TAG, "onStartCommand called, id=$startId action=${intent?.action}")

        // TASK-978: the promotion is the delivery's FIRST statement,
        // because every startForegroundService delivery re-arms the system's
        // fgRequired expectation and must be answered before ANY other work
        // or early return (the 1.16.0 crash:
        // LogsViewModel.continueBrowseIntake's re-entrant start; map
        // e0234b8f, deobfuscated). onCreate promotes too (TASK-1014), but a
        // re-delivery to a LIVE service re-arms without re-running onCreate,
        // so this call cannot be folded away. TASK-1030 restored the
        // absolute first position: TASK-1010 had parked the re-arm drain
        // ahead of it (the 1.17.0 recurrence, mechanism C). The
        // control actions below arrive from TWO sources (review round):
        // notification buttons through getService PendingIntents (no
        // expectation), and in-app callers through direct startService
        // (HistoryTab.cancelTask); both run with the app foreground, and a
        // lapsed-allowlist PendingIntent delivery on API 31+ only produces a
        // recorded failure (no fgRequired window exists for a startService
        // command). Promoting for them costs only a same-id repost; a control
        // tap that revived a dead service gets a brief honest notification
        // before the idle stop. PROMOTING WITH THE NAV SHAPE when one is live
        // (altitude round): the bare form would overwrite the pinned chunk
        // view, and no-op nav taps plus the signature dedup could never
        // restore it.
        if (!promoteToForeground("onStartCommand") && batchIdle()) {
            // TASK-1030 mechanism A, EMPTY instance only (fable review
            // round): AOSP sendServiceArgsLocked arms the per-delivery
            // fgRequired timeout only when the service is not already
            // foreground, so a failed promotion on a LIVE batch (an earlier
            // promotion answered the service-level expectation) is not a
            // doomed delivery; 1.17.0's report-and-carry-on stands there.
            // An idle instance has nothing that will ever answer the
            // expectation: see [preserveFailedDelivery].
            preserveFailedDelivery(intent, startId)
            return START_NOT_STICKY
        }

        // TASK-1010 intake serialization, BELOW the promotion since TASK-1030
        // (mechanism C: the unload is native model teardown on the intake
        // thread and can take seconds on a loaded device, so the fgRequired
        // answer must never sit behind it). The drain still runs BEFORE this
        // request joins the queue (main thread = the intake point; the
        // drain-tail check below can otherwise race a request enqueued
        // between its batchIdle read and its unload). Operand order is
        // load-bearing (fable review round): batchIdle() FIRST, exactly as
        // the drain tail orders it, because takePendingRearm() CONSUMES the
        // flag - the old order ate a pending re-arm whenever a delivery
        // arrived mid-batch and the stale vocabulary stayed loaded.
        if (batchIdle() && takePendingRearm()) {
            backendManager.unloadActiveBackend()
            Log.i(TAG, "deferred dictionary re-arm drained at intake")
        }

        if (intent?.action == ACTION_CANCEL) {
            handleCancelRequest()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_CANCEL_TASK) {
            val cancelTaskId = intent.getStringExtra(EXTRA_CANCEL_TASK_ID)
            if (cancelTaskId != null) {
                handleCancelTask(cancelTaskId)
            } else {
                // A malformed per-task cancel (action set, extra absent) fell
                // straight to the return after the promotion above, stranding
                // the foreground notification this very block just posted
                // (review round: the sibling arms all retire).
                retireIfIdle()
            }
            return START_NOT_STICKY
        }

        // TASK-1037 phase 4: the cooperative-pause delivery. The extra is
        // optional: the notification's Pause button carries none and the
        // handler pauses the live stint; a History-row Pause carries the
        // row's task id and the orchestrator gate rejects a mismatch. The
        // retire mirrors the nav arms: a Pause tap on a dead-process
        // notification must not leave the revived service stranded (the
        // TASK-978 class), and retireIfIdle's idleness re-check spares a
        // live batch.
        if (intent?.action == ACTION_PAUSE_TASK) {
            handlePauseTask(intent.getStringExtra(EXTRA_PAUSE_TASK_ID))
            retireIfIdle()
            return START_NOT_STICKY
        }

        // Chunk navigation: mutate the live cursor and re-post.
        val navAction = intent?.action
        // ACTION_NAV_LIVE is LEGACY-ONLY: no shipped notification carries
        // it (jump-to-live folded into Next, see the builder comment), but a
        // notification posted by a PREVIOUS install can survive an app
        // update and still deliver it, so the arm and handler stay.
        if (navAction == ACTION_NAV_PREV || navAction == ACTION_NAV_NEXT || navAction == ACTION_NAV_LIVE) {
            handleChunkNavAction(navAction)
            // TASK-978 review: a nav tap on a dead-process notification
            // (chunkNavState null, nothing rendered) would otherwise leave
            // the revived foreground service stranded like the cancel arms.
            retireIfIdle()
            return START_NOT_STICKY
        }

        // TASK-1037: the resume arm, BEFORE the normal parse (its intent
        // carries no file path; a fall-through would build a null-path
        // request). The inFlightTaskIds guard makes a double tap idempotent
        // (the plan's resume-request shape). No logQueued: the row already
        // exists in PAUSED; markProcessing's extended SQL re-promotes it
        // when the stint starts.
        if (intent?.getBooleanExtra(EXTRA_RESUME_SESSION, false) == true) {
            val resumeTaskId = intent.getStringExtra(TaskerRequestReceiver.EXTRA_TASK_ID)
            if (resumeTaskId.isNullOrBlank()) {
                Log.w(TAG, "Resume delivery without a task id; nothing to do")
                retireIfIdle()
                return START_NOT_STICKY
            }
            // Simplify round: the same enqueue bookkeeping as the normal arm
            // (dedup guard, queue add, counter); the resume-specific parts
            // (no logQueued, the drain-time hydration) stay in their arms.
            if (enqueueRequest(PendingRequest(
                    taskId = resumeTaskId,
                    requestType = TaskerRequestReceiver.REQUEST_TYPE_AUDIO,
                    prompt = "",
                    filePath = null,
                    resumeSession = true,
                ), label = "Session resume enqueued")
            ) {
                processQueue()
            }
            return START_NOT_STICKY
        }

        val filePath = intent?.getStringExtra(TaskerRequestReceiver.EXTRA_FILE_PATH)
        // TASK-1040: the extra cannot express null, so 0 is the absent
        // sentinel (never a legal epoch): the guard is the raw-extra-to-
        // request decode boundary. (The second ?. is load-bearing: intent's
        // nullability flows through the safe-call, making the Long nullable
        // before takeIf.) TASK-1316: the day-only flag is meaningless
        // without its moment, so the boundary drops a stray flag rather
        // than admit the (dayOnly=true, moment=null) state no writer
        // produces.
        val originTimestampMs = intent?.getLongExtra(EXTRA_ORIGIN_TIMESTAMP_MS, 0L)
            ?.takeIf { it > 0L }
        val originDayOnly = originTimestampMs != null &&
            (intent?.getBooleanExtra(EXTRA_ORIGIN_DAY_ONLY, false) ?: false)

        val request = PendingRequest(
            taskId = intent?.getStringExtra(TaskerRequestReceiver.EXTRA_TASK_ID)
                ?: "unknown_${System.currentTimeMillis()}",
            requestType = intent?.getStringExtra(TaskerRequestReceiver.EXTRA_REQUEST_TYPE) ?: "text",
            prompt = intent?.getStringExtra(TaskerRequestReceiver.EXTRA_PROMPT) ?: "",
            filePath = filePath,
            requesterPackage = intent?.getStringExtra(EXTRA_REQUESTER_PACKAGE),
            source = intent?.getStringExtra(EXTRA_SOURCE),
            sourcePackage = intent?.getStringExtra(EXTRA_SOURCE_PACKAGE),
            senderName = intent?.getStringExtra(EXTRA_SENDER_NAME),
            backendOverride = intent?.getStringExtra(EXTRA_BACKEND_OVERRIDE),
            languageOverride = intent?.getStringExtra(EXTRA_LANGUAGE_OVERRIDE),
            speakerCountHint = intent?.getIntExtra(EXTRA_SPEAKER_COUNT_HINT, 0) ?: 0,
            speakerLabels = intent?.getBooleanExtra(EXTRA_SPEAKER_LABELS, false) ?: false,
            trackIndex = intent?.getIntExtra(TaskerRequestReceiver.EXTRA_SUBTITLE_TRACK_INDEX, -1) ?: -1,
            contentHash = intent?.getStringExtra(EXTRA_CONTENT_HASH),
            catchup = intent?.getBooleanExtra(EXTRA_CATCHUP, false) ?: false,
            originTimestampMs = originTimestampMs,
            originDayOnly = originDayOnly,
        )
        rememberRequester(request)

        // Dedup by taskId: drop a duplicate before it enters the queue. This covers both the
        // queued case (a request with the same taskId is waiting) and the in-flight case (a
        // request with the same taskId is currently being processed). `inFlightTaskIds.add`
        // returns false when the id is already present — atomic against the drain loop's remove.
        if (!enqueueRequest(request)) {
            return START_NOT_STICKY
        }
        val queueSize = pendingCount.get()

        // GH #51: make the request visible in the Logs tab from enqueue time.
        // processRequest's markProcessing promotes the entry once work starts.
        serviceScope.launch {
            // TASK-899: the sweep gate is awaited inside logQueued (the
            // single insert point), so this launch needs no await of its own.
            runCatching {
                orchestrator.logQueued(
                    taskId = request.taskId,
                    requestType = request.requestType,
                    prompt = request.prompt,
                    filePath = request.filePath,
                    sourcePackageName = request.sourcePackage,
                    senderName = request.senderName,
                    contentHash = request.contentHash,
                    originTimestampMs = request.originTimestampMs,
                    originDayOnly = request.originDayOnly,
                )
            }.onFailure { Log.w(TAG, "Failed to log queued request ${request.taskId}", it) }
        }

        if (_isTranscribing.value && queueSize > 1) {
            updateNotificationQueueHint(queueSize)
        }

        processQueue()
        return START_NOT_STICKY
    }

    /**
     * TASK-1030 mechanism A, reached only with the batch idle: the
     * delivery-time promotion failed (the OEM/OS restriction class TASK-1014
     * records) and nothing else will ever answer this delivery's fgRequired
     * expectation. The exception itself cannot be prevented (fable review,
     * from AOSP bringDownServiceLocked: a teardown with fgRequired set
     * raises it immediately, and the window expiry raises it otherwise; the
     * AOSP default window is 30s, our 1.16.1 field events measured about
     * 10s), so what is saved is the REQUEST: an identity-carrying delivery
     * rides the SAME fallback notification the enqueue path posts for
     * restricted starts ([InferenceEnqueue.postFallbackNotification]); its
     * tap is user-initiated, which satisfies the FGS restriction, and the
     * trampoline forwards the full extras set unchanged. Control deliveries
     * are dropped, as before. The failure itself was already reported by
     * [promoteToForeground]'s failure arm, with the origin key.
     *
     * The stop keeps the retireIfIdle discipline with the idleness re-check:
     * a tap on the just-posted fallback can legally re-promote and start a
     * batch during the join window, which the re-check then spares exactly
     * as retireIfIdle spares the burst-share race. The
     * nothing-tracked-and-idle case stops synchronously, so the common empty
     * case stays deterministic (both checks run on the delivery thread,
     * which serializes against any later delivery).
     */
    private fun preserveFailedDelivery(intent: Intent?, bailStartId: Int) {
        if (intent != null && !isControlDelivery(intent)) {
            when (val outcome = InferenceEnqueue.postFallbackNotification(this, intent)) {
                is InferenceEnqueue.Outcome.FallbackNotificationPosted ->
                    Log.w(TAG, "Promotion failed; delivery preserved via the fallback notification")
                else ->
                    Log.e(TAG, "Promotion failed and preservation failed too ($outcome); delivery lost")
            }
        }
        if (pendingResultNotifications.isEmpty()) {
            CrashReporter.breadcrumb("$TAG preserveFailedDelivery stop id=$bailStartId")
            stopSelf(bailStartId)
        } else {
            // TASK-1032 A (simplify round): capture THIS delivery's startId,
            // not the live field. A delivery landing in the join window owns
            // the service; a stale stopSelf is ignored by the system, so the
            // captured form can never stop a newer delivery's work. (The
            // drain tail captures at tail entry too since TASK-1227: a
            // delivery landing mid-drain makes its stop stale the same way,
            // and its own re-kick processes the work. The bail arms stay
            // inline copies rather than [stopIfIdle] routes: that helper
            // clears the foreground state as well, a behavior change on the
            // failed-promotion path that TASK-1227's scope does not cover.)
            serviceScope.launch {
                joinPendingResultJobs()
                if (batchIdle()) {
                    CrashReporter.breadcrumb("$TAG preserveFailedDelivery stop id=$bailStartId")
                    stopSelf(bailStartId)
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        alive = false
        liveInstance = null
        // TASK-1010: an edit landing between the drain tail's check and the
        // stopSelf must not carry a stale recognizer into the next service
        // instance; at teardown nothing is in flight, so drain here.
        if (takePendingRearm()) {
            backendManager.unloadActiveBackend()
            Log.i(TAG, "deferred dictionary re-arm drained at teardown")
        }
        silentKeepalive.stop()
        super.onDestroy()
        serviceScope.cancel()
        Log.i(TAG, "Service destroyed")
    }

    // ---- Queue Management ----

    /**
     * TASK-1037 simplify round: the ONE enqueue bookkeeping sequence (dedup
     * guard, queue add, pending counter, the enqueue log), shared by the
     * normal intake arm and the resume arm. Returns false when the task id
     * was already queued or in flight (the duplicate is dropped and the
     * drain re-kicked, exactly the old inline behavior; the plan's
     * double-tap idempotence). The caller owns everything arm-specific
     * (logQueued, the queue-size hint, the drain-time resume hydration).
     */
    private fun enqueueRequest(request: PendingRequest, label: String = "Request enqueued"): Boolean {
        if (!inFlightTaskIds.add(request.taskId)) {
            Log.w(TAG, "Duplicate taskId dropped (already queued or processing): ${request.taskId}")
            processQueue()
            return false
        }
        requestQueue.add(request)
        pendingCount.incrementAndGet()
        Log.i(TAG, "$label: ${request.taskId}, source=${request.source}, " +
            "sourcePackage=${request.sourcePackage}, filePath=${request.filePath}")
        return true
    }

    private fun processQueue() {
        currentProcessingJob = serviceScope.launch {
            // The atomic gate, not a check-then-act on _isTranscribing: the
            // suspend preference read inside the try used to sit between the
            // flag read and write, so two concurrent drains could both pass
            // the stale false flag and process tasks concurrently (double
            // model load, clobbered currentTaskId: the OOM class).
            if (!drainEntered.compareAndSet(false, true)) {
                Log.d(TAG, "Already processing, request will wait in queue")
                return@launch
            }

            _isTranscribing.value = true
            val totalInBatch = pendingCount.get()
            var currentIndex = 0

            try {
                // TASK-899: the startup sweep's "non-terminal = orphaned by
                // process death" classification is only safe while no run is
                // active; a request racing the (now async) sweep would have
                // its fresh row closed as interrupted underneath it. Await
                // the gate before this drain touches any row. INSIDE the try
                // (review round): a batch cancel while gated used to unwind
                // before the finally, leaving drainEntered stuck true for the
                // process lifetime, every later enqueue queueing forever.
                StartupSweepGate.await()
                // GH #67 (scoped): opt-in via Settings (DEFAULT OFF); the toggle is
                // the reliability setting for freezer-ROMs, not a default behavior.
                // Read here, on the batch-owning coroutine and inside the try, so
                // a cancellation during the read still clears the flag below.
                // Idempotent start: this pass is the single one that owns the
                // batch, so follow-up enqueues while it runs never re-start.
                if (preferencesManager.freezeProtectionEnabled.first()) silentKeepalive.start()

                while (requestQueue.isNotEmpty()) {
                    var request = requestQueue.poll() ?: continue
                    pendingCount.decrementAndGet()

                    // TASK-1037: the resume hydration, BEFORE the task's
                    // bookkeeping so a refused resume never claims a drain
                    // slot. The plan's resume-request shape: the intent
                    // carried only the task id; the session row supplies
                    // everything else, so the request cannot disagree with
                    // persisted state. The id is released on every skip path
                    // (the per-task finally below only covers taken runs).
                    if (request.resumeSession) {
                        // Simplify round: the notification settle is the
                        // orchestrator's one entry point (the service never
                        // touches the session store directly), shared by the
                        // taken and refused arms; the NoSession drop pays
                        // nothing.
                        suspend fun settlePausedNotification() {
                            runCatching { orchestrator.settlePausedNotification(applicationContext) }
                        }
                        when (val plan = orchestrator.prepareSessionResume(
                            request.taskId, applicationContext)) {
                            is TranscriptionOrchestrator.SessionResumePlan.Ready -> {
                                request = request.copy(
                                    filePath = plan.filePath,
                                    prompt = plan.prompt,
                                    source = plan.source,
                                    sourcePackage = plan.sourcePackage,
                                    senderName = plan.senderName,
                                    backendOverride = plan.backendOverride,
                                    languageOverride = plan.languageOverride,
                                    tinyasrPackDir = plan.tinyasrPackDir,
                                )
                                // The requester record must carry the HYDRATED
                                // source: a stale null-source entry would let the
                                // success path broadcast a world-visible Tasker
                                // reply for an in-app-origin session (the
                                // TASK-274(f) exfiltration shape).
                                requesterByTask[request.taskId] = request
                                settlePausedNotification()
                                Log.i(TAG, "Resume hydrated: ${request.taskId} file=${request.filePath} backend=${request.backendOverride}")
                            }
                            is TranscriptionOrchestrator.SessionResumePlan.Closed -> {
                                Log.w(TAG, "Resume refused for ${request.taskId}: ${plan.reason}")
                                settlePausedNotification()
                                inFlightTaskIds.remove(request.taskId)
                                continue
                            }
                            TranscriptionOrchestrator.SessionResumePlan.NoSession -> {
                                Log.i(TAG, "Resume dropped for ${request.taskId}: no session (already terminal)")
                                inFlightTaskIds.remove(request.taskId)
                                continue
                            }
                        }
                    }

                    // TASK-1045: a Cancel that raced this dispatch (the
                    // request was polled out of the queue and currentTaskId
                    // had not taken it yet) recorded itself; the cancel's
                    // own arm already closed the row and the parked
                    // session, so here the run is dropped, never started.
                    if (pendingUserCancels.remove(request.taskId)) {
                        Log.i(TAG, "Per-task cancel raced the dispatch for ${request.taskId}; dropping the run")
                        inFlightTaskIds.remove(request.taskId)
                        continue
                    }

                    currentTaskId = request.taskId

                    // TASK-1140: second dispatch window, see the field KDoc.
                    // Re-consume now that the id is current: a marker recorded
                    // after the first check passed must still drop the run.
                    // The run was never launched, so this side owns the row
                    // close (the queued arm's abandonRun shape; the cancel arm's
                    // cancelSessionTask dispatch covered the session shape) and
                    // must undo the assignment before moving on.
                    if (pendingUserCancels.remove(request.taskId)) {
                        Log.i(TAG, "Per-task cancel landed inside the dispatch window for ${request.taskId}; dropping the run")
                        currentTaskId = null
                        inFlightTaskIds.remove(request.taskId)
                        launchTracked { orchestrator.abandonRun(request.taskId, "Cancelled", 0) }
                        continue
                    }

                    currentIndex++
                    _pipEligibleTranscribing.value = mayPip(request.source)

                    try {
                        // Show queue-aware initial notification
                        val initialText = if (totalInBatch > 1) {
                            getString(R.string.processing_queue_item, currentIndex, totalInBatch)
                        } else {
                            getString(R.string.processing_request, request.requestType)
                        }
                        updateNotification(initialText)

                        transcriptionStartTime = System.currentTimeMillis()
                        // Reset chunk-nav state for the new job (TASK-242).
                        chunkNavState = null
                        // TASK-1203: resolve this task's progressive-reading
                        // context once, on the drain coroutine (the suspend
                        // read cannot sit in the synchronous chunk callback).
                        // Null on NOTIFICATION mode, on requests that never
                        // post a result, and on a preference-read failure (a
                        // failed resolution must not kill the run: the
                        // preview is an enhancement, never a requirement).
                        readingInterim = resolveReadingInterim(request)
                        progressivePreviewId = null
                        latestEtaText = ""
                        latestDurationSeconds = 0
                        latestQueuedCount = 0
                        lastNavSignature = null
                        // Review round: without this, the NEXT job's early
                        // window promotes with the PREVIOUS job's final shape.
                        lastForegroundNotification = null
                        // Throttle carries no state across jobs: the first progress tick
                        // of each request must post promptly (TASK-266).
                        progressNotifyThrottler.reset()

                        // TASK-1140: the launch-bound consume, the marker arm's
                        // last consumption point. The interim resolution above
                        // suspends, so a cancel can still record its marker after
                        // the post-assignment check passed; this check is the
                        // run's gate. The drain is the marker's ONLY consumer
                        // (the cancel arm never takes it back): a settle from
                        // the cancel side here would race the imminent launch
                        // with a null job and the live run's terminal write,
                        // which is existence-gated, would flip the Cancelled
                        // row straight back to SUCCESS. Dropping here keeps one
                        // writer (this side) and the run never starts. Residual:
                        // a marker landing between this check and the job
                        // assignment strands, the pre-existing pre-launch corner
                        // (a cancel must be descheduled across the whole
                        // dispatch stretch to hit it).
                        if (pendingUserCancels.remove(request.taskId)) {
                            Log.i(TAG, "Per-task cancel landed before the run launch for ${request.taskId}; dropping the run")
                            currentTaskId = null
                            inFlightTaskIds.remove(request.taskId)
                            launchTracked { orchestrator.abandonRun(request.taskId, "Cancelled", 0) }
                            continue
                        }

                        // Per-task child job (GH #52): cancelling it (per-task cancel
                        // from the Logs menu) aborts only THIS request; the drain loop
                        // survives via join() and keeps processing the queue. A batch
                        // ACTION_CANCEL instead cancels the drain job itself, and join()
                        // rethrows, reaching the batch catch below.
                        val taskJob = launch {
                            // TASK-684 (GH #109): the phase-blind liveness heartbeat.
                            // Seeds immediately and ticks for the whole task lifetime
                            // (decode, summary, diarization alike), so the cold-start
                            // classifier can tell an OEM-freezer suspension (ticks
                            // stopped while the row lived on) from a run that was
                            // alive when killed (fresh tick at death). Cleared in the
                            // finally, AFTER processRequest closed the row, so a
                            // normally-ended run never leaves suspension evidence.
                            val heartbeat = launch {
                                // TASK-1409 close (review point 3): NO
                                // decode-identity erase at task start; the
                                // marker is call-scoped and clears itself
                                // (RunHeartbeat's contract). A wipe here
                                // could only kill LIVE Open Transcribe
                                // evidence.
                                while (isActive) {
                                    // TASK-1409 B2-fix2 (review): the liveness
                                    // pair keys on the CURRENT id, so an
                                    // engine-fallback reassignment mid-run
                                    // re-keys the heartbeat to the row that
                                    // is actually decoding (a death during
                                    // the rerun then classifies THAT row,
                                    // not the already-closed partial).
                                    RunHeartbeat.touch(
                                        applicationContext, currentTaskId ?: request.taskId)
                                    delay(RunHeartbeat.TICK_MS)
                                }
                            }
                            try {
                                orchestrator.processRequest(
                                    taskId = request.taskId,
                                    requestType = request.requestType,
                                    filePath = request.filePath,
                                    overrides = RequestOverrides(
                                        prompt = request.prompt,
                                        source = request.source,
                                        sourcePackage = request.sourcePackage,
                                        backendOverride = request.backendOverride,
                                        languageOverride = request.languageOverride,
                                        speakerCountHint = request.speakerCountHint,
                                        speakerLabelsOverride = request.speakerLabels.takeIf { it },
                                        trackIndex = request.trackIndex,
                                        // TASK-1037: part of a session's frozen identity.
                                        senderName = request.senderName,
                                        // TASK-1409 B1-fix3: the resumed
                                        // session's frozen tinyasr pack.
                                        tinyasrPackDir = request.tinyasrPackDir,
                                    ),
                                    queuePosition = currentIndex,
                                    queueTotal = totalInBatch,
                                    context = applicationContext,
                                    cacheDir = cacheDir,
                                    listener = this@InferenceService,
                                    coroutineScope = this
                                )
                            } finally {
                                heartbeat.cancel()
                                // TASK-1409 B2-fix2 (review): clear the id the
                                // heartbeat last named (an engine-fallback
                                // reassignment may have moved it off the
                                // enqueue id mid-run) and drain a cancel
                                // marker recorded for the OLD id after the
                                // rename, so a stale tap cannot strand.
                                RunHeartbeat.clear(
                                    applicationContext, currentTaskId ?: request.taskId)
                                pendingUserCancels.remove(request.taskId)
                                // Always release the taskId so a future request with the
                                // same id is accepted. Runs on success, error, cancel.
                                inFlightTaskIds.remove(request.taskId)
                            }
                        }
                        currentTaskJob = taskJob
                        taskJob.join()
                        currentTaskJob = null
                    } finally {
                        // Belt for the case where we never launched (notification etc.)
                        inFlightTaskIds.remove(request.taskId)
                        // TASK-1203: the progressive preview must never
                        // outlive its task. onSuccess and onError consume
                        // the id on their own paths; this is the belt for
                        // every other exit (a cancelled run unwinds past
                        // the orchestrator's no-Room catch with no listener
                        // terminal call at all).
                        cancelProgressiveReading()
                    }
                }
            } catch (e: CancellationException) {
                // Batch cancel (ACTION_CANCEL) or scope teardown: per-task cancels
                // never reach here anymore, they only cancel the child task job.
                Log.i(TAG, "Processing cancelled by user")
                failQueuedLogs("Cancelled")
                // The queued ids leave with the queue (review: without this
                // sweep they stay in inFlightTaskIds forever and a Tasker
                // request reusing one is dropped as a duplicate until the
                // process dies). Poll-drain, not forEach+clear: clearing the
                // whole queue atomically can delete a retry that re-enqueued
                // with the same id after its sweep, leaving that id poisoned
                // for the process lifetime.
                while (true) {
                    val queued = requestQueue.poll() ?: break
                    inFlightTaskIds.remove(queued.taskId)
                }
                pendingCount.set(0)
            } finally {
                currentTaskId = null
                currentTaskJob = null
                _isTranscribing.value = false
                _pipEligibleTranscribing.value = false
                // Code-review round (TASK-978 F6): retire the chunk-nav view
                // when the BATCH ends, not only when the next task starts.
                // Between the two, a delivery promoting with the nav shape
                // would re-post the finished job's chunk view; cleared here,
                // that promotion falls back to the bare notification for the
                // brief moment before the idle stop.
                chunkNavState = null
                readingInterim = null
                lastNavSignature = null
                lastForegroundNotification = null
                drainEntered.set(false)
                // The finally (not the post-join path) owns the keepalive
                // stop: an escaped Error from native code skips everything
                // after the try, and a looping track must never outlive
                // its batch. The guard holds because a coroutine past
                // start() either still has its request in the queue (queue
                // clause) or set _isTranscribing before its first poll
                // (flag clause); a batch holding a started keepalive can
                // never see batchIdle() true here.
                if (batchIdle()) silentKeepalive.stop()
            }

            // TASK-1227: the stop id is captured at drain-tail entry,
            // BEFORE the re-arm unload, the result-join and the idle check
            // (the retireIfIdle entry-capture shape). A delivery landing
            // anywhere after this capture makes our stopSelf stale, which
            // the system ignores; the old live read at stop time instead
            // picked up a mid-intake delivery's freshly written id and
            // stopped THAT delivery's service with its own id while its
            // fgRequired expectation was armed (the
            // ForegroundServiceDidNotStartInTimeException teardown shape,
            // mechanism A).
            val stopId = lastStartId

            // TASK-1010: a dictionary-change re-arm deferred while the batch
            // ran (the supplement pass routes its unload here when a service
            // is alive). batchIdle re-checked: work enqueued during the join
            // below owns the backend until ITS drain.
            if (batchIdle() && takePendingRearm()) {
                backendManager.unloadActiveBackend()
                Log.i(TAG, "deferred dictionary re-arm: backend unloaded at batch drain")
            }

            // Wait for any pending result-notification jobs before teardown:
            // stopSelf -> onDestroy cancels serviceScope, which would kill a
            // not-yet-run notification coroutine (the TASK-336 race).
            joinPendingResultJobs()

            // The SAME idle guard as the cancel path: a batch enqueued
            // during the join window is live work; tearing down here
            // would kill it via onDestroy's scope cancel. Routed through
            // [stopIfIdle] with the tail-entry capture: a delivery landing
            // after the capture makes our stop stale instead of fatal.
            stopIfIdle(stopId)

            // Re-kick: a request landing in the window between the while
            // exit and the finally's gate release stranded before (its own
            // processQueue early-returned at the gate, and teardown was
            // skipped by the same non-idle queue); without this kick it
            // waits forever for the next onStartCommand.
            if (requestQueue.isNotEmpty()) processQueue()
        }
    }

    /**
     * TASK-336/820 (simplify round): the ONE snapshot-then-join over the
     * tracked result jobs (notifications and auto-saves). The snapshot
     * under the monitor is load-bearing: the list is mutated on job
     * completion, and iterating the live list is the naive fourth-copy
     * mistake. Both teardown paths (the drain loop's tail and
     * [retireIfIdle]) consume this.
     */
    private suspend fun joinPendingResultJobs() {
        val pending = synchronized(pendingResultNotifications) { pendingResultNotifications.toList() }
        pending.forEach { it.join() }
    }

    private fun handleCancelRequest() {
        Log.i(TAG, "Cancel request received")
        // TASK-1074: the batch cancel is a USER cancel for the in-flight
        // task too, and it settles from HERE: the cancelled run unwinds
        // into the orchestrator's no-Room catch, then this tracked job
        // joins it and performs the settle from the (never cancelled)
        // service scope. Without the settle, explicitly cancelled work
        // resurrects as a PAUSED_SYSTEM session at the next cold start
        // (the TASK-1037 phase-4 class); without the join, the settle
        // would race the run's still-mutating pipeline (the TASK-1132
        // contract). The whole settle rides withContext(NonCancellable)
        // inside the orchestrator, so an onDestroy racing the join cannot
        // abort it (the TASK-1138 abort class).
        val cancelledId = currentTaskId
        val inFlight = currentTaskJob
        if (cancelledId != null) {
            launchTrackedSettle(cancelledId, inFlight)
        }
        currentProcessingJob?.cancel()
        failQueuedLogs("Cancelled")
        requestQueue.clear()
        pendingCount.set(0)
        // TASK-820/TASK-336: the shared retire owns the join-then-stop
        // discipline (a completed task's auto-save write must not die to
        // the teardown's scope cancel; the simplify round folded this
        // hand copy into [retireIfIdle] with the drain's path).
        retireIfIdle()
    }

    /**
     * TASK-1037 phase 4: the ACTION_PAUSE_TASK arm. A null id (the
     * notification's button) targets whichever session stint is live; an
     * explicit id (the History row) must match it. The orchestrator gate
     * makes every stale shape (nothing live, wrong task, between stints) a
     * logged no-op; only a live stint (or the session's windowed speaker
     * pass running post-stint, TASK-1068) arms the cooperative pause that
     * the next chunk or window boundary honors.
     */
    private fun handlePauseTask(taskId: String?) {
        val target = taskId ?: orchestrator.activeSessionTaskId
        if (target == null) {
            Log.w(TAG, "Pause delivery with no live session stint; nothing to do")
            return
        }
        if (orchestrator.requestSessionPause(target)) {
            Log.i(TAG, "Session pause requested for $target (honored at the next chunk or window boundary)")
        } else {
            Log.w(TAG, "Session pause not armed for $target (no live stint for that task)")
        }
    }

    /**
     * Per-task cancel (GH #52 follow-up): removes one queued request or cancels
     * the in-flight task job. The drain loop keeps processing the rest of the
     * queue, unlike the batch [handleCancelRequest]. The log row is closed from
     * the (never cancelled) service scope: a Room suspend write from inside the
     * cancelled task job would itself be cancelled and never land.
     * failNonTerminal only touches non-terminal rows, so a racing terminal write
     * by the orchestrator makes the close a harmless no-op.
     */
    private fun handleCancelTask(taskId: String) {
        val isCurrent = taskId == currentTaskId
        if (isCurrent) {
            Log.i(TAG, "Per-task cancel for in-flight $taskId")
            // TASK-1074: the settle moves to the CALLER'S live scope. The
            // cancelled run unwinds into the orchestrator's no-Room
            // catch; this tracked job joins it, then performs the full
            // settle (session delete, seed clear, row close) from the
            // never-cancelled service scope. No separate row close is
            // dispatched for this arm any more: the settle owns it, so
            // the TASK-1071 race (two writers picking whichever
            // "Cancelled" text lands first, the row closed while the
            // session delete still waits out the cancel latency) is gone.
            // LAZY + start closes the launch/add race (TASK-1138's
            // pattern); the NonCancellable inside settleUserCancel keeps
            // the settle alive through an onDestroy racing the join.
            launchTrackedSettle(taskId, currentTaskJob)
        } else {
            val waiting = requestQueue.firstOrNull { it.taskId == taskId }
            val removed = waiting != null && requestQueue.removeIf { it.taskId == taskId }
            if (!removed) {
                // TASK-1045: the task may be inside the dispatch window
                // (polled, not yet current): record the cancel so the drain
                // drops the run instead of starting cancelled work. The
                // marker is consumed at dispatch; ids are unique per
                // request, so an unconsumed marker is a stale tap's leftover.
                pendingUserCancels.add(taskId)
                // Code review: a PAUSED History row's Cancel lands here (the
                // session is neither in-flight nor queued). cancelSessionTask
                // is a safe probe: it no-ops when no session exists for the
                // id, and closeSessionAsPartial handles the row update
                // (ERROR isPartial with text kept), the session-row cleanup,
                // and the paused-notification settle.
                // TRACKED (review finding): the retire below now stops
                // synchronously, so an untracked cancel could die to
                // onDestroy's scope cancel before it runs, leaving the
                // PAUSED row and its notification stranded. The tracked
                // list makes the retire join it first (TASK-336's list,
                // already the general pending-teardown-work registry).
                // TASK-1138: joining only delays a well-behaved retire; an
                // onDestroy scope cancel can still abort the close
                // mid-flight, between the row write and the session-row
                // delete, and no sweep re-settles a PAUSED row
                // (failNonTerminal skips PAUSED, getActiveSessions scans
                // only ACTIVE/COMPLETING), so the close itself runs
                // NonCancellable.
                launchTracked { runCatching { orchestrator.cancelSessionTask(taskId, applicationContext) } }
                Log.i(TAG, "No in-flight or queued task for $taskId; tracked session close dispatched")
                // TASK-978 review: a control delivery that revived a dead
                // process lands here with an empty queue. The delivery
                // promotion (onStartCommand's first statement) put this
                // fresh instance in the FOREGROUND; without a stop it
                // would strand an unswipeable notification forever (the
                // pre-promotion code leaked a background service instead,
                // which the system reaps on its own).
                retireIfIdle()
                return
            }
            pendingCount.decrementAndGet()
            inFlightTaskIds.remove(taskId)
            Log.i(TAG, "Per-task cancel removed queued $taskId")
            // TASK-1037: a cancelled queued RESUME leaves the session
            // parked (only the dispatch was cancelled, not the session):
            // restore its notification, which the dispatch path had
            // cleared. A cancelled parked SESSION (History Cancel on a
            // PAUSED row) closes as partial with its assembled text kept
            // (the state machine's Cancel arm; failNonTerminal below
            // deliberately cannot touch a PAUSED row). Both go through the
            // orchestrator's entry points (the simplify round: the service
            // probed the session store directly here).
            if (waiting.resumeSession) {
                serviceScope.launch {
                    runCatching { orchestrator.settlePausedNotification(applicationContext) }
                }
            } else {
                // TASK-1138: the same tracked close as the unknown-task
                // arm above (the NonCancellable protection lives inside
                // cancelSessionTask). LAZY + start closes the launch/add
                // race the close-after-add gap would otherwise leave.
                launchTracked { runCatching { orchestrator.cancelSessionTask(taskId, applicationContext) } }
            }
            // The nav-notification restore after the delivery promotion
            // lives in onStartCommand itself (signature-forced repost),
            // which covers this arm: a queued cancel changes nothing the
            // nav signature tracks, so no further re-render is needed.
            // The queued arms still close the row from here (a removed
            // QUEUED request has no run to settle, and cancelSessionTask
            // only covers the session-owning shape); the in-flight arm's
            // row close belongs to the settle alone (TASK-1074: one
            // writer, after the session delete, no "Cancelled"-text race).
            // Tracked like its siblings (the untracked launch is the
            // onDestroy-cancels-first abort class): LAZY + start, in the
            // list before it can run.
            launchTracked { orchestrator.abandonRun(taskId, "Cancelled", 0) }
        }
    }

    /**
     * The ONE tracked-launch shape (simplify round 2026-12-07, five
     * hand-rolled copies collapsed): LAZY launch so the job is in
     * [pendingResultNotifications] before it can run (and so before its
     * finally can remove it, TASK-1138's launch/add race), add, start,
     * and the finally that removes it on any exit. Every close whose death
     * would strand a row or a notification goes through here; a site that
     * skips the tracking is the onDestroy-cancels-first abort class.
     */
    private fun launchTracked(block: suspend () -> Unit): Job {
        val job = serviceScope.launch(start = CoroutineStart.LAZY) {
            try {
                block()
            } finally {
                pendingResultNotifications.remove(coroutineContext[Job])
            }
        }
        pendingResultNotifications.add(job)
        job.start()
        return job
    }

    /**
     * TASK-1074: the tracked user-cancel settle shared by the batch and
     * per-task in-flight arms. Joins the cancelled run, then settles from
     * the never-cancelled service scope. LAZY + start: the job is in the
     * tracked list before it can run (and so before its finally can
     * remove it), closing the launch/add race (TASK-1138's pattern).
     */
    private fun launchTrackedSettle(taskId: String, inFlight: Job?) {
        launchTracked {
            // 1074 review round 2 (2026-12-07): the join runs INSIDE
            // NonCancellable under a BOUND. Fully outside, a scope cancel
            // mid-join killed the settle before its NonCancellable region
            // started, and the next cold start offered explicitly
            // user-cancelled work as PAUSED_SYSTEM (the TASK-1037 class).
            // Fully inside and unbounded, a wedged native run would hang
            // onDestroy's tracked-list drain forever. The bound closes
            // both: a well-behaved run joins (1072's in-window checks make
            // native exits prompt), a wedged one settles after the bound
            // while its native code winds down on its own.
            withContext(NonCancellable) {
                withTimeoutOrNull(SETTLE_JOIN_BOUND_MS) { inFlight?.cancelAndJoin() }
                runCatching {
                    orchestrator.settleUserCancel(taskId, "Cancelled", 0, applicationContext)
                }
            }
        }
    }

    /**
     * TASK-978/simplify: the shared retire, used by the batch-cancel path
     * and the control-action arms (which can arrive on a service with no
     * work: a stale notification tap reviving a dead process, which the
     * delivery promotion made foreground; unretired it would strand).
     * Two arms: with nothing tracked it retires INLINE on the caller's
     * thread (TASK-1080: the common empty case stays deterministic
     * instead of racing an IO-launched stopSelf, which flaked the
     * promotion-gate pause test); with tracked jobs pending it joins them
     * first (a mid-write auto-save dying to onDestroy's scope cancel is
     * the TASK-336/820 class), re-checks idleness after the join (a batch
     * enqueued in the window owns the service AND the keepalive: stopping
     * it there would strip the freezer protection from a live batch, the
     * burst-share race), then retires. MUST run on the delivery (main)
     * thread: every caller is an onStartCommand arm, and the inline arm's
     * serialization against later deliveries leans on that. The stop id is
     * captured at entry, the same discipline the bail arm
     * (preserveFailedDelivery) uses for its async stop: a delivery landing
     * mid-join makes the captured stopSelf stale, which the system
     * ignores, instead of stopping the newer delivery's service with its
     * own id.
     */
    private fun retireIfIdle() {
        // Entry guard (efficiency round): the common caller is a nav tap on
        // a LIVE service, where batchIdle() is false and the drain loop's
        // own finally already runs the identical join-then-stop discipline;
        // skipping the launch allocation there is free.
        if (!batchIdle()) return
        val stopId = lastStartId
        if (pendingResultNotifications.isEmpty()) {
            retireNow(stopId)
            return
        }
        serviceScope.launch {
            joinPendingResultJobs()
            if (batchIdle()) retireNow(stopId)
        }
    }

    /** The retire itself, shared by [retireIfIdle]'s inline and joined
     * arms: the keepalive stop plus [stopIfIdle]'s conditional stop. The
     * drain tail stops its keepalive earlier under its own guard and
     * calls [stopIfIdle] directly (TASK-1227: one conditional stop, no
     * second copy). */
    private fun retireNow(stopId: Int) {
        silentKeepalive.stop()
        stopIfIdle(stopId)
    }

    /**
     * TASK-1227: the ONE capture-then-check idle stop, shared by the drain
     * tail and [retireIfIdle]'s arms through [retireNow]. [capturedStopId]
     * must be captured on the delivery thread before any window opens
     * (before the drain's join, before this check), never read live at
     * stop time: onStartCommand writes the field as its FIRST statement,
     * before its promotion and before anything is enqueued, so a delivery
     * landing after the capture leaves the check TRUE with the field
     * already holding the newer id, and a live read there stops the
     * NEWEST delivery's service with its own id while its fgRequired
     * expectation is armed (the ForegroundServiceDidNotStartInTime
     * teardown shape, mechanism A). The captured id degrades that
     * interleaving to a stale stopSelf the system ignores, and the
     * re-verify below goes further: a newer delivery having landed means
     * its own drain owns the teardown, so this stop must not even strip
     * the foreground state that delivery still holds. A delivery already
     * parked between its own field write and its enqueue at the capture
     * instant is outside any capture's reach: TASK-1249. No keepalive
     * action here: the drain stops its keepalive earlier under its own
     * guard, [retireNow] adds the keepalive stop for the control arms.
     */
    private fun stopIfIdle(capturedStopId: Int) {
        if (!batchIdle()) return
        if (capturedStopId != lastStartId) return
        CrashReporter.breadcrumb("$TAG stopIfIdle id=$capturedStopId")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(capturedStopId)
    }

    /**
     * Closes the log rows of requests still waiting in the queue when the whole
     * batch is cancelled (GH #51: queued items have rows; without this they
     * would show "Queued" forever). Runs before the queue is cleared.
     */
    private fun failQueuedLogs(reason: String) {
        val waiting = requestQueue.map { it.taskId }
        if (waiting.isEmpty()) return
        serviceScope.launch {
            runCatching { logDao.failNonTerminalForTaskIds(waiting, reason) }
                .onFailure { Log.w(TAG, "Failed to close queued log rows", it) }
        }
    }

    // ---- TranscriptionListener Implementation ----

    override fun onStatusUpdate(message: String) {
        updateNotification(message)
    }

    override fun onIndeterminateProgress(message: String) {
        updateNotificationWithProgress(message, indeterminate = true)
    }

    override fun onProgress(
        contentText: String,
        progressPercent: Int,
        etaText: String,
        durationSeconds: Int,
        startTimeMillis: Long,
        queuedCount: Int
    ) {
        latestEtaText = etaText
        latestDurationSeconds = durationSeconds
        latestQueuedCount = queuedCount
        // If chunk navigation is active, preserve the (possibly pinned) chunk view and only
        // refresh the progress subtext — do not overwrite it with a progress-bar notification.
        val state = chunkNavState
        if (state != null && state.hasAnyChunk) {
            renderChunkNavNotification()
        } else if (progressNotifyThrottler.shouldReport()) {
            updateNotificationWithSmoothProgress(
                contentText, progressPercent, etaText, durationSeconds, startTimeMillis, pendingCount.get()
            )
        }
    }

    override fun onInterimResult(
        contentText: String,
        bigText: String,
        subText: String,
        chunkIndex: Int,
        chunkText: String?,
        totalChunks: Int
    ) {
        // Multi-chunk progressive job: maintain nav state and render the chunk view.
        if (totalChunks >= 2 && chunkIndex >= 0 && chunkText != null) {
            // takeIf guards against a stale state if the per-job reset didn't fire.
            val active = chunkNavState?.takeIf { it.totalChunks == totalChunks }
                ?: ChunkNavState(totalChunks).also { chunkNavState = it }
            active.onChunkCompleted(chunkIndex, chunkText)
            renderChunkNavNotification()
            // TASK-1203: the reading-mode preview grows on the same
            // per-chunk cadence (never per token: this callback IS the
            // chunk boundary). Single-chunk jobs never reach this arm, so a
            // short note's first notification stays the result itself.
            postProgressiveReadingPreview(active)
        } else {
            // Single-chunk / non-chunk interim: legacy behavior, no navigation.
            updateNotification(
                contentText = contentText,
                bigText = bigText,
                subText = subText,
                startTimeMillis = transcriptionStartTime
            )
        }
    }

    /**
     * TASK-186: the early-preview interim. Renders the run's EXISTING
     * in-progress notification (the same surface the interim path updates)
     * with the preview badge, in the legacy non-chunk-nav shape: the preview
     * is not a completed chunk, so ChunkNavState stays untouched and no new
     * notification id is allocated (the reserved-range contract). The real
     * chunk 0 delivery replaces this render moments later.
     */
    override fun onPreviewResult(chunkText: String) {
        updateNotification(
            contentText = chunkText,
            bigText = chunkText,
            subText = getString(R.string.early_preview_badge),
            startTimeMillis = transcriptionStartTime
        )
    }

    /**
     * TASK-1203: resolves the per-task progressive-reading context. The
     * result-notification predicate is derived from the SAME facts
     * [onSuccess] derives its own from (the orchestrator's
     * isShareRequest is exactly source == SOURCE_SHARE), so a preview and
     * its result can never disagree about whether a result follows. A
     * preference-read failure degrades to the enum's own default (SHEET):
     * the preview is an enhancement, and unlike postResult's unprotected
     * read a failed one must never kill the run. (postResult keeps its
     * own pre-existing behavior there; an interim orphaned by a failed
     * result post is retired by the builder's stale timeout, the same
     * backstop that covers a process death.)
     */
    private suspend fun resolveReadingInterim(request: PendingRequest): ReadingInterimContext? {
        if (!postsResultNotification(
                isShareRequest = request.source == SOURCE_SHARE,
                source = request.source,
                catchup = request.catchup)) {
            return null
        }
        val mode = ReadingMode.fromName(
            runCatching { preferencesManager.readingMode.first() }.getOrNull())
        if (mode == ReadingMode.NOTIFICATION) return null
        return ReadingInterimContext(
            taskId = request.taskId,
            readingMode = mode,
            senderName = request.voiceNoteSender(),
            sourcePackage = request.sourcePackage,
            cancelIntent = cancelTaskProgressivePendingIntent(request.taskId),
        )
    }

    /**
     * TASK-1203: one progressive-reading preview post per completed chunk.
     * The id is allocated from the result allocator on the FIRST preview
     * and reused for every later post, and the result notification re-posts
     * the same id at completion: one notification slot from first text to
     * final text, no flicker, no stacking.
     */
    private fun postProgressiveReadingPreview(state: ChunkNavState) {
        val ctx = readingInterim ?: return
        val partial = state.accumulatedText()
        if (partial.isBlank()) return
        val snap = state.snapshot()
        val id = progressivePreviewId ?: ResultNotificationFactory.nextNotificationId()
            .also { progressivePreviewId = it }
        resultNotificationFactory.postProgressiveReading(
            id = id,
            readingMode = ctx.readingMode,
            partialText = partial,
            taskId = ctx.taskId,
            senderName = ctx.senderName,
            sourcePackage = ctx.sourcePackage,
            completedChunks = snap.liveIndex + 1,
            totalChunks = snap.totalChunks,
            firstPostedAt = transcriptionStartTime,
            cancelIntent = ctx.cancelIntent,
        )
    }

    /** TASK-1203: drops the live progressive preview (error, cancel, and the per-task belt). */
    private fun cancelProgressiveReading() {
        progressivePreviewId?.let(notificationManager::cancel)
        progressivePreviewId = null
    }

    /**
     * TASK-1203: the progressive interim's Cancel action, built once per
     * task (see ReadingInterimContext). The FIXED request code re-uses one
     * cached PendingIntent across tasks: FLAG_UPDATE_CURRENT re-points it
     * at each task's run, and at most one preview is ever live; see
     * RC_CANCEL_TASK_PROGRESSIVE.
     */
    private fun cancelTaskProgressivePendingIntent(taskId: String) =
        android.app.PendingIntent.getService(
            this,
            RC_CANCEL_TASK_PROGRESSIVE,
            AudioRequestIntent.cancelTask(this, taskId),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )

    private fun handleChunkNavAction(action: String) {
        val state = chunkNavState ?: return
        when (action) {
            ACTION_NAV_PREV -> state.prev()
            ACTION_NAV_NEXT -> state.next()
            ACTION_NAV_LIVE -> state.jumpToLive()
        }
        renderChunkNavNotification()
    }

    private fun formatTimingText(etaText: String, durationSeconds: Int): String = when {
        etaText.isNotEmpty() -> etaText
        durationSeconds > 0 -> formatProcessingTime(durationSeconds * 1000L)
        else -> ""
    }

    /** Joins non-empty parts with " · "; null when all parts are empty. */
    private fun joinSubText(vararg parts: String): String? =
        parts.filter { it.isNotEmpty() }.joinToString(" · ").takeIf { it.isNotEmpty() }

    /**
     * Renders the in-progress notification from [chunkNavState]: shows the viewed chunk's text
     * (pinned or live), a chunks-completed progress bar, prev/next/jump-to-live actions with
     * progressive disclosure, and Cancel always last (so it is the one elided when collapsed
     * while navigating — still reachable by expanding or swiping). Per TASK-242.
     */
    private fun renderChunkNavNotification() {
        val view = deriveChunkNavView() ?: return
        // Skip the rebuild + notify when nothing visible changed (e.g. successive 200ms progress
        // ticks while pinned and the ETA string is unchanged). chunkText is included so a retried
        // chunk's improved text refreshes even while pinned on it. The dedup lives HERE, on the
        // derived view, so an unchanged tick never builds a Notification (code-review round:
        // the previous Pair form built and discarded one per tick just to compare) and the
        // startForeground promotion (altitude round) is never skipped.
        if (view.signature == lastNavSignature) return
        lastNavSignature = view.signature
        postForeground(assembleChunkNavNotification(view))
    }

    /**
     * The nav view's derived, comparable form: the guards (no state, or the
     * live index not yet set), one atomic snapshot so action visibility,
     * displayed text, and the progress bar cannot disagree when chunk
     * completions (IO) and button taps (main) race, plus the visible-state
     * signature and every field the notification assembly needs. The
     * START-FOREGROUND PROMOTION and the posting wrapper both consume this
     * (TASK-978 altitude round: a delivery while a nav job is live promotes
     * WITH the nav shape instead of the bare "Processing audio" form), and
     * the signature dedup lives in the POSTING wrapper, so a caller that
     * hands the notification to startForeground is never skipped by dedup.
     */
    private fun deriveChunkNavView(): ChunkNavView? {
        val state = chunkNavState ?: return null
        val snap = state.snapshot()
        if (snap.liveIndex < 0) return null

        val total = snap.totalChunks
        val live = snap.liveIndex
        val viewIndex = snap.viewIndex
        val pinned = snap.pinned
        val chunkText = snap.text?.takeIf { it.isNotBlank() }
            ?: getString(R.string.chunk_nav_empty)

        val navSub = if (pinned) {
            getString(R.string.chunk_nav_pinned_subtext, viewIndex + 1, total, live + 1)
        } else {
            getString(R.string.chunk_nav_live_subtext, live + 1, total)
        }
        val timingText = formatTimingText(latestEtaText, latestDurationSeconds)
        val queueText = if (latestQueuedCount > 0) resources.getQuantityString(R.plurals.queued_count, latestQueuedCount, latestQueuedCount) else ""
        // chunkText is in the signature so a retried chunk's improved text
        // refreshes even while pinned on it.
        val signature = "$viewIndex|$pinned|$live|$queueText|$timingText|$chunkText"
        val subText = joinSubText(navSub, queueText, timingText) ?: navSub
        return ChunkNavView(signature, total, live, viewIndex, pinned, chunkText, subText)
    }

    /** The nav view's Notification, assembled only when something consumes it. */
    private fun assembleChunkNavNotification(view: ChunkNavView): android.app.Notification {
        val (_, total, live, viewIndex, pinned, chunkText, subText) = view
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(chunkText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(chunkText))
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setSilent(true)
            .setSubText(subText)
            .setProgress(total, live + 1, false)

        if (transcriptionStartTime > 0) {
            builder.setWhen(transcriptionStartTime)
            builder.setUsesChronometer(true)
        }

        // Cancel is added FIRST so it stays a fixed anchor — it never moves; only the nav
        // buttons appear and disappear to its right.
        builder.addAction(
            android.R.drawable.ic_menu_close_clear_cancel,
            getString(R.string.action_cancel),
            cancelPendingIntent
        )
        if (viewIndex > 0) {
            builder.addAction(
                android.R.drawable.ic_media_previous,
                getString(R.string.chunk_nav_prev),
                navPrevPendingIntent
            )
        }
        if (pinned && viewIndex < live) {
            builder.addAction(
                android.R.drawable.ic_media_next,
                getString(R.string.chunk_nav_next),
                navNextPendingIntent
            )
        }
        // 'Jump to live' is deliberately not its own button: collapsed notifications cap at 3
        // actions, and pressing Next until the tail already clears the pin (returns to live).

        return builder.build()
    }

    /** The comparable form of the chunk-nav notification (see deriveChunkNavView). */
    private data class ChunkNavView(
        val signature: String,
        val totalChunks: Int,
        val liveIndex: Int,
        val viewIndex: Int,
        val pinned: Boolean,
        val chunkText: String,
        val subText: String,
    )

    override fun onSuccess(
        taskId: String,
        resultText: String,
        isShareRequest: Boolean,
        sourcePackage: String?,
        durationMs: Long,
        confidence: Float?,
        detectedLanguage: String?,
        isPartial: Boolean,
        failedChunkCount: Int,
        streamedWithoutVad: Boolean,
        segments: List<TimedSegment>,
        refinementOutcome: String?,
        repetitionSuspected: Boolean,
    ) {
        // DRAFT-12 (TASK-598 boundary): the Tasker reply carries the same
        // annotated form every other surface delivers on diarized runs.
        val annotatedResult = SubtitleFormatter.annotatedOrStored(resultText, segments)
        // Read before forgetRequester drops the request.
        val request = requesterByTask[taskId]
        val postsResult =
            postsResultNotification(isShareRequest, request?.source, request?.catchup == true)
        val fromVoiceNote = request?.source == SOURCE_VOICE_NOTE
        sendSuccessReply(taskId, annotatedResult)
        forgetRequester(taskId)
        // TASK-1203: hand the progressive preview's id to the result post.
        // Consumed HERE, synchronously inside the run, so the per-task
        // finally's cancel belt (which runs once processRequest returns)
        // can never race this coroutine's later post.
        val progressiveNotificationId = progressivePreviewId
        progressivePreviewId = null
        // Every completed task moves the model-recency source: re-derive the
        // launcher's dynamic share shortcuts. Metadata-only side effect on the
        // service scope (IO), must never reach the result path.
        serviceScope.launch { shareShortcutManager.refresh() }
        // Track the notification job: processQueue()'s finally must NOT stopSelf
        // while it is still pending. It used to be an untracked launch, and for
        // fast single-chunk transcriptions the queue teardown (stopForeground +
        // stopSelf -> onDestroy -> serviceScope.cancel) won the race, killing
        // the result notification before it was ever posted. In the background that
        // read as "the notification vanished and nothing arrived" (TASK-336).
        // TASK-820: the tracking now also spans the non-share auto-save below;
        // the teardown must not kill a save mid-write either.
        launchTracked {
            // TASK-820 (GH #128): the auto-save runs for every completed
            // transcription of the app's own surfaces (the Export
            // setting's promise), not just shares; it used to live
            // inside the share branch, so browse/Tasker/retranscribe
            // origins never saved at all, silently. Deliberately OUT:
            // the Open Transcribe callback bridge (third-party requests
            // must not write into the user's folder) and partial runs on
            // non-share origins. The RESULT NOTIFICATION stays share-only
            // (TASK-688's design); shares also keep saving partials
            // exactly as before.
            val saveResult =
                if (isShareRequest || !isPartial) {
                    saveTranscriptToFileIfEnabled(taskId, resultText, sourcePackage, segments, failedChunkCount,
                        originTimestampMs = request?.originTimestampMs,
                        originDayOnly = request?.originDayOnly ?: false,
                        audioFilePath = request?.filePath)
                } else {
                    TranscriptFileSaver.SaveResult.NotConfigured
                }
            if (saveResult !is TranscriptFileSaver.SaveResult.NotConfigured) {
                logDao.setSaveOutcome(
                    taskId,
                    saveResult.savedFolderOrNull(),
                    saveResult.savedFileNameOrNull(),
                    saveResult.failureOrNull())
                // A non-share failure has no result notification to ride
                // the subtext of: a dedicated one names the reason.
                val failureReason = saveResult.failureOrNull()
                if (!postsResult && failureReason != null) {
                    resultNotificationFactory.postSaveFailure(failureReason)
                }
            }
            if (postsResult) {
                // TASK-598 review F3: auto-copy must deliver the same text
                // the notification's Copy action delivers (the annotated
                // form derived once above, reused by the Tasker reply).
                // Auto-copy stays share-only: an automatic voice note
                // arriving in the background must not overwrite the
                // clipboard unasked.
                val copied = isShareRequest && TranscriptionAutoCopy.maybeCopy(
                    this@InferenceService, preferencesManager, perAppPreferencesManager,
                    annotatedResult, sourcePackage)
                val refinedFrom = refinementOutcome?.takeIf { it != DualRefinementPolicy.NOT_REFINED }
                resultNotificationFactory.postResult(
                    preferencesManager, perAppPreferencesManager,
                    annotatedResult, segments, saveResult,
                    sourcePackage, taskId, confidence, detectedLanguage,
                    isPartial, failedChunkCount,
                    copiedToClipboard = copied,
                    streamedWithoutVad = streamedWithoutVad,
                    // TASK-1339 AC#3c: the notification reads the same persisted
                    // stamp the History card renders from, so the surfaces cannot
                    // diverge (the loaders wrote it during the load).
                    switchedToSibling = logDao.readSiblingStamp(taskId),
                    // TASK-1409 B2-fix (rule 2): the fallback note rides the
                    // same persisted row fact the History card renders.
                    engineFallback = logDao.readEngineFallbackStamp(taskId),
                    refinedFrom = refinedFrom,
                    notRefined = refinementOutcome == DualRefinementPolicy.NOT_REFINED,
                    repetitionSuspected = repetitionSuspected,
                    originTag = "InferenceService",
                    fromVoiceNote = fromVoiceNote,
                    senderName = request?.voiceNoteSender(),
                    notificationId = progressiveNotificationId,
                )
            }
        }
    }

    override fun onError(
        taskId: String,
        errorCode: String,
        errorMessage: String,
        isShareRequest: Boolean,
        isNoModelError: Boolean,
        durationMs: Long,
        isMemoryFailure: Boolean,
        isDecodeError: Boolean,
        noSpeech: Boolean,
        isDownloadOfferError: Boolean,
        isSetAsideError: Boolean,
    ) {
        sendErrorReply(taskId, errorCode, errorMessage)
        forgetRequester(taskId)
        // TASK-1203: the error notification posts on its own id; a failed
        // run's half-grown preview must not linger beside it (the per-task
        // finally repeats this; both are cancel-and-clear, so idempotent).
        cancelProgressiveReading()
        // TASK-307: in-app failures get the same notification as share failures.
        // The Logs row records the error either way, but a user actively waiting on
        // an in-app transcription had no immediate signal unless they expanded the row.
        if (isNoModelError) showNoModelNotification()
        else showErrorNotification(
            // TASK-631: the orchestrator now sends the localized message for
            // every failure path, including the OOM catch (its advice varies
            // with the memory-protection state), so errorMessage is final.
            errorMessage,
            isMemoryFailure = isMemoryFailure,
            noSpeech = noSpeech,
            isDownloadOfferError = isDownloadOfferError,
            // TASK-1409 B2-fix (rule 2): the honest set-aside error opens
            // the Models screen with the open-models action label, never
            // the download-one label an installed pack forbids.
            isSetAsideError = isSetAsideError)
    }

    override fun onTaskIdReassigned(fromTaskId: String, toTaskId: String) {
        // TASK-1409 B2-fix2 (rule C): the engine-fallback rerun landed the
        // session's partial on the OLD row and continues on a NEW one.
        // Follow the rename: the reply record moves (the Tasker/OT reply
        // must fire for the id that will actually deliver) and the
        // in-flight cancel target follows the row the user can now see.
        // The per-task finally still releases the ORIGINAL id (the
        // enqueue-time key), and the new id was never enqueued, so no
        // inFlightTaskIds bookkeeping moves here.
        requesterByTask.remove(fromTaskId)?.let { request ->
            requesterByTask[toTaskId] = request
            Log.i(TAG, "Task id reassigned $fromTaskId -> $toTaskId (fallback rerun)")
        }
        if (currentTaskId == fromTaskId) {
            currentTaskId = toTaskId
        }
    }

    // ---- Broadcast Replies ----

    /**
     * TASK-274(f): the reply sink is PINNED point-to-point. The receiver
     * records the sending package (API 34+); replies go only there, and
     * share-flow requests are never replied to at all (their consumer is the
     * result notification; nothing legitimate listens for share_* taskIds, so
     * a world-visible reply was pure exfiltration surface). A null pin (pre-34
     * device or system-sent broadcast) keeps the historical unpinned reply,
     * which cannot be made worse than it already was.
     */
    private val requesterByTask = java.util.concurrent.ConcurrentHashMap<String, PendingRequest>()
    private fun rememberRequester(request: PendingRequest) {
        // TASK-1335: the ONE remember decision, extracted pure so the test
        // pins its stories without driving the live service. This fires
        // BEFORE the duplicate guard, which is what makes idInFlight the
        // right discriminator: an id the guard will reject still reads
        // in-flight here and keeps its live entry.
        requesterByTask.compute(request.taskId) { _, existing ->
            rememberedRequest(existing, request, request.taskId in inFlightTaskIds)
        }
    }
    private fun forgetRequester(taskId: String) {
        requesterByTask.remove(taskId)
    }

    private fun sendSuccessReply(taskId: String, resultText: String) {
        val request = requesterByTask[taskId]
        if (request?.source in NON_REPLY_SOURCES) return
        val replyIntent = Intent(TaskerRequestReceiver.ACTION_TASKER_REPLY).apply {
            putExtra(TaskerRequestReceiver.EXTRA_TASK_ID, taskId)
            putExtra(TaskerRequestReceiver.EXTRA_STATUS, TaskerRequestReceiver.STATUS_SUCCESS)
            putExtra(TaskerRequestReceiver.EXTRA_RESULT_TEXT, resultText)
            request?.requesterPackage?.let { setPackage(it) }
        }
        sendBroadcast(replyIntent)
    }

    private fun sendErrorReply(taskId: String, errorCode: String, errorMessage: String) {
        val request = requesterByTask[taskId]
        if (request?.source in NON_REPLY_SOURCES) return
        val replyIntent = Intent(TaskerRequestReceiver.ACTION_TASKER_REPLY).apply {
            putExtra(TaskerRequestReceiver.EXTRA_TASK_ID, taskId)
            putExtra(TaskerRequestReceiver.EXTRA_STATUS, TaskerRequestReceiver.STATUS_ERROR)
            putExtra(TaskerRequestReceiver.EXTRA_ERROR_MESSAGE, "$errorCode: $errorMessage")
            request?.requesterPackage?.let { setPackage(it) }
        }
        sendBroadcast(replyIntent)
    }

    // ---- Auto-save to folder (issue #14) ----

    /** @return the auto-save [TranscriptFileSaver.SaveResult] for the result
     *  notification (TASK-722's failure reason and GH #128's destination
     *  folder ride it). */
    private suspend fun saveTranscriptToFileIfEnabled(
        taskId: String,
        text: String,
        sourcePackage: String?,
        segments: List<TimedSegment>,
        failedChunkCount: Int,
        /** TASK-1040: stamps the auto-save filename with the original
         *  message moment when the source carried one. TASK-1316: a
         *  day-only moment stamps the DAY alone, never an invented hour. */
        originTimestampMs: Long? = null,
        originDayOnly: Boolean = false,
        /** GH #223 (TASK-1195): the request's audio path; named after its
         *  stem only when the source-name preference is on AND the path
         *  carries a real display name ([ExportFileNamer.realSourceName]
         *  rejects the app-generated staging shapes). */
        audioFilePath: String? = null,
    ): TranscriptFileSaver.SaveResult {
        return withContext(Dispatchers.IO) {
            // ONE resolution: two reads could pair a fresh signature text
            // with a stale position when a preference edit lands between them.
            val sig = TranscriptSignature.effectiveSpec(
                preferencesManager, getString(R.string.signature_default_text))
            // GH #223: the naming gate rides the same read block; OFF (the
            // default) keeps today's names byte-for-byte.
            val sourceFileName = if (preferencesManager.autoSaveSourceNames.first()) {
                ExportFileNamer.realSourceName(audioFilePath)
            } else null
            // GH #211: the Markdown spec only materializes when the format
            // is MD; specFor reads the summary column only when a summary
            // can reach the file, so TXT saves cost no database read.
            val markdown = MarkdownExport.specFor(this@InferenceService, preferencesManager) {
                logDao.summaryByTaskId(taskId)
            }
            TranscriptFileSaver.saveAuto(
                this@InferenceService,
                preferencesManager.outputFolderUri.first(),
                preferencesManager.transcriptExportFormat.first(),
                text, segments, failedChunkCount, sourcePackage,
                originTimestampMs = originTimestampMs,
                originDayOnly = originDayOnly,
                signature = sig.text,
                signaturePosition = sig.position,
                markdown = markdown,
                sourceFileName = sourceFileName,
            )
        }
    }

    // ---- Notifications ----

    private fun createNotificationChannel() {
        AppNotificationChannel.INFERENCE.create(this)
    }

    private fun createResultNotificationChannel() {
        AppNotificationChannel.TRANSCRIPTION_RESULT.create(this)
    }

    private fun createNotification(
        contentText: String,
        progress: Int = 0,
        maxProgress: Int = 0,
        indeterminate: Boolean = false,
        durationSeconds: Int = 0,
        startTimeMillis: Long = 0,
        bigText: String? = null,
        subText: String? = null
    ): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setSilent(true)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.action_cancel),
                cancelPendingIntent
            )

        // TASK-1037 phase 4: Pause rides the active-session stint's
        // notification (this builder is the pipelined path's; the interim
        // reposts refresh the button from the live tracker). Cancel stays
        // the fixed anchor and Pause is second, within the three-action
        // budget even expanded. The chunk-nav builder deliberately adds no
        // Pause: its Cancel + Prev + Next already fills the budget, and
        // the streaming live view is not a session surface. The
        // isInitialized guard: this builder also runs at onCreate's
        // promotion, where a reflection-driven test instance may not have
        // the seam injected yet; production always has it (Hilt), and the
        // degraded shape is simply no Pause button.
        val pauseTarget = if (::orchestrator.isInitialized) orchestrator.activeSessionTaskId else null
        if (pauseTarget != null) {
            builder.addAction(
                android.R.drawable.ic_media_pause,
                getString(R.string.session_pause_action),
                pausePendingIntent
            )
        }

        if (bigText != null) {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(bigText))
        } else {
            builder.setProgress(maxProgress, progress, indeterminate)
        }

        if (startTimeMillis > 0) {
            builder.setWhen(startTimeMillis)
            builder.setUsesChronometer(true)
        }

        if (subText != null) {
            builder.setSubText(subText)
        } else if (durationSeconds > 0) {
            builder.setSubText(formatProcessingTime(durationSeconds * 1000L))
        }

        return builder.build()
    }

    private fun updateNotification(
        contentText: String,
        durationSeconds: Int = 0,
        startTimeMillis: Long = 0,
        bigText: String? = null,
        subText: String? = null
    ) {
        // postForeground (review round): the interim-text shape IS the
        // single-chunk view the promotion must preserve.
        postForeground(
            createNotification(contentText, durationSeconds = durationSeconds, startTimeMillis = startTimeMillis, bigText = bigText, subText = subText)
        )
    }

    private fun updateNotificationWithProgress(
        contentText: String,
        progress: Int = 0,
        maxProgress: Int = 0,
        indeterminate: Boolean = false,
        durationSeconds: Int = 0,
        startTimeMillis: Long = 0
    ) {
        // postForeground (simplify round): this interim shape is exactly the
        // single-chunk view the promotion must preserve, so it rides the
        // last-shape cache like every other site on the foreground id.
        postForeground(
            createNotification(contentText, progress, maxProgress, indeterminate, durationSeconds, startTimeMillis)
        )
    }

    private fun updateNotificationWithSmoothProgress(
        contentText: String,
        progressPercent: Int,
        etaText: String,
        durationSeconds: Int,
        startTimeMillis: Long,
        queuedCount: Int = 0
    ) {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setSilent(true)
            .setProgress(100, progressPercent, false)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.action_cancel), cancelPendingIntent
            )

        if (startTimeMillis > 0) {
            builder.setWhen(startTimeMillis)
            builder.setUsesChronometer(true)
        }

        val queueText = if (queuedCount > 0) resources.getQuantityString(R.plurals.queued_count, queuedCount, queuedCount) else ""
        val timingText = formatTimingText(etaText, durationSeconds)
        joinSubText(queueText, timingText)?.let { builder.setSubText(it) }

        postForeground(builder.build())
    }

    /**
     * F3 (review round): the LAST shape posted on the foreground id, so the
     * startForeground promotion can re-post it instead of degrading a live
     * single-chunk progress view to the bare "Processing audio" form (which
     * also resets setWhen/chronometer). Cleared at batch end beside the
     * chunk-nav state; a terminal notification replaces the shape anyway.
     */
    @Volatile private var lastForegroundNotification: android.app.Notification? = null

    @Synchronized
    private fun postForeground(notification: android.app.Notification) {
        lastForegroundNotification = notification
        notificationManager.notify(NOTIFICATION_ID, notification)
    }

    private fun updateNotificationQueueHint(queuedCount: Int) {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(resources.getQuantityString(R.plurals.queued_count, queuedCount, queuedCount))
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setSilent(true)
            .setProgress(100, 0, true)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.action_cancel),
                cancelPendingIntent
            )

        postForeground(builder.build())
        Log.i(TAG, "Updated notification with queue hint: $queuedCount queued")
    }

    private fun showErrorNotification(errorMessage: String, isMemoryFailure: Boolean, noSpeech: Boolean, isDownloadOfferError: Boolean = false, isSetAsideError: Boolean = false) {
        // TASK-625: composition lives in ResultNotificationFactory (both error
        // surfaces and the TEST_SPI simulate op share this one builder).
        val notification = resultNotificationFactory.errorNotification(
            errorMessage, isMemoryFailure, noSpeech,
            isDownloadOfferError = isDownloadOfferError,
            isSetAsideError = isSetAsideError)

        val id = ResultNotificationFactory.nextNotificationId()
        notificationManager.notify(id, notification)
        Log.i(TAG, "Showed error notification: $errorMessage (memoryAction=$isMemoryFailure, id=$id)")
    }

    private fun showNoModelNotification() {
        // TASK-328: composition lives in ResultNotificationFactory.
        val notification = resultNotificationFactory.noModelNotification()
        val id = ResultNotificationFactory.nextNotificationId()
        notificationManager.notify(id, notification)
        Log.i(TAG, "Showed no-model notification (id=$id)")
    }

    // ---- Notification Helpers ----


    private val notificationManager by lazy { getSystemService(NotificationManager::class.java) }

    private val cancelPendingIntent by lazy {
        val cancelIntent = Intent(this, InferenceService::class.java).apply {
            action = ACTION_CANCEL
        }
        android.app.PendingIntent.getService(
            this, 0, cancelIntent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
    }

    /**
     * TASK-1037 phase 4: the active-session notification's Pause, the
     * extra-less control form ([navPendingIntent] builds exactly it).
     * Carries no task id on purpose: the handler resolves the live stint,
     * and the button is only built while one exists (the builder's gate).
     */
    private val pausePendingIntent by lazy { navPendingIntent(ACTION_PAUSE_TASK, RC_PAUSE_TASK) }

    private fun navPendingIntent(action: String, requestCode: Int) = android.app.PendingIntent.getService(
        this,
        requestCode,
        Intent(this, InferenceService::class.java).apply { this.action = action },
        android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
    )

    private val navPrevPendingIntent by lazy { navPendingIntent(ACTION_NAV_PREV, RC_NAV_PREV) }
    private val navNextPendingIntent by lazy { navPendingIntent(ACTION_NAV_NEXT, RC_NAV_NEXT) }
}
