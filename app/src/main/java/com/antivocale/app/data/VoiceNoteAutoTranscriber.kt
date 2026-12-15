package com.antivocale.app.data

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import com.antivocale.app.R
import com.antivocale.app.util.SharedAudioHandler
import com.antivocale.app.audio.AudioPreprocessor
import com.antivocale.app.receiver.VoiceNoteIdentityCache
import com.antivocale.app.receiver.VoiceNoteIncomingGate
import com.antivocale.app.receiver.VoiceNoteSenderResolution
import com.antivocale.app.service.AudioRequestIntent
import com.antivocale.app.service.InferenceEnqueue
import com.antivocale.app.service.InferenceService
import com.antivocale.app.service.ResultNotificationFactory
import com.antivocale.app.util.AppNotificationChannel
import com.antivocale.app.util.postBestEffort
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * TASK-272 (maintainer decision 2026-10-13: the automatic form replaces the
 * semi-automatic offer): one detected voice note becomes one enqueued
 * transcription, zero taps. This class owns the whole hop: resolve the
 * FUSE-hidden WhatsApp path through the tree grant into a sandbox copy,
 * label the sender (TASK-821: the copy is readable, so the house duration
 * probe feeds the identity matcher on the same note that is about to be
 * transcribed; the read is part of the transcription hop the Settings
 * copy declares, and the notification race window lives in
 * [VoiceNoteSenderResolution.matchForDetection]), build the share-shaped
 * service request, hand it to [InferenceEnqueue.start] (the ONE enqueue
 * path; a background start here rides the same API 31+ trampoline
 * fallback the enqueue path owns). Failures are logged, not returned:
 * the caller has no retry affordance (that died with the offer), and the
 * next note re-enters the same path.
 */
@Singleton
class VoiceNoteAutoTranscriber @Inject constructor(
    @ApplicationContext private val context: Context,
    private val treeGrant: VoiceNoteTreeGrant,
    private val audioPreprocessor: AudioPreprocessor,
    private val identityCache: VoiceNoteIdentityCache,
    private val duplicateGuard: VoiceNoteDuplicateGuard,
    private val skipLedger: VoiceNoteSkipLedger,
) {
    /** The refused-note summary's builder, built once per process on
     *  first refusal (the factory's init creates its channel; per-post
     *  construction would pay that IPC every time, the TASK-889 lesson). */
    private val notificationFactory by lazy { ResultNotificationFactory(context) }

    /**
     * TASK-832: the caller (the coordinator) passes its LIVE tree URI:
     * zero preference-flow collections per note, and the same source the
     * arming gate drew from (latest-wins; see VoiceNoteTreeGrant.resolve).
     */
    /** TASK-912: enqueue's observable outcome, so a scripted trial (and a
     *  future caller) can tell a dispatched note from a silent no-op.
     *  TASK-1129 review F3: REFUSED is the pre-copy gate's terminal
     *  verdict, kept apart from UNRESOLVABLE's transient shape. TASK-1130:
     *  the grant maps only the terminal policy refusals to Refused
     *  ([SharedAudioHandler.CopyResult.isTerminalPolicyRefusal] owns the
     *  split); everything else arrives as Unresolved, so the consumed-mark
     *  does not drop the note and notification redelivery re-offers it.
     *  A REFUSED outcome also posts the self-replacing refused summary
     *  ([postRefusedNoteSummary]): since 9583026c the gate verdict fires
     *  on real heaps, and without the post an over-ceiling note leaves no
     *  row and no notification (the silent-consume class the folder
     *  worker's summary closed on its own arm). RE-ARM (reviving a
     *  consumed note when the user switches to a streaming-capable
     *  backend) is deliberately NOT here: tracked separately. */
    enum class EnqueueOutcome { ENQUEUED, DEDUPED, UNRESOLVABLE, REFUSED, FAILED, SKIPPED_INCOMING }

    suspend fun enqueue(
        whatsappPath: String,
        detectedAtMs: Long,
        treeUri: String?,
        source: VoiceNoteSource = VoiceNoteSource.WHATSAPP,
        /** TASK-889: the cold-start sweep's flag, suppressing the per-note
         *  result notification (the digest replaces the burst's N posts). */
        catchup: Boolean = false,
        /** TASK-1135: the coordinator's batch-resolved pre-copy gate; null
         *  is a resolved no-gate (the per-note resolution moved out). No
         *  default: every caller declares its gate choice (the silent-null
         *  default let the SPI simulate site drift ungated). */
        preCopyGate: SharedAudioHandler.PreCopyDurationGate?,
        /** TASK-1187: the coordinator's batch-resolved received-only gate
         *  (GH #222). No default for the same reason as [preCopyGate]:
         *  every caller declares its stance, so a site can never silently
         *  drift onto the ungated path. False = the OFF-path invariant
         *  (zero behavior change: the gate branch below is unreachable). */
        incomingOnly: Boolean,
    ): EnqueueOutcome {
        // TASK-842: the completed-row silent dedup. The WhatsApp sources'
        // taskId derives from the note's unique PTT name (see
        // serviceIntent), so "same taskId" IS "same note": a re-delivered
        // note (a redownload, a folder scan) transcribes once, not twice.
        // The watched source's id is ARRIVAL-salted (TASK-1055): the guard
        // still collapses one arrival's stragglers, and a deliberate
        // re-copy is a new row by design (GH #191).
        val taskId = taskIdFor(whatsappPath, source, detectedAtMs)
        if (duplicateGuard.alreadyTranscribed(taskId)) {
            Log.i(TAG, "note already transcribed, deduped: $whatsappPath")
            return EnqueueOutcome.DEDUPED
        }
        // TASK-1187: the skip ledger, BEFORE any new work. The check rides
        // the incomingOnly flag (the OFF path pays nothing and a note the
        // gate skipped while ON transcribes again once the user turns the
        // feature off, which IS the off-behavior contract).
        if (incomingOnly && skipLedger.hasSkipped(taskId)) {
            Log.i(TAG, "note already skipped by the received-only gate: $whatsappPath")
            return EnqueueOutcome.SKIPPED_INCOMING
        }
        // Runs on the coordinator's IO dispatcher; resolve is suspend all
        // the way down (SAF queries + copy), never a blocking bridge.
        val localPath = when (val resolved = treeGrant.resolve(treeUri, whatsappPath, source, preCopyGate)) {
            is VoiceNoteTreeGrant.ResolveOutcome.Resolved -> resolved.path
            VoiceNoteTreeGrant.ResolveOutcome.Refused -> {
                Log.i(TAG, "note refused by the pre-copy policy gate, terminal: $whatsappPath")
                postRefusedNoteSummary()
                return EnqueueOutcome.REFUSED
            }
            VoiceNoteTreeGrant.ResolveOutcome.Unresolved -> {
                Log.i(TAG, "note unresolvable through the grant, skipped: $whatsappPath")
                return EnqueueOutcome.UNRESOLVABLE
            }
        }
        // The source's OWN package: the cache is filtered by exact package,
        // so a notification from the other WhatsApp client can never label
        // this note. TASK-966: the watched-folder source has no originating
        // package (no notifications to mine, by design), so its notes are
        // never labeled and never pay the matcher's 2s race-window wait.
        val senderName =
            if (source.resolvesSenderLabels) {
                VoiceNoteSenderResolution.matchForDetection(
                    identityCache, audioPreprocessor, source.packageName, localPath, detectedAtMs)
            } else {
                null
            }
        // TASK-1187 (GH #222): the received-only gate, ONLY on the toggle's
        // path and only for sources whose sender labels exist (the watched
        // folder has no notifications to gate on). Runs POST-copy because
        // the wide pass's duration probe needs the readable sandbox copy,
        // and AFTER the untouched label pass above: a non-null senderName
        // is already the gate's Incoming answer, and the wide read-only
        // pass below never marks consumed.
        if (incomingOnly && source.resolvesSenderLabels) {
            when (VoiceNoteIncomingGate.evaluate(
                    identityCache, audioPreprocessor, source.packageName, localPath,
                    detectedAtMs, senderName, catchup)) {
                VoiceNoteIncomingGate.Verdict.Incoming -> {}
                VoiceNoteIncomingGate.Verdict.Blind ->
                    // Documented fail-open: a miss with missing evidence is
                    // not evidence of outgoing (process death, a recent
                    // listener rebind, the catch-up sweep).
                    Log.i(TAG, "received-only gate blind, transcribing: $whatsappPath")
                VoiceNoteIncomingGate.Verdict.SightedSkip -> {
                    recordSkip(taskId, source, whatsappPath, localPath)
                    return EnqueueOutcome.SKIPPED_INCOMING
                }
            }
        }
        // TASK-842 (review F4): the content hash rides the auto row too,
        // so a later manual share of the SAME note matches it in the
        // interactive dialog (the row is otherwise invisible to the guard:
        // null hashes never match by construction). The file is local and
        // small; hashing here on the coordinator's IO dispatcher is safe.
        val contentHash = VoiceNoteDuplicateGuard.hashOf(localPath)
        return when (val outcome = InferenceEnqueue.start(
            context, serviceIntent(localPath, whatsappPath, senderName, contentHash, source, catchup,
                // TASK-1040: the detection stamp IS the note's original
                // moment (live arrival time; the file mtime for scans).
                originTimestampMs = detectedAtMs,
                // TASK-1055: explicit on purpose (no default): the guard
                // above and this intent must key the SAME arrival-salted
                // id, or the guard queries an id no row ever carries (the
                // code-review catch on the 0L default).
                detectedAtMs = detectedAtMs))) {
            InferenceEnqueue.Outcome.Started,
            InferenceEnqueue.Outcome.FallbackNotificationPosted -> {
                Log.i(TAG, "voice note auto-enqueued: $localPath")
                EnqueueOutcome.ENQUEUED
            }
            is InferenceEnqueue.Outcome.Failed -> {
                Log.e(TAG, "voice note enqueue failed", outcome.exception)
                EnqueueOutcome.FAILED
            }
        }
    }

    /**
     * TASK-1187: one skip's full terminal bookkeeping. The LEDGER owns
     * the durable trace (the entry and the per-source counter, recorded
     * under one lock; an un-recorded skip would let a redelivery
     * transcribe the outgoing note, the exact wrist noise this feature
     * removes); the sandbox reclaim rides the shared_audio sweep's own
     * helper (a failure parks the file for that 24h sweep, invisible).
     * No row, no notification: the only trace is this log line and the
     * Settings-page counter.
     */
    private suspend fun recordSkip(
        taskId: String,
        source: VoiceNoteSource,
        whatsappPath: String,
        localPath: String,
    ) {
        skipLedger.record(taskId, source)
        val deleted = SharedAudioHandler.deleteStagedCopy(localPath)
        Log.i(
            TAG,
            "received-only gate skipped the user's own note (sandbox deleted=$deleted): $whatsappPath")
    }

    /**
     * The share-shaped request (the offer receiver's contract, moved here
     * when that receiver was removed): request type audio, the LOCAL path,
     * the note-derived task id, the voice-note source so History rows and
     * the result notification can tell the origin apart, and the resolved
     * sender so the row lands in the sender's History group.
     */
    internal fun serviceIntent(
        localPath: String,
        whatsappPath: String,
        senderName: String? = null,
        contentHash: String? = null,
        source: VoiceNoteSource = VoiceNoteSource.WHATSAPP,
        catchup: Boolean = false,
        originTimestampMs: Long? = null,
        detectedAtMs: Long,
    ): Intent =
        // TASK-776: the shared audio-request factory; the taskId stays
        // local because the PTT-name derivation is this transcriber's
        // dedup contract.
        AudioRequestIntent.make(
            context,
            InferenceService.SOURCE_VOICE_NOTE,
            // PTT names are unique per note, so the id cannot collide
            // across a burst the way a millisecond timestamp can
            // (review F2: the service drops duplicate taskIds) and a
            // re-resolved note keeps its id. The watched source salts on
            // the arrival bucket (TASK-1055), same math as the detector.
            taskIdFor(whatsappPath, source, detectedAtMs),
            localPath,
            sourcePackage = source.packageName,
            senderName = senderName,
            contentHash = contentHash,
            catchup = catchup,
            originTimestampMs = originTimestampMs)

    /**
     * TASK-776 review F2: ONE derivation (the enqueue-side dedup check and
     * the service intent must key the same id, or a WhatsApp redelivery
     * double-runs with no error anywhere). The source namespace keeps the
     * two clients' independent PTT counters apart (empty for WhatsApp, so
     * existing ids are unchanged).
     *
     * TASK-897: the name is CANONICALIZED first (decorations like the
     * redownload suffix collapse onto the original): a redelivered twin
     * enqueues with the SAME id as its original, so the duplicate guard
     * absorbs it instead of double-transcribing. Undecorated names
     * rebuild to themselves byte-identically, so every existing row's id
     * is unchanged.
     *
     * TASK-1055: the watched source keys on the ARRIVAL, not the path
     * alone: a deliberate re-copy of the same filename is a new
     * recording (the deleting reporter's exact ask), while one arrival's
     * double events still collapse (the detector's moving-window filter
     * emits once per arrival; this id only ever sees that one emission).
     * The two layers share the WINDOW constant, not the mechanism. The
     * WhatsApp sources keep the pure path key: their PTT names are
     * unique per note, and a redelivery re-dedups.
     */
    private fun taskIdFor(whatsappPath: String, source: VoiceNoteSource, detectedAtMs: Long): String {
        val base = "voicenote_${source.idNamespace}" +
            VoiceNoteFilter.canonicalNoteName(whatsappPath.substringAfterLast('/'))
        return if (source.usesPttLayout) base
        else base + "_" + VoiceNoteFilter.watchedArrivalSalt(detectedAtMs).toString(36)
    }

    /**
     * The visible trace for a terminally refused note, in the folder
     * worker's summary shape (ScheduledFolderWorker.postRefusedFilesSummary:
     * the alertNotification builder, the INTERRUPTED_RUNS channel, the
     * guarded post, one self-replacing fixed id). One post per refusal
     * event: the id self-replaces, so a burst of refusals leaves one
     * live summary for the last event. The BODY is the note arm's own
     * string (voice_note_refused_note), not the folder twin's plurals:
     * the folder wording names a feature a WhatsApp-only user never
     * enabled, sending them to inspect a folder watch they do not use. Not
     * suppressed on the catch-up sweep: the burst digest covers QUEUED
     * notes only, and a refused note has no other trace (no row, and the
     * consumed notification-mark never re-delivers it). Best effort: the
     * failure logs, never throws into the collector.
     */
    internal fun postRefusedNoteSummary() {
        postBestEffort(context, AppNotificationChannel.INTERRUPTED_RUNS,
            REFUSED_SUMMARY_NOTIFICATION_ID, TAG) {
            notificationFactory.alertNotification(
                title = context.getString(R.string.voice_note_detection_title),
                text = context.getString(R.string.voice_note_refused_note),
                priority = NotificationCompat.PRIORITY_DEFAULT,
                channel = AppNotificationChannel.INTERRUPTED_RUNS,
            )
        }
    }

    companion object {
        private const val TAG = "VoiceNoteAuto"

        /**
         * The refused-note summary's fixed id (2507, the sibling of the
         * folder worker's 2506 in the documented free headroom; see
         * ResultNotificationFactory's reserved-range table). Self-
         * replacing: one live summary at a time, re-posted per refusal
         * event. A SEPARATE slot from the worker's on purpose: the two
         * arms count different events, and a shared id would have one
         * arm's count silently overwrite the other's.
         */
        const val REFUSED_SUMMARY_NOTIFICATION_ID = 2507
    }
}
