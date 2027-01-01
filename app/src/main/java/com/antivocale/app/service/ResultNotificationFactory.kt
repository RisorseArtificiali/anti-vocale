package com.antivocale.app.service

import com.antivocale.app.data.PerAppPreferencesManager
import com.antivocale.app.data.prefsOrDefault
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.transcription.TimedSegment
import com.antivocale.app.util.SubtitleFormatter
import com.antivocale.app.util.TranscriptFileSaver
import androidx.core.app.NotificationManagerCompat
import android.util.Log
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.antivocale.app.MainActivity
import com.antivocale.app.R
import com.antivocale.app.data.AppNotificationPreferences
import com.antivocale.app.receiver.NotificationActionReceiver
import com.antivocale.app.receiver.TaskerRequestReceiver
import com.antivocale.app.util.AppInfoUtils
import com.antivocale.app.transcription.TranscriptionOrchestrator
import com.antivocale.app.util.TranscriptSignature
import com.antivocale.app.util.AppNotificationChannel
import com.antivocale.app.util.LanguageNames
import com.antivocale.app.ui.AppNavigation
import com.antivocale.app.ui.BubbleActivity
import com.antivocale.app.ui.ReadingMode
import com.antivocale.app.ui.TranscriptSheetActivity
import kotlinx.coroutines.flow.first
import java.util.concurrent.atomic.AtomicInteger

/** Everything needed to (re)build one result notification (TASK-327). */
data class ResultNotificationSpec(
    val transcriptionText: String,
    /** TASK-647: resolved signature for the EXIT surfaces (copy/share
     *  actions). Blank = feature off (the raw text goes out unchanged);
     *  the body and the nav intents always carry the raw transcript. */
    val signatureText: String = "",
    val signaturePosition: String = "append",
    val taskId: String?,
    val sourcePackage: String?,
    val confidence: Float?,
    val detectedLanguage: String?,
    val isPartial: Boolean = false,
    val failedChunkCount: Int = 0,
    val pageIndex: Int = 0,
    val notificationId: Int,
    /** TASK-385: the clipboard was silently modified; surfaced in subText instead of a toast-only signal. */
    val copiedToClipboard: Boolean = false,
    /** TASK-450: the request was streamed without silence stripping after the
     *  VAD path would have refused it (device memory ceiling); said in subText. */
    val streamedWithoutVad: Boolean = false,
    /** TASK-1339 AC#3c: the chosen model was damaged and a sibling served
     *  instead (the switchedToSibling class); said in subText with the same
     *  localized line the History card renders, so the two surfaces cannot
     *  name different outcomes. */
    val switchedToSibling: Boolean = false,
    /** TASK-1409 B2-fix (rule 2): the delivered text came from a fallback
     *  engine (the row's engineFallbackFrom); the subText says so beside
     *  the sibling mark, the same one-string discipline. */
    val engineFallback: Boolean = false,
    /** GH #43: the fast backend a two-pass run refined (display name), or
     *  the sentinel NOT_REFINED when the first pass shipped unrefined. */
    val refinedFrom: String? = null,
    /** GH #43 sentinel for [refinedFrom]: delivered unrefined (F4/F5). */
    val notRefined: Boolean = false,
    /** TASK-583 (GH #110): the delivered single-model transcript matched the
     *  repetition-loop detector; said in subText, leading it. */
    val repetitionSuspected: Boolean = false,
    /** TASK-722: the auto-save failure reason when the export could not be
     *  written; null when saved, not configured, or the run predates it. */
    val saveFailureReason: String? = null,
    /** GH #128: the display name of the SAF folder the export landed in;
     *  success says WHERE, so a twin-folder mismatch reads right here. */
    val savedFolderName: String? = null,
    /** TASK-798: the provider's name for the written document; the
     *  notification names the exact file so a user can search for it. */
    val savedFileName: String? = null,
    val firstPostedAt: Long = System.currentTimeMillis(),
    /** True when rebuilding after a prev/next tap: suppresses re-alerting. */
    val repost: Boolean = false,
    /** An automatic voice note: nobody shared it, so the subText leads with
     *  where it came from (the client's name, plus the sender when the
     *  identity match labeled it). Shares already name the app on their
     *  Send-to action. */
    val fromVoiceNote: Boolean = false,
    /** The matched sender (TASK-736/821); null when unlabeled (no guess). */
    val senderName: String? = null,
)

/**
 * The single builder for completed-transcription result notifications
 * (TASK-327). Extracted from the two previously duplicated
 * showResultNotification implementations (InferenceService and
 * TranscriptionNotificationListener); both now delegate here.
 *
 * Synchronous by design: callers fetch [AppNotificationPreferences] (a suspend
 * DataStore read) on their own scheduler and pass the value in, so this class
 * stays trivially testable.
 *
 * Also owns the process-wide notification-id allocator: every post in both
 * delegating classes (result, error, no-model) draws from [nextNotificationId],
 * replacing the two per-class counters that both seeded at 1002 and could
 * collide. Ids are unique within a process lifetime only; after process death
 * the sequence restarts at [RESULT_NOTIFICATION_ID_BASE] (TASK-329). The
 * companion also hosts [bandedNotificationId], the derivation every per-key
 * producer below the base uses to stay out of the allocator's range.
 */
class ResultNotificationFactory(private val context: Context) {

    init {
        // Idempotent; the receiver path can run in a fresh process where no
        // service ever created the channel.
        AppNotificationChannel.TRANSCRIPTION_RESULT.create(context)
    }

    fun noModelNotification(): Notification {
        // TASK-328: the no-model notification, ONE builder (was a line-for-line
        // pair in InferenceService and TranscriptionNotificationListener).
        return NotificationCompat.Builder(context, AppNotificationChannel.TRANSCRIPTION_RESULT.id)
            .setContentTitle(context.getString(R.string.notification_no_model_title))
            .setContentText(context.getString(R.string.notification_no_model_message))
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(modelsTabPendingIntent())
            .setAutoCancel(true)
            .addAction(
                android.R.drawable.ic_menu_set_as,
                context.getString(R.string.notification_no_model_action),
                modelsTabPendingIntent()
            )
            .build()
    }

    /**
     * TASK-625: the transcription-failure error notification, shared by both
     * error surfaces (InferenceService and TranscriptionNotificationListener)
     * and by the debug TEST_SPI simulate op. With [memoryAction] the content
     * intent and an action button deep-link to the memory-protection settings
     * row; the request codes mirror the services' launch band (same intent
     * shapes must stay one PendingIntent).
     */
    fun errorNotification(
        errorMessage: String,
        memoryAction: Boolean,
        noSpeech: Boolean = false,
        /** TASK-1409 B1: the TinyASR download-offer shape: the action (and
         *  the content intent) open the Models screen, where the offered
         *  pack's card sits. No download is ever automatic. */
        isDownloadOfferError: Boolean = false,
        /** TASK-1409 B2-fix (rule 2): the honest set-aside error. Same
         *  Models routing as the download offer, but the action label
         *  never says "download": the pack is INSTALLED, and the retry
         *  affordance lives on its card there. */
        isSetAsideError: Boolean = false,
    ): Notification {
        val launch = when {
            isDownloadOfferError || isSetAsideError -> modelsTabPendingIntent()
            memoryAction -> settingsRowPendingIntent(AppNavigation.ROW_KEY_MEMORY_PROTECTION)
            else -> plainLaunchPendingIntent()
        }
        val builder = NotificationCompat.Builder(context, AppNotificationChannel.TRANSCRIPTION_RESULT.id)
            // TASK-1105: the honest title rides the classification boolean,
            // the same seam the memory action uses, not a resource id.
            .setContentTitle(context.getString(
                if (noSpeech) R.string.no_speech_detected_title else R.string.transcription_failed))
            .setContentText(errorMessage)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(launch)
            .setAutoCancel(true)
        if (memoryAction) {
            builder.addAction(
                android.R.drawable.ic_menu_set_as,
                context.getString(R.string.error_open_memory_protection_setting),
                launch
            )
        }
        if (isDownloadOfferError) {
            builder.addAction(
                android.R.drawable.ic_menu_save,
                context.getString(R.string.error_action_download_pack),
                launch
            )
        }
        if (isSetAsideError) {
            builder.addAction(
                android.R.drawable.ic_menu_manage,
                context.getString(R.string.error_action_open_models),
                launch
            )
        }
        return builder.build()
    }

    /**
     * TASK-640: a plain alert on the result channel (title, text,
     * app-launch content intent). The quarantine notice and any future
     * one-shot alerts compose here instead of hand-rolling builders outside
     * the service layer; [priority] and [channel] default to the
     * high-importance result channel, the quiet-summary variants override
     * both.
     */
    fun alertNotification(
        title: String,
        text: String,
        priority: Int = NotificationCompat.PRIORITY_HIGH,
        channel: AppNotificationChannel = AppNotificationChannel.TRANSCRIPTION_RESULT,
        /** TASK-889: set on builders whose id re-posts in place (the
         *  catch-up digest's settle update); the first post sounds, the
         *  update must not. */
        onlyAlertOnce: Boolean = false,
        /** TASK-963 follow-up: callers whose notice is ABOUT a screen land
         *  there instead of a plain launch (the wiped-imports outcomes open
         *  the Models tab, where the dangling/recovered card lives; a tap
         *  that consumes the notice and lands nowhere loses the message;
         *  the transitional in-progress arm passes it too). */
        contentIntent: PendingIntent? = null,
    ): Notification =
        NotificationCompat.Builder(context, channel.id)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setPriority(priority)
            .setContentIntent(contentIntent ?: plainLaunchPendingIntent())
            .setOnlyAlertOnce(onlyAlertOnce)
            .setAutoCancel(true)
            .build()

    /** The resolved subtext line for [saveOutcomeMessage]'s result. */
    fun saveOutcomeLine(message: SaveOutcomeMessage?): String? =
        saveOutcomeLineSpec(message)?.let { (res, args) -> context.getString(res, *args) }

    /**
     * TASK-684 (GH #109): the quiet summary for the GENERIC interrupted
     * class (rows closed by the sweep that the classifier could not name a
     * cause for). No retry action (unlike the suspended class there is no
     * proven file to re-run), no battery link: this is the honest "your run
     * did not finish" the reporter was missing, one notification for the
     * whole batch, count and History pointer in BOTH arms. Its own
     * IMPORTANCE_DEFAULT channel: a step quieter than the proven
     * suspension's heads-up, and independently toggleable at the system
     * level. Channel created here so every post site is covered (the
     * lazy-create pattern the other channels use).
     */
    fun interruptedRunsNotification(count: Int, oom: Boolean): Notification {
        AppNotificationChannel.INTERRUPTED_RUNS.create(context)
        val textRes = if (oom) R.plurals.interrupted_runs_oom_text else R.plurals.interrupted_runs_text
        return alertNotification(
            title = context.getString(R.string.interrupted_runs_title),
            text = context.resources.getQuantityString(textRes, count, count),
            priority = NotificationCompat.PRIORITY_DEFAULT,
            channel = AppNotificationChannel.INTERRUPTED_RUNS,
        )
    }

    /**
     * TASK-889: the cold-start catch-up burst's ONE digest (the sweep's N
     * per-note SUCCESS notifications are suppressed; this replaces them).
     * Posted at sweep time, in place-updated once if the settle round
     * recovers more (same id); the count is what the sweep rounds FOUND
     * (the enqueue-side dedup can still drop a redelivered twin), and the
     * wording promises History, not per-note notifications. Same channel
     * and register as the interrupted-runs summary (the batch-summary
     * family, one step below the result channel's heads-up).
     */
    fun catchUpDigestNotification(count: Int): Notification {
        AppNotificationChannel.INTERRUPTED_RUNS.create(context)
        return alertNotification(
            title = context.getString(R.string.catchup_digest_title),
            text = context.resources.getQuantityString(R.plurals.catchup_digest_text, count, count),
            priority = NotificationCompat.PRIORITY_DEFAULT,
            channel = AppNotificationChannel.INTERRUPTED_RUNS,
            // The settle round re-posts the same id with a grown count;
            // only the first post may sound.
            onlyAlertOnce = true,
        )
    }

    /**
     * TASK-684 (GH #109): the OEM-freezer suspension outcome. The honest
     * message (already localized, duration included) plus the two one-tap
     * remedies: re-run the same audio (a broadcast the
     * [NotificationActionReceiver] re-enqueues through [InferenceEnqueue])
     * and the battery-exemption deep link (the 1.11-prep guidance, the same
     * system dialog the Settings card opens). Two actions, inside the
     * three-button shade cap.
     */
    fun suspensionNotification(
        text: String,
        rerunTaskId: String,
        filePath: String?,
        prompt: String?,
        sourcePackage: String?,
        retryFileAlive: Boolean = true,
        /** TASK-736: the original row's sender, so the re-run's row keeps the label. */
        senderName: String? = null,
    ): Notification {
        val rerunIntent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = NotificationActionReceiver.ACTION_RERUN_SUSPENDED
            putExtra(TaskerRequestReceiver.EXTRA_FILE_PATH, filePath)
            putExtra(TaskerRequestReceiver.EXTRA_PROMPT, prompt ?: "")
            sourcePackage?.let { putExtra(NotificationActionReceiver.EXTRA_SOURCE_PACKAGE, it) }
            senderName?.let { putExtra(InferenceService.EXTRA_SENDER_NAME, it) }
            // Diagnostic only: the re-run mints its own task id.
            putExtra(NotificationActionReceiver.EXTRA_TASK_ID, rerunTaskId)
        }
        val rerun = PendingIntent.getBroadcast(
            context, RC_SUSPENSION_RERUN, rerunIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, AppNotificationChannel.TRANSCRIPTION_RESULT.id)
            .setContentTitle(context.getString(R.string.suspension_notification_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(plainLaunchPendingIntent())
            .setAutoCancel(true)
            // TASK-684 review: the Retry action only when the source file
            // survived (shared_audio's 24h cleanup runs before this sweep;
            // a doomed Retry would toast "file not found" on every tap).
            .apply {
                if (retryFileAlive) {
                    addAction(
                        android.R.drawable.ic_media_play,
                        context.getString(R.string.retranscribe),
                        rerun
                    )
                }
            }
            .addAction(
                android.R.drawable.ic_menu_manage,
                context.getString(R.string.battery_exemption_action),
                batteryExemptionPendingIntent()
            )
            .build()
    }

    /**
     * TASK-1409 B2-fix (rule 3): the TinyASR-attributed interruption
     * (the cold-start sweep closed the run with the crash's own cause).
     * The same two-remedy shape as [suspensionNotification] with the
     * crash's own title and the Models deep link as the second action
     * (the pack card with the retry affordance lives there).
     */
    fun tinyasrCrashNotification(
        text: String,
        rerunTaskId: String,
        filePath: String?,
        prompt: String?,
        sourcePackage: String?,
        senderName: String? = null,
        retryFileAlive: Boolean = true,
    ): Notification {
        val rerunIntent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = NotificationActionReceiver.ACTION_RERUN_SUSPENDED
            putExtra(TaskerRequestReceiver.EXTRA_FILE_PATH, filePath)
            putExtra(TaskerRequestReceiver.EXTRA_PROMPT, prompt ?: "")
            sourcePackage?.let { putExtra(NotificationActionReceiver.EXTRA_SOURCE_PACKAGE, it) }
            senderName?.let { putExtra(InferenceService.EXTRA_SENDER_NAME, it) }
            putExtra(NotificationActionReceiver.EXTRA_TASK_ID, rerunTaskId)
        }
        // /simplify round: the crash family needs its OWN request code
        // (sharing RC_SUSPENSION_RERUN with FLAG_UPDATE_CURRENT let a live
        // suspension notification and a crash notification clobber each
        // other's rerun extras when one sweep posts both).
        val rerun = PendingIntent.getBroadcast(
            context, RC_TINYASR_CRASH_RERUN, rerunIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, AppNotificationChannel.TRANSCRIPTION_RESULT.id)
            .setContentTitle(context.getString(R.string.tinyasr_crash_notification_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(modelsTabPendingIntent())
            .setAutoCancel(true)
            .apply {
                if (retryFileAlive) {
                    addAction(
                        android.R.drawable.ic_media_play,
                        context.getString(R.string.retranscribe),
                        rerun
                    )
                }
            }
            .addAction(
                android.R.drawable.ic_menu_manage,
                context.getString(R.string.error_action_open_models),
                modelsTabPendingIntent()
            )
            .build()
    }

    /**
     * TASK-1037 (GH #190) phase 3: the parked session's notice, "Paused at X
     * of Y". One session paused renders the position with a Resume action;
     * several paused render the count (the table itself decides; see
     * [PausedSessionNotifier]). [causeLine] and [batteryLink] carry the
     * system-pause verdict when the park came from a process death: the
     * freezer class names its cause (the localized suspension text, reused)
     * and keeps the battery-exemption deep link of the suspension
     * notification.
     */
    fun pausedSessionNotification(
        positionText: String,
        causeLine: String?,
        resumeTaskId: String?,
        batteryLink: Boolean,
    ): Notification {
        val body = if (causeLine.isNullOrBlank()) positionText
        else "$positionText\n$causeLine"
        val builder = NotificationCompat.Builder(context, AppNotificationChannel.TRANSCRIPTION_RESULT.id)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(positionText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setSmallIcon(android.R.drawable.ic_media_pause)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(plainLaunchPendingIntent())
            .setAutoCancel(true)
        if (resumeTaskId != null) {
            val resumeIntent = Intent(context, NotificationActionReceiver::class.java).apply {
                action = NotificationActionReceiver.ACTION_RESUME_SESSION
                putExtra(TaskerRequestReceiver.EXTRA_TASK_ID, resumeTaskId)
            }
            builder.addAction(
                android.R.drawable.ic_media_play,
                context.getString(R.string.session_resume_action),
                PendingIntent.getBroadcast(
                    context, RC_SESSION_RESUME, resumeIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE),
            )
        }
        if (batteryLink) {
            builder.addAction(
                android.R.drawable.ic_menu_manage,
                context.getString(R.string.battery_exemption_action),
                batteryExemptionPendingIntent(),
            )
        }
        return builder.build()
    }

    /**
     * The battery-exemption deep link, ONE construction (the simplify
     * round: the suspension notification and the paused notification built
     * identical copies; same intent shape stays one PendingIntent record,
     * the TASK-625 rule this class documents).
     */
    private fun batteryExemptionPendingIntent(): PendingIntent = PendingIntent.getActivity(
        context, RC_SUSPENSION_BATTERY,
        Intent(
            android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            android.net.Uri.parse("package:" + context.packageName)),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** The plain app launch both error surfaces default to. */
    private fun plainLaunchPendingIntent(): PendingIntent = PendingIntent.getActivity(
        context, RC_ERROR_LAUNCH_DEFAULT,
        Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    /** The Models-tab landing intent, ONE construction for every notice
     *  whose copy names that screen (the no-model notification, the
     *  TASK-963 wiped-imports arms): same intent shape stays one
     *  PendingIntent record (the TASK-625 rule this class documents). */
    fun modelsTabPendingIntent(): PendingIntent = PendingIntent.getActivity(
        context, RC_LAUNCH_MODEL_TAB,
        Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .putExtra(MainActivity.EXTRA_NAVIGATE_TO_MODEL_TAB, true),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    /**
     * TASK-625: the settings-row deep link. In-app handoff (the live activity
     * receives the extra via onNewIntent), not a task clear.
     */
    fun settingsRowPendingIntent(rowKey: String): PendingIntent = PendingIntent.getActivity(
        context, RC_ERROR_LAUNCH_SETTINGS_ROW,
        Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_NAVIGATE_TO_SETTINGS_ROW, rowKey),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    /**
     * TASK-757: the ONE owner of the completed-run posting. Both service
     * routes (InferenceService and the TranscriptionNotificationListener
     * worker fallback) called verbatim copies of this body; every new
     * status fact meant editing two signatures and two spec blocks. The
     * signature spec resolves ONCE here (the twins each resolved it twice,
     * which could pair a fresh text with a stale position).
     *
     * [originTag] preserves the caller's historical log tag so device-trial
     * logcat greps keep matching.
     */
    suspend fun postResult(
        preferencesManager: PreferencesManager,
        perAppPreferencesManager: PerAppPreferencesManager,
        annotatedTranscript: String,
        segments: List<TimedSegment>,
        saveResult: TranscriptFileSaver.SaveResult,
        sourcePackage: String?,
        taskId: String,
        confidence: Float?,
        detectedLanguage: String?,
        isPartial: Boolean,
        failedChunkCount: Int,
        copiedToClipboard: Boolean,
        streamedWithoutVad: Boolean,
        switchedToSibling: Boolean = false,
        engineFallback: Boolean = false,
        refinedFrom: String?,
        notRefined: Boolean,
        repetitionSuspected: Boolean,
        originTag: String,
        fromVoiceNote: Boolean = false,
        senderName: String? = null,
        /**
         * TASK-1203: the id a progressive interim already posted on (the
         * service pre-allocated it from the same allocator at the first
         * multi-chunk preview). Null (every other caller) allocates as
         * before; the pre-allocated handoff makes the final notification
         * replace the growing preview in place, one shade slot end to end.
         */
        notificationId: Int? = null,
    ) {
        // TASK-598 F5 + TASK-757 review: the caller passes the ALREADY
        // annotated form (it derives it for the auto-copy arm); re-running
        // annotatedOrStored on it degraded polished diarized runs back to
        // the pre-polish cue wording, violating the 598 contract that
        // copy, share, and the notification body share one derivation.
        val text = annotatedTranscript
        val prefs = perAppPreferencesManager.prefsOrDefault(sourcePackage)
        val sig = TranscriptSignature.effectiveSpec(
            preferencesManager, context.getString(R.string.signature_default_text))
        // TASK-1200: the reading-mode routing resolves at post time (the
        // sheet only exists for a task the row will name).
        val readingMode = ReadingMode.fromName(preferencesManager.readingMode.first())
        val id = notificationId ?: nextNotificationId()
        val spec = ResultNotificationSpec(
            transcriptionText = text,
            signatureText = sig.text,
            signaturePosition = sig.position,
            taskId = taskId,
            sourcePackage = sourcePackage,
            confidence = confidence,
            detectedLanguage = detectedLanguage,
            isPartial = isPartial,
            failedChunkCount = failedChunkCount,
            notificationId = id,
            copiedToClipboard = copiedToClipboard,
            streamedWithoutVad = streamedWithoutVad,
            switchedToSibling = switchedToSibling,
            engineFallback = engineFallback,
            refinedFrom = refinedFrom,
            notRefined = notRefined,
            repetitionSuspected = repetitionSuspected,
            saveFailureReason = saveResult.failureOrNull(),
            savedFolderName = saveResult.savedFolderOrNull(),
            savedFileName = saveResult.savedFileNameOrNull(),
            firstPostedAt = System.currentTimeMillis(),
            fromVoiceNote = fromVoiceNote,
            senderName = senderName,
        )
        postIfPermitted(id, build(spec, prefs, readingMode))
        Log.i(originTag, "Showed result notification (${text.length} chars), source=$sourcePackage, showShare=${prefs.showShareAction} (id=$id)")
    }

    /**
     * TASK-1203: posts one progressive-reading interim on [id] (the SAME id
     * the completed result will re-post, so the system replaces the growing
     * preview with the final text instead of stacking a second slot). The
     * caller owns the cadence (one post per completed chunk, never per
     * token) and the id's lifetime (cancel it when no result will follow).
     *
     * [readingMode] must not be NOTIFICATION: the plain mode keeps today's
     * behavior (the interim PROCESSING notification only, no preview).
     */
    fun postProgressiveReading(
        id: Int,
        readingMode: ReadingMode,
        partialText: String,
        taskId: String,
        senderName: String?,
        sourcePackage: String?,
        completedChunks: Int,
        totalChunks: Int,
        firstPostedAt: Long,
        cancelIntent: PendingIntent,
    ) {
        postIfPermitted(id, progressiveReadingNotification(
            readingMode, partialText, taskId, senderName, sourcePackage,
            completedChunks, totalChunks, firstPostedAt, cancelIntent))
        Log.i(TAG, "Progressive reading preview: chunk $completedChunks/$totalChunks, ${partialText.length} chars (id=$id, mode=$readingMode)")
    }

    /**
     * TASK-1203: the progressive interim's builder. The two reading modes
     * preview the same accumulated text: SHEET as BigTextStyle (readable
     * expanded in the shade), BUBBLE as the conversation skin's single
     * message (each chunk re-post grows the preview the bubble shows).
     * Every post is silent and alert-once (progress must not ring per
     * chunk); the completed result keeps its own first-post alert. The
     * preview shows the TAIL of the accumulated text capped at
     * [INTERIM_PREVIEW_CHAR_LIMIT]: the newest words are the changing
     * content, so a saturated head would read as frozen, while any run
     * short enough to fit shows its whole text.
     *
     * The bubble message's OWN timestamp is the post time, deliberately
     * unlike [ResultNotificationSpec.firstPostedAt] (and setWhen): a
     * growing preview whose message time ticks forward reads live, while a
     * frozen run-start time reads stale; the result's static message keeps
     * firstPostedAt as before.
     *
     * Not [android.app.Notification.FLAG_ONGOING] and not auto-cancel: a
     * swipe mid-run may be overridden by the next chunk's post (the text
     * grew), but a process death mid-run (the OEM-freezer class this app
     * documents) must never leave an undismissable notification behind.
     * The same death class is why the interim carries
     * [INTERIM_STALE_TIMEOUT_MS]: no finally ever runs for a killed
     * process, so the timeout is the one backstop that retires an
     * abandoned preview without a sweep. Every chunk post resets it (a
     * re-post restarts the clock), and the completed result replaces the
     * interim long before it can fire on a live run; the bound comfortably
     * exceeds the longest legal transcription (the 2h streaming ceiling).
     */
    fun progressiveReadingNotification(
        readingMode: ReadingMode,
        partialText: String,
        taskId: String,
        senderName: String?,
        sourcePackage: String?,
        completedChunks: Int,
        totalChunks: Int,
        firstPostedAt: Long,
        cancelIntent: PendingIntent,
    ): Notification {
        val preview = tailPreview(partialText)
        val builder = NotificationCompat.Builder(context, AppNotificationChannel.TRANSCRIPTION_RESULT.id)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(preview)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setWhen(firstPostedAt)
            .setSubText(context.getString(R.string.chunk_nav_live_subtext, completedChunks, totalChunks))
            .setContentIntent(buildLaunchPendingIntent(taskId,
                if (readingMode == ReadingMode.BUBBLE) ReadingMode.SHEET else readingMode))
            .setTimeoutAfter(INTERIM_STALE_TIMEOUT_MS)
        if (readingMode == ReadingMode.BUBBLE) {
            applyConversationSkin(builder, taskId, senderName, sourcePackage, preview, System.currentTimeMillis())
        } else {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(preview))
        }
        builder.addAction(
            android.R.drawable.ic_menu_close_clear_cancel,
            context.getString(R.string.action_cancel),
            cancelIntent)
        return builder.build()
    }

    /**
     * TASK-820 (GH #128): the non-share save-failure surface. Shares carry
     * the reason in the result notification's subtext (TASK-722); every
     * other origin (browse, Tasker, retranscribe) gets this dedicated
     * one-shot notice instead. Same channel and alert icon as the error
     * notifications, so the user's per-app notification settings apply.
     */
    fun postSaveFailure(reason: String) {
        val id = nextNotificationId()
        postIfPermitted(id, alertNotification(
            context.getString(R.string.app_name),
            context.getString(R.string.auto_save_failed, reason)))
        Log.i(TAG, "Posted save-failure notification (id=$id)")
    }

    /**
     * The guarded notify: the posting paths must not assume the
     * POST_NOTIFICATIONS grant (lint is right even though a result
     * notification's actions imply deliverability). The refresher and
     * postResult share this ONE copy.
     */
    internal fun postIfPermitted(id: Int, notification: android.app.Notification) {
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED) {
            NotificationManagerCompat.from(context).notify(id, notification)
        }
    }

    /**
     * [readingMode] (TASK-1200) picks the content-intent target: SHEET
     * routes the tap to the translucent transcript sheet over the source
     * app, NOTIFICATION keeps the pre-1200 main-app launch. BUBBLE
     * (TASK-1201) re-skins the notification as a conversation the system
     * floats as an Android Bubble; below the bubble gates it routes like
     * SHEET. No default: every builder decides (a forgotten parameter must
     * not silently pin an arm when the arms are the whole point of the
     * setting).
     */
    fun build(
        spec: ResultNotificationSpec,
        prefs: AppNotificationPreferences,
        readingMode: ReadingMode,
    ): Notification {
        val text = spec.transcriptionText
        // One split pass: skip it entirely for unpageable oversized texts.
        val oversized = text.length > TranscriptPager.MAX_PAGED_LENGTH
        val pages = if (oversized) listOf(text) else TranscriptPager.pagesFor(text)
        val paged = !oversized && pages.size >= 2
        val pageIndex = spec.pageIndex.coerceIn(0, pages.size - 1)

        val voiceNoteSender = spec.senderName?.takeIf { spec.fromVoiceNote && it.isNotBlank() }
        val title = when {
            spec.isPartial ->
                context.resources.getQuantityString(R.plurals.transcription_partial, spec.failedChunkCount, spec.failedChunkCount)
            // A labeled automatic voice note reads like the message it
            // transcribes: the sender as title (the OEM header truncates a
            // long subText, device report on One UI), the app in the subText.
            voiceNoteSender != null -> voiceNoteSender
            else -> context.getString(R.string.transcription_complete)
        }

        // Body text: the current page when paged, the whole text otherwise.
        // Legacy truncation applies only to texts too big to page (binder
        // guard): everything pageable is fully readable, single page or paged.
        val displayed = if (paged) pages[pageIndex] else text
        val contentText = if (!paged && oversized) text.take(CHAR_PREVIEW_LIMIT) + "…" else displayed

        // TASK-1201: the bubble needs a task id (the expanded
        // BubbleActivity's whole content address). The API gate lives in
        // ReadingMode.fromName: below it a stored BUBBLE resolves to SHEET
        // before it ever reaches the builder, and the system-wide bubble
        // toggle itself just renders the conversation notification in the
        // shade (no crash, tap still reads in place).
        val bubble = readingMode == ReadingMode.BUBBLE && spec.taskId != null
        // The shade tap under BUBBLE keeps the sheet arm: the bubble's own
        // expansion rides the BubbleMetadata intent, and a bubble-less
        // render of the conversation notification still reads in place.
        val routedMode = if (readingMode == ReadingMode.BUBBLE) ReadingMode.SHEET else readingMode

        val builder = NotificationCompat.Builder(context, AppNotificationChannel.TRANSCRIPTION_RESULT.id)
            .setContentTitle(title)
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(buildLaunchPendingIntent(spec.taskId, routedMode))
            .setWhen(spec.firstPostedAt)
            .setOnlyAlertOnce(spec.repost)
            .setAutoCancel(true)
            .addAction(
                android.R.drawable.ic_menu_save,
                context.getString(R.string.copy),
                copyPendingIntent(text, spec)
            )

        if (bubble) {
            spec.taskId?.let { applyConversationSkin(builder, spec, it, displayed) }
        } else {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(displayed))
        }

        // On-device finding (TASK-327 Task 8, Realme RMX3853 / Android 16): the shade
        // renders at most three action buttons, collapsed AND expanded. On middle
        // pages both nav arrows must stay visible for bidirectional paging, so Share
        // is the action that gives way there; it returns on first/last pages and on
        // unpaged notifications.
        val middlePage = paged && pageIndex > 0 && pageIndex < pages.size - 1
        if (prefs.showShareAction && !middlePage) {
            addShareAction(builder, spec, prefs)
        }

        // Nav actions mirror the in-progress notification's structure (user
        // decision): fixed anchors first, nav after, progressive disclosure,
        // and Prev before Next so a middle page reads Copy, Previous, Next. // TASK-377
        if (paged && pageIndex > 0) {
            builder.addAction(
                android.R.drawable.ic_media_previous,
                context.getString(R.string.chunk_nav_prev),
                navPendingIntent(spec, pageIndex, isPrev = true)
            )
        }
        if (paged && pageIndex < pages.size - 1) {
            builder.addAction(
                android.R.drawable.ic_media_next,
                context.getString(R.string.chunk_nav_next),
                navPendingIntent(spec, pageIndex, isPrev = false)
            )
        }

        val subTextParts = mutableListOf<String>()
        voiceNoteOriginLine(spec)?.let { subTextParts.add(it) }
        when {
            paged -> subTextParts.add(
                context.getString(R.string.page_counter, pageIndex + 1, pages.size)
            )
            oversized -> subTextParts.add(
                context.getString(R.string.char_counter, CHAR_PREVIEW_LIMIT, text.length)
            )
        }
        if (spec.repetitionSuspected) {
            subTextParts.add(context.getString(R.string.warning_repetition_suspected))
        }

        // TASK-820: the ONE shared derivation (the History row line and this
        // subtext cannot drift again).
        saveOutcomeLine(saveOutcomeMessage(spec.savedFolderName, spec.savedFileName, spec.saveFailureReason))
            ?.let { outcome ->
                // It rides AFTER the repetition warning (TASK-583: the warning
                // that the text may be garbage leads the status facts).
                subTextParts.add(outcome)
            }
        val langLabel = spec.detectedLanguage?.let { lang ->
            LanguageNames.nativeLanguageName(lang)
        }
        if (langLabel != null) {
            subTextParts.add(context.getString(R.string.detected_language, langLabel))
        }
        if (spec.confidence != null && spec.confidence < CONFIDENCE_MEDIUM_THRESHOLD) {
            subTextParts.add(context.getString(R.string.confidence_low))
        }
        if (spec.copiedToClipboard) {
            subTextParts.add(context.getString(R.string.copied_to_clipboard))
        }
        if (spec.streamedWithoutVad) {
            subTextParts.add(context.getString(R.string.transcription_streamed_without_vad))
        }
        // TASK-1339 AC#3c: the provenance fact rides the same status cluster
        // as streamedWithoutVad; the string is the History card's own line.
        if (spec.switchedToSibling) {
            subTextParts.add(context.getString(R.string.history_variant_switched))
        }
        if (spec.engineFallback) {
            subTextParts.add(context.getString(R.string.history_engine_fallback_note))
        }
        when {
            spec.notRefined -> subTextParts.add(context.getString(R.string.transcription_not_refined))
            spec.refinedFrom != null -> subTextParts.add(
                context.getString(R.string.transcription_refined_from, spec.refinedFrom))
        }
        if (subTextParts.isNotEmpty()) {
            builder.setSubText(subTextParts.joinToString(" · "))
        }

        return builder.build()
    }

    /** The client's name ("WhatsApp Business"), a proper noun, so no
     *  string resource. The sender rides the title (or, on a partial run
     *  whose title is the partial warning, follows the app here). Null for
     *  non-voice-note results. */
    private fun voiceNoteOriginLine(spec: ResultNotificationSpec): String? {
        if (!spec.fromVoiceNote) return null
        return listOfNotNull(
            com.antivocale.app.util.AppInfoUtils.knownAppName(spec.sourcePackage),
            spec.senderName?.takeIf { it.isNotBlank() && spec.isPartial },
        ).takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    private fun addShareAction(
        builder: NotificationCompat.Builder,
        spec: ResultNotificationSpec,
        prefs: AppNotificationPreferences
    ) {
        val useQuickShareBack = prefs.quickShareBack && spec.sourcePackage != null
        if (useQuickShareBack) {
            val shareBackIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, TranscriptSignature.apply(spec.transcriptionText, spec.signatureText, spec.signaturePosition))
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                // Family normalization (forks, flavor builds) lives in the one
                // known-app table in AppInfoUtils (TASK-433).
                setPackage(AppInfoUtils.shareBackTarget(spec.sourcePackage))
            }
            val shareBackPendingIntent = PendingIntent.getActivity(
                context,
                System.currentTimeMillis().toInt() + 1,
                shareBackIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                android.R.drawable.ic_menu_send,
                AppInfoUtils.getSendToText(context, spec.sourcePackage),
                shareBackPendingIntent
            )
        } else {
            val shareChooserIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, TranscriptSignature.apply(spec.transcriptionText, spec.signatureText, spec.signaturePosition))
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val sharePickerIntent = Intent.createChooser(
                shareChooserIntent,
                context.getString(R.string.share_transcription)
            ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            val sharePendingIntent = PendingIntent.getActivity(
                context,
                System.currentTimeMillis().toInt() + 1,
                sharePickerIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                android.R.drawable.ic_menu_share,
                context.getString(R.string.share),
                sharePendingIntent
            )
        }
    }

    private fun copyPendingIntent(text: String, spec: ResultNotificationSpec): PendingIntent {
        val signed = TranscriptSignature.apply(
            text, spec.signatureText, spec.signaturePosition)
        val copyIntent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = NotificationActionReceiver.ACTION_COPY_TRANSCRIPTION
            putExtra(NotificationActionReceiver.EXTRA_TRANSCRIPTION_TEXT, signed)
        }
        return PendingIntent.getBroadcast(
            context,
            System.currentTimeMillis().toInt(),
            copyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /**
     * Nav intents carry everything needed to rebuild the neighbor page. The
     * request code is distinct per (notification, page, direction): PendingIntent
     * equality ignores extras, so shared codes would collapse distinct pages
     * into one cached intent. The extras themselves are the ONE round trip
     * in [ResultNotificationSpecNav] (TASK-764).
     */
    private fun navPendingIntent(spec: ResultNotificationSpec, pageIndex: Int, isPrev: Boolean): PendingIntent {
        val intent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = if (isPrev) {
                NotificationActionReceiver.ACTION_PAGE_PREV
            } else {
                NotificationActionReceiver.ACTION_PAGE_NEXT
            }
        }
        ResultNotificationSpecNav.writeTo(intent, spec, currentPage = pageIndex)
        val requestCode = spec.notificationId * 1000 + pageIndex * 2 + if (isPrev) 0 else 1
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildLaunchPendingIntent(highlightTaskId: String?, readingMode: ReadingMode): PendingIntent {
        // TASK-1200: the sheet arm. The task id is the sheet's whole
        // content address (it reloads the row from the database); without
        // one there is nothing to read in place, so the tap keeps the
        // legacy main-app launch. The request code stays per-taskId like
        // the main-app arm: the components differ, so the two arms' cached
        // PendingIntents never collide, while distinct tasks stay distinct.
        if (readingMode == ReadingMode.SHEET && highlightTaskId != null) {
            // The ONE builder (TASK-1207 reuse review): the sheet arm and the
            // debug SPI's op=sheet_open share launchIntent, so the flags (the
            // CLEAR_TOP anti-stacking fix) and extras have one owner.
            val sheetIntent = TranscriptSheetActivity.launchIntent(context, highlightTaskId)
            return PendingIntent.getActivity(
                context,
                highlightTaskId.hashCode(),
                sheetIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        val openIntent = Intent(context, MainActivity::class.java).apply {
            if (highlightTaskId != null) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(MainActivity.EXTRA_HIGHLIGHT_TASK_ID, highlightTaskId)
            } else {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
        }
        return PendingIntent.getActivity(
            context,
            highlightTaskId?.hashCode() ?: 0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /**
     * TASK-1201: the bubble arm's notification skin. The proven mechanism
     * (OP_BUBBLE_SPIKE, device 2026-12-10): MessagingStyle with a Person,
     * a published long-lived conversation shortcut the metadata
     * references, and BubbleMetadata whose expanded activity is
     * BubbleActivity. The transcript preview rides the style's last (only)
     * message; everything else about the notification (actions, subtext,
     * paging) is unchanged. Publishing happens here so every post and
     * repost path satisfies the shortcut-before-notification ordering by
     * construction.
     */
    private fun applyConversationSkin(
        builder: NotificationCompat.Builder,
        spec: ResultNotificationSpec,
        taskId: String,
        preview: String,
    ) = applyConversationSkin(
        builder, taskId, spec.senderName, spec.sourcePackage, preview, spec.firstPostedAt)

    /**
     * TASK-1203: the skin's minimal parameter set, shared by the result arm
     * above and the progressive interim below. [senderName] follows the
     * result derivation (a voice-note label only); the interim MUST derive
     * the same conversation identity or the system treats the growing
     * preview and the final result as two conversations.
     */
    private fun applyConversationSkin(
        builder: NotificationCompat.Builder,
        taskId: String,
        senderName: String?,
        sourcePackage: String?,
        preview: String,
        timestamp: Long,
    ) {
        val conversation = BubbleConversations.forResult(context, senderName, sourcePackage, taskId)
        BubbleConversations.publish(context, conversation)
        val self = androidx.core.app.Person.Builder()
            .setName(context.getString(R.string.app_name))
            .build()
        builder.setStyle(
            NotificationCompat.MessagingStyle(self)
                .addMessage(preview, timestamp, conversation.person))
            .setShortcutId(conversation.shortcutId)
            .addPerson(conversation.person)
            .setBubbleMetadata(bubbleMetadata(taskId, conversation))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
    }

    /**
     * FLAG_MUTABLE is not optional: the system attaches bubble launch
     * extras to this PendingIntent and rejects an immutable one with "Not
     * posted. PendingIntents attached to bubbles must be mutable" (device
     * evidence, RMX3853, 2026-12-10). desiredHeight is the maintainer's
     * spike pick (BubbleConversations owns the formula). autoExpandBubble
     * is set although the system ignores it for background posts (the
     * docs restrict it to user-action contexts); where honored, the
     * bubble opens at the chosen height.
     */
    private fun bubbleMetadata(taskId: String, conversation: BubbleConversation) =
        NotificationCompat.BubbleMetadata.Builder(
            PendingIntent.getActivity(
                context,
                taskId.hashCode(),
                Intent(context, BubbleActivity::class.java)
                    .putExtra(BubbleActivity.EXTRA_TASK_ID, taskId),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
            BubbleConversations.bubbleIcon(context, conversation),
        )
            .setDesiredHeight(BubbleConversations.bubbleDesiredHeightDp(context))
            .setAutoExpandBubble(true)
            .build()

    /** TASK-820: the message cases [saveOutcomeMessage] decides between. */
    sealed interface SaveOutcomeMessage {
        data class Failed(val reason: String) : SaveOutcomeMessage
        data class Saved(val fileName: String, val folderName: String) : SaveOutcomeMessage
        data class SavedNameless(val folderName: String) : SaveOutcomeMessage
    }

    companion object {
        private const val TAG = "ResultNotificationFactory"

        /**
         * TASK-820: the ONE three-fields-to-message derivation, shared by
         * the result notification's subtext and the History row line (the
         * two surfaces that render the persisted save outcome). Pure (no
         * context): each surface resolves the message with its own string
         * idiom. Failure leads; a successful save names the file AND its
         * folder (the fact that separates "written" from "written where
         * you are not looking", GH #128). Null when no save ran.
         */
        fun saveOutcomeMessage(
            savedFolderName: String?,
            savedFileName: String?,
            saveFailureReason: String?,
        ): SaveOutcomeMessage? = when {
            saveFailureReason != null -> SaveOutcomeMessage.Failed(saveFailureReason)
            savedFolderName != null -> savedFileName
                ?.let { name -> SaveOutcomeMessage.Saved(name, savedFolderName) }
                ?: SaveOutcomeMessage.SavedNameless(savedFolderName)
            else -> null
        }

        /**
         * The ONE string spec for [saveOutcomeMessage]'s result: the resource
         * plus its format args. Each surface resolves with its own idiom
         * (context.getString in the factory, stringResource in the Compose
         * row); the mapping itself lives only here, so the notification
         * subtext and the History row cannot drift on wording or args.
         */
        fun saveOutcomeLineSpec(message: SaveOutcomeMessage?): Pair<Int, Array<out Any>>? =
            when (message) {
                is SaveOutcomeMessage.Failed ->
                    R.string.auto_save_failed to arrayOf(message.reason)
                is SaveOutcomeMessage.Saved ->
                    R.string.saved_to_folder to arrayOf(message.fileName, message.folderName)
                is SaveOutcomeMessage.SavedNameless ->
                    R.string.saved_to_folder_nameless to arrayOf(message.folderName)
                null -> null
            }

        // Mirror the services' launch-band constants so the same intent shape
        // stays a single PendingIntent whichever builder produced it.
        private const val RC_ERROR_LAUNCH_DEFAULT = 0
        private const val RC_LAUNCH_MODEL_TAB = 1
        private const val RC_ERROR_LAUNCH_SETTINGS_ROW = 2

        // TASK-684: the suspension notification's action band. Fixed codes:
        // one live suspension notification at a time (fixed id), and
        // FLAG_UPDATE_CURRENT replaces its intents on re-post.
        private const val RC_SUSPENSION_RERUN = 3
        private const val RC_SUSPENSION_BATTERY = 4
        /** TASK-1037: the paused notification's Resume action request code. */
        private const val RC_SESSION_RESUME = 5
        /** TASK-1409 B2-fix: the crash-notification family's own rerun slot. */
        private const val RC_TINYASR_CRASH_RERUN = 6

        /** Preview truncation for the non-pageable oversized path, unchanged from the previous implementations. */
        const val CHAR_PREVIEW_LIMIT = 100

        /** TASK-1203: the progressive interim's preview cap (binder-safe by
         *  two orders of magnitude; the full text still arrives with the
         *  result, whose own paging handles any length). */
        const val INTERIM_PREVIEW_CHAR_LIMIT = 4_000

        /**
         * TASK-1203: how long an un-refreshed interim may live (the
         * freezer-kill backstop; see progressiveReadingNotification).
         * Four hours: twice the 2h streaming ceiling, so no live run can
         * ever see its preview time out between chunks.
         */
        const val INTERIM_STALE_TIMEOUT_MS = 4L * 60L * 60L * 1000L

        /**
         * TASK-1203: the interim's preview window. The newest words are
         * the changing content, so a saturated HEAD would read as frozen;
         * the window shows the tail, ellipsized at the head only when the
         * accumulated text outgrows [limit]. Any run short enough to fit
         * shows its whole text. Pure: the cap is unit-testable here,
         * outside the notification shadow's own text handling.
         */
        fun tailPreview(text: String, limit: Int = INTERIM_PREVIEW_CHAR_LIMIT): String =
            if (text.length <= limit) text else "…" + text.takeLast(limit)

        private const val CONFIDENCE_MEDIUM_THRESHOLD = 0.5f

        /**
         * Reserved-range contract (TASK-329): the allocator owns every id at or
         * above this base, and every fixed or banded notification id elsewhere
         * must stay below it, so an allocator id can never replace another
         * notification or be replaced by one. Occupants of the fixed range
         * today, all below 3000:
         * - 1001: InferenceService.NOTIFICATION_ID (service foreground/progress)
         * - 1003: SubtitleChoiceTimeoutWorker.NOTIFICATION_ID (worker foreground)
         * - 1005: CrashQuarantineCheck.NOTIFICATION_ID (TASK-640 quarantine notice)
         * - 1006: TranscriptionOrchestrator.MEMORY_MARGIN_WARNING_ID (TASK-631
         *   part-2 dismissable tight-margin warning, default path)
         * - 1007: MemoryKillStartupCheck.NOTIFICATION_ID (TASK-426 previous
         *   process killed by memory enforcement, once per kill)
         * - 1009: ModelShortcutActivity.SWITCH_NOTIFICATION_ID (TASK-552 the
         *   model-switch confirmation, self-replacing)
         * - 1011: OpenTranscribeProviderService.NOTIFICATION_ID (TASK-785
         *   the Open Transcribe provider's foreground notification)
         * - 2001..2100: ExtractionService download-progress band (per-jobKey hash)
         * - 2201..2300: TaskerRequestReceiver fallback band (sequential slots)
         * - 2401..2500: ShareReceiverActivity choice + share-error band
         *   (per-taskId / per-message hash, TASK-440)
         * - 2501: LogsViewModel.HISTORY_ERROR_NOTIFICATION_ID (F1 History
         *   error surface, TASK-500 F-batch)
         * - 2502: SuspendedRunRecovery.NOTIFICATION_ID (TASK-684 freezer
         *   suspension outcome)
         * - 2503: SuspendedRunRecovery.INTERRUPTED_NOTIFICATION_ID (TASK-684
         *   generic interrupted-runs summary)
         * - 2504: WipedImportRepairReceiver.NOTIFICATION_ID (TASK-963 wiped-import
         *   recovery notice)
         * - 2505: ResultNotificationFactory.PAUSED_SESSION_NOTIFICATION_ID
         *   (TASK-1037 phase 3: the parked session's "Paused at X of Y"
         *   notice; self-replacing, at most one live at a time)
         * - 2506: ScheduledFolderWorker.REFUSED_SUMMARY_NOTIFICATION_ID
         *   (TASK-1130 stable/volatile split: the folder-watch scan's
         *   terminally-refused-files summary; self-replacing, at most one
         *   live at a time)
         * - 2507: VoiceNoteAutoTranscriber.REFUSED_SUMMARY_NOTIFICATION_ID
         *   (the voice-note arm's refused-note summary, the 2506 shape on
         *   its own slot: the two arms count different events; self-
         *   replacing, at most one live at a time)
         * - 2508: RetiredModelNotice.NOTIFICATION_ID (TASK-1223 the
         *   retired-model keep-or-free notice; posts only while a retired
         *   artifact exists and no decision is recorded, so at most one
         *   live at a time)
         * - 2601..2603: RESULT_CATCHUP_DIGEST_ID_BASE..+RANGE (TASK-889
         *   cold-start burst digest, one id per voice-note source; 2601
         *   was the voice-note offer slot until the offer mode was
         *   removed, TASK-272, then reclaimed here; 2603 joined with the
         *   TASK-966 watched-folder source)
         * New fixed ids or bands go under the base; 2301..2400 and
         * 2509..2999 are free headroom.
         */
        const val RESULT_NOTIFICATION_ID_BASE = 3000

        /**
         * TASK-1037 (GH #190) phase 3: the parked session's notification
         * (the next free fixed id under the base, per the table above).
         * Self-replacing: a park re-posts over the previous content, a
         * settle (resume started, session closed) clears it when no paused
         * session remains or re-renders the remaining one. Owned by
         * [PausedSessionNotifier], which reads the session table (the live
         * set by construction) to decide the shape.
         */
        const val PAUSED_SESSION_NOTIFICATION_ID = 2505

        /**
         * TASK-889: the catch-up burst digest band, inside the
         * reserved-range contract. One id per voice-note source ordinal:
         * the clients' cold sweeps fire at the same app start, and a
         * single shared id would have the second source's digest silently
         * replace the first's. A further source must grow the range (the
         * watched-folder source took the third slot, TASK-966).
         */
        const val RESULT_CATCHUP_DIGEST_ID_BASE = 2601
        const val RESULT_CATCHUP_DIGEST_ID_RANGE = 3

        /**
         * Shared derivation for per-key notification ids: folds an arbitrary
         * hash into a reserved band [base, base + range - 1], the idiom behind
         * every banded id in the contract table above. The mask is load
         * bearing and NOT interchangeable with abs(): abs(Int.MIN_VALUE) is
         * still Int.MIN_VALUE, so an abs-based variant emits ids below the
         * band for negative hashes and breaks the contract, while
         * (hash and 0x7FFFFFFF) is in 0..0x7FFFFFFF for any Int, keeping the
         * result inside the band.
         */
        internal fun bandedNotificationId(hash: Int, base: Int, range: Int): Int =
            base + (hash and 0x7FFFFFFF) % range

        /** Process-wide id allocator; the seed doubles as the first id of a fresh process. */
        private val idCounter = AtomicInteger(RESULT_NOTIFICATION_ID_BASE)

        fun nextNotificationId(): Int = idCounter.getAndIncrement()
    }
}

/**
 * TASK-1037 (GH #190) phase 3: the ONE owner of the paused-session
 * notification (id [ResultNotificationFactory.PAUSED_SESSION_NOTIFICATION_ID],
 * the reserved-range contract's 2505 slot). Both park sites post through
 * [post] (the cold-start recovery for system pauses with their verdict
 * causes, the orchestrator's boundary park for cooperative pauses), and
 * every removal path settles through [settle] (a resume dispatch, a session
 * completion, a close-as-partial, a cancel): the session table IS the live
 * set, so the notification's content is derived from it every time and can
 * never disagree with the state underneath.
 *
 * Exactly one paused session renders the position with a Resume action;
 * several paused render the count and open the app (History holds the rows).
 */
object PausedSessionNotifier {

    private const val TAG = "PausedSessionNotifier"

    /** A system-pause cause rendered on the notification, with its battery link. */
    data class PausedCause(val causeLine: String?, val batteryLink: Boolean)

    /** Formats a 16 kHz sample count as the human position ("1:12:00"). */
    private fun formatSamples(samples: Long?): String =
        com.antivocale.app.util.formatProcessingTime(
            ((samples ?: 0L) * 1000L) / TranscriptionOrchestrator.SESSION_SAMPLE_RATE)

    /**
     * Posts (or clears) the notification from the session table's current
     * state. [causes] optionally keys a parked task id to its system-pause
     * verdict (cause line + battery link); a cooperative pause carries none.
     * The ONE entry point (the simplify round dropped the settle alias: a
     * second name for the same derivation could drift).
     */
    suspend fun post(
        context: android.content.Context,
        sessionDao: com.antivocale.app.data.local.SessionDao,
        causes: Map<String, PausedCause> = emptyMap(),
    ) {
        val paused = runCatching { sessionDao.getPausedSessions() }.getOrElse { e ->
            Log.w(TAG, "Paused-session read failed; notification left alone", e)
            return
        }
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        if (paused.isEmpty()) {
            manager.cancel(ResultNotificationFactory.PAUSED_SESSION_NOTIFICATION_ID)
            return
        }
        val notification = runCatching {
            val factory = ResultNotificationFactory(context)
            if (paused.size == 1) {
                val session = paused.first()
                val cause = causes[session.taskId]
                // The position is the contiguous prefix end (the store's
                // proven coverage); the total is the recorded actual when
                // known, else the position itself (honest floor: never show
                // a total smaller than what was decoded).
                val position = runCatching { sessionDao.contiguousPrefixEnd(session.taskId) }
                    .getOrDefault(0L)
                val total = session.totalOutputSamples?.let { maxOf(it, position) } ?: position
                val positionText = context.getString(
                    R.string.session_paused_notification_text,
                    formatSamples(position),
                    formatSamples(total),
                )
                // Phase 5: the coarse remaining-time estimate rides the
                // same text block (the resuming user's decision input);
                // null (nothing derived yet) renders the plain position.
                val text = com.antivocale.app.transcription.SessionProgress
                    .remainingMinutes(
                        prefixEndSamples = position,
                        totalSamples = total,
                        accumulatedComputeMs = session.accumulatedComputeMs)
                    ?.let { minutes ->
                        positionText + "\n" + context.resources.getQuantityString(
                            R.plurals.session_paused_remaining_minutes, minutes.toInt(), minutes)
                    }
                    ?: positionText
                factory.pausedSessionNotification(
                    positionText = text,
                    causeLine = cause?.causeLine,
                    resumeTaskId = session.taskId,
                    batteryLink = cause?.batteryLink == true,
                )
            } else {
                val count = paused.size
                factory.alertNotification(
                    title = context.getString(R.string.app_name),
                    text = context.resources.getQuantityString(
                        R.plurals.session_paused_notification_count, count, count),
                    priority = androidx.core.app.NotificationCompat.PRIORITY_DEFAULT,
                )
            }
        }.getOrElse { e ->
            Log.w(TAG, "Paused-session notification build failed", e)
            return
        }
        runCatching {
            manager.notify(ResultNotificationFactory.PAUSED_SESSION_NOTIFICATION_ID, notification)
        }.onFailure { Log.w(TAG, "Paused-session notification post failed", it) }
    }
}
