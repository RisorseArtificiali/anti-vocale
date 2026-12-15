package com.antivocale.app.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.Toast
import androidx.work.WorkManager
import com.antivocale.app.R
import com.antivocale.app.service.InferenceService
import com.antivocale.app.util.ClipboardWriter
import com.antivocale.app.util.CrashReporter
import com.antivocale.app.util.ShareBackHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * BroadcastReceiver for handling notification actions.
 *
 * Handles:
 * - Copy transcription to clipboard
 * - Share transcription to other apps
 * - Page through long result notifications (prev/next)
 */
class NotificationActionReceiver : BroadcastReceiver() {

    companion object {
        const val TAG = "NotificationActionReceiver"
        const val ACTION_COPY_TRANSCRIPTION = "com.antivocale.app.COPY_TRANSCRIPTION"
        const val ACTION_SHARE_TRANSCRIPTION = "com.antivocale.app.SHARE_TRANSCRIPTION"
        const val ACTION_SHARE_BACK = "com.antivocale.app.SHARE_BACK"
        const val ACTION_USE_SUBTITLES = "com.antivocale.app.USE_SUBTITLES"
        const val ACTION_TRANSCRIBE_AUDIO = "com.antivocale.app.TRANSCRIBE_AUDIO"
        /** Swipe-dismiss of the subtitle-choice prompt: cancel the fallback, start nothing. */
        const val ACTION_DISMISS_CHOICE = "com.antivocale.app.DISMISS_CHOICE"
        /** TASK-684 (GH #109): one-tap re-run from the suspension notification. */
        const val ACTION_RERUN_SUSPENDED = "com.antivocale.app.RERUN_SUSPENDED"
        /**
         * TASK-1037 (GH #190): the paused session's Resume action. Forwards
         * [com.antivocale.app.service.AudioRequestIntent.resumeSession]'s
         * shape (task id + flag only) through [com.antivocale.app.service.InferenceEnqueue];
         * the session row's frozen identity is validated in the service drain.
         */
        const val ACTION_RESUME_SESSION = "com.antivocale.app.RESUME_SESSION"
        const val EXTRA_TRANSCRIPTION_TEXT = "transcription_text"
        const val EXTRA_SOURCE_PACKAGE = "source_package"
        const val ACTION_PAGE_PREV = "com.antivocale.app.PAGE_PREV"
        const val ACTION_PAGE_NEXT = "com.antivocale.app.PAGE_NEXT"
        const val EXTRA_TASK_ID = "task_id"
        // TASK-764: the sixteen result-spec round-trip extras moved to
        // ResultNotificationSpecNav (the one write/read owner, values
        // frozen for pre-update notifications); only the keys other
        // intents also consume stay here.
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_COPY_TRANSCRIPTION -> handleCopyAction(context, intent)
            ACTION_SHARE_TRANSCRIPTION -> handleShareAction(context, intent)
            ACTION_SHARE_BACK -> handleShareBackAction(context, intent)
            ACTION_USE_SUBTITLES -> handleSubtitleChoice(context, intent, requestType = TaskerRequestReceiver.REQUEST_TYPE_SUBTITLES)
            ACTION_DISMISS_CHOICE -> handleDismissChoice(context, intent)
            ACTION_RERUN_SUSPENDED -> handleRerunSuspended(context, intent)
            ACTION_RESUME_SESSION -> handleResumeSession(context, intent)
            ACTION_TRANSCRIBE_AUDIO -> handleSubtitleChoice(context, intent, requestType = TaskerRequestReceiver.REQUEST_TYPE_AUDIO)
            ACTION_PAGE_PREV, ACTION_PAGE_NEXT -> handlePageAction(context, intent)
            else -> Log.d(TAG, "Unknown action: ${intent.action}")
        }
    }

    /**
     * Handles a subtitle-choice notification tap: cancels the timed fallback worker
     * (either action resolves the prompt), then forwards the request to [InferenceService]
     * with the chosen [requestType] ("subtitles" or "audio"). The prompt's
     * extras ([SubtitleChoice]'s baseExtras bundle) are passed through
     * wholesale (TASK-1018); the owned keys follow the copy.
     *
     * The notification tap is user-initiated, which on Android 12+ permits starting a
     * foreground service from this broadcast context; a still-restricted start rides the
     * InferenceEnqueue trampoline notification, so the request survives either way. (The
     * timeout worker is cancelled here precisely so it does not double-run.)
     */
    private fun handleSubtitleChoice(context: Context, intent: Intent, requestType: String) {
        val taskId = intent.getStringExtra(TaskerRequestReceiver.EXTRA_TASK_ID)
        if (taskId != null) {
            // Dual-cancel (code review): the path-derived name this build
            // arms, plus the legacy per-taskId name a pre-update worker may
            // still hold (in-window app update, the same window the legacy
            // notification id below already covers).
            intent.getStringExtra(TaskerRequestReceiver.EXTRA_FILE_PATH)?.let {
                WorkManager.getInstance(context).cancelUniqueWork(SubtitleChoice.uniqueWorkName(it))
            }
            WorkManager.getInstance(context).cancelUniqueWork("subtitle-choice-$taskId")
            // The ONE prompt cancel (SubtitleChoice.cancelPrompt): the prompt
            // posts under the PATH-keyed id; the taskId ids are pre-TASK-440
            // legacy (round 3: this site cancelled only the legacy ids, so
            // the prompt survived its own tap with live buttons).
            SubtitleChoice.cancelPrompt(context,
                intent.getStringExtra(TaskerRequestReceiver.EXTRA_FILE_PATH), taskId)
        }

        val serviceIntent = Intent(context, InferenceService::class.java).apply {
            // TASK-1018: the choice prompt's extras are a passthrough bundle
            // the producer (SubtitleChoice.baseExtras) stamps wholesale;
            // copy them the same way instead of hand-enumerating keys (the
            // third manual addition was the review-round rediscovery this
            // closes). InferenceService reads only known keys, so an inert
            // extra riding along is harmless. The two keys THIS arm owns
            // follow the copy: the chosen request type and, for the
            // subtitles arm, the derived track index.
            intent.extras?.let { putExtras(it) }
            putExtra(TaskerRequestReceiver.EXTRA_REQUEST_TYPE, requestType)
            if (requestType == TaskerRequestReceiver.REQUEST_TYPE_SUBTITLES) {
                putExtra(TaskerRequestReceiver.EXTRA_SUBTITLE_TRACK_INDEX, trackIndexFromIntent(intent))
            }
        }

        // F6: unified enqueue; start is total (Outcome.Failed instead of throw)
        when (com.antivocale.app.service.InferenceEnqueue.start(context, serviceIntent)) {
            com.antivocale.app.service.InferenceEnqueue.Outcome.Started,
            com.antivocale.app.service.InferenceEnqueue.Outcome.FallbackNotificationPosted ->
                Log.i(TAG, "Subtitle choice '$requestType' -> enqueued InferenceService (taskId=$taskId)")
            is com.antivocale.app.service.InferenceEnqueue.Outcome.Failed -> {
                // The user explicitly tapped an action; a Log.e-only branch
                // would drop the request exactly as silently as the failure
                // mode the Outcome gate exists to expose.
                Log.e(TAG, "Subtitle choice '$requestType' enqueue FAILED (taskId=$taskId): request lost")
                Toast.makeText(context, context.getString(R.string.transcription_failed), Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * TASK-1037 (GH #190): the paused notification's Resume action. The tap
     * is user-initiated (the FGS exemption the sibling arms rely on); a
     * still-restricted start survives on the trampoline notification. The
     * notification itself is cleared by the service drain when the resume is
     * actually taken (a failed enqueue leaves it standing, which is the
     * honest state: the session is still paused).
     */
    private fun handleResumeSession(context: Context, intent: Intent) {
        val taskId = intent.getStringExtra(TaskerRequestReceiver.EXTRA_TASK_ID)
        if (taskId.isNullOrBlank()) {
            Log.w(TAG, "Session resume without a task id; nothing to do")
            return
        }
        dispatchServiceIntent(
            context, com.antivocale.app.service.AudioRequestIntent.resumeSession(context, taskId),
            "Session resume (taskId=$taskId)")
    }

    /**
     * The shared [com.antivocale.app.service.InferenceEnqueue.start] outcome
     * ladder (the simplify round: the resume arm and the suspension re-run
     * arm carried verbatim copies). A failed enqueue is LOUD: the user
     * explicitly tapped an action, so a Log.e-only branch would drop the
     * request exactly as silently as the failure mode the Outcome gate
     * exists to expose.
     */
    private fun dispatchServiceIntent(context: Context, serviceIntent: Intent, label: String) {
        when (com.antivocale.app.service.InferenceEnqueue.start(context, serviceIntent)) {
            com.antivocale.app.service.InferenceEnqueue.Outcome.Started,
            com.antivocale.app.service.InferenceEnqueue.Outcome.FallbackNotificationPosted ->
                Log.i(TAG, "$label enqueued")
            is com.antivocale.app.service.InferenceEnqueue.Outcome.Failed -> {
                Log.e(TAG, "$label enqueue FAILED: request lost")
                Toast.makeText(context, context.getString(R.string.transcription_failed), Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * TASK-684 (GH #109): the suspension notification's one-tap re-run.
     * Re-enqueues the suspended run's audio through [InferenceEnqueue] with a
     * FRESH task id under the ACTIVE backend (the Logs-tab retranscribe
     * scaffold's dispatch shape; the row pins no backend). The notification
     * tap is user-initiated, so the FGS start rides the same exemption the
     * subtitle choice above relies on, and a still-restricted start survives
     * on the trampoline notification. NOT a passthrough: this arm mints its
     * own task id and pins source; applying the choice arm's wholesale copy
     * here would drag the notification's stale diagnostic task_id back in.
     */
    private fun handleRerunSuspended(context: Context, intent: Intent) {
        val filePath = intent.getStringExtra(TaskerRequestReceiver.EXTRA_FILE_PATH)
        if (filePath.isNullOrBlank()) {
            Log.w(TAG, "Suspension re-run without a file path; nothing to do")
            return
        }
        if (!java.io.File(filePath).exists()) {
            Log.w(TAG, "Suspension re-run file is gone: $filePath")
            Toast.makeText(context, context.getString(R.string.retranscribe_file_not_found), Toast.LENGTH_SHORT).show()
            return
        }
        val serviceIntent = Intent(context, InferenceService::class.java).apply {
            putExtra(TaskerRequestReceiver.EXTRA_TASK_ID, java.util.UUID.randomUUID().toString())
            putExtra(TaskerRequestReceiver.EXTRA_REQUEST_TYPE, TaskerRequestReceiver.REQUEST_TYPE_AUDIO)
            putExtra(TaskerRequestReceiver.EXTRA_PROMPT, intent.getStringExtra(TaskerRequestReceiver.EXTRA_PROMPT) ?: "")
            putExtra(TaskerRequestReceiver.EXTRA_FILE_PATH, filePath)
            putExtra(InferenceService.EXTRA_SOURCE, InferenceService.SOURCE_RETRANSCRIBE)
            intent.getStringExtra(EXTRA_SOURCE_PACKAGE)?.let {
                putExtra(InferenceService.EXTRA_SOURCE_PACKAGE, it)
            }
            // TASK-736: keep the sender label on the re-run's row.
            intent.getStringExtra(InferenceService.EXTRA_SENDER_NAME)?.let {
                putExtra(InferenceService.EXTRA_SENDER_NAME, it)
            }
        }
        dispatchServiceIntent(context, serviceIntent, "Suspension re-run (file=$filePath)")
    }

    /**
     * Swipe-dismiss of the subtitle-choice prompt (TASK-378): the user
     * declined the choice, so the pending timed fallback is cancelled and
     * nothing is transcribed. No service start: a delete intent must be safe
     * to fire from anywhere.
     */
    private fun handleDismissChoice(context: Context, intent: Intent) {
        val taskId = intent.getStringExtra(com.antivocale.app.receiver.TaskerRequestReceiver.EXTRA_TASK_ID)
        if (taskId.isNullOrBlank()) {
            Log.d(TAG, "Dismiss choice without taskId; nothing to cancel")
            return
        }
        intent.getStringExtra(TaskerRequestReceiver.EXTRA_FILE_PATH)?.let {
            WorkManager.getInstance(context).cancelUniqueWork(SubtitleChoice.uniqueWorkName(it))
        }
        WorkManager.getInstance(context).cancelUniqueWork("subtitle-choice-$taskId")
        Log.i(TAG, "Subtitle choice dismissed by user; cancelled fallback for taskId=$taskId")
    }

    /**
     * Pages the result notification. The work runs in a coroutine because
     * [com.antivocale.app.data.PerAppPreferencesManager.getCurrentPreferences]
     * is a suspend DataStore call; if it fails, the old notification simply
     * stands (a button tap must never crash).
     */
    private fun handlePageAction(context: Context, intent: Intent) {
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO + SupervisorJob() + CrashReporter.handler).launch {
            try {
                // TASK-1200: the primed Hilt singleton is the only
                // PreferencesManager whose prefFlow cache holds the stored
                // values (the SubtitlePrefsEntryPoint receiver idiom, the
                // SubtitleChoice.prefRead shape); a hand-constructed
                // instance would answer the default on every read.
                val preferences = dagger.hilt.android.EntryPointAccessors.fromApplication(
                    appContext, SubtitlePrefsEntryPoint::class.java).preferencesManager
                ResultNotificationRefresher.refresh(appContext, preferences, intent)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to rebuild paged notification", e)
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun trackIndexFromIntent(intent: Intent): Int =
        intent.getIntExtra(TaskerRequestReceiver.EXTRA_SUBTITLE_TRACK_INDEX, -1)

    private fun handleCopyAction(context: Context, intent: Intent) {
        val text = intent.getStringExtra(EXTRA_TRANSCRIPTION_TEXT)

        if (text.isNullOrBlank()) {
            Log.w(TAG, "No transcription text to copy")
            return
        }

        ClipboardWriter.copy(
            context, context.getString(R.string.clipboard_label_transcription), text)

        Log.i(TAG, "Copied transcription to clipboard (${text.length} chars)")
        com.antivocale.app.util.ToastCompat.show(context, R.string.copied_to_clipboard)
    }


    private fun handleShareAction(context: Context, intent: Intent) {
        val text = intent.getStringExtra(EXTRA_TRANSCRIPTION_TEXT)

        if (text.isNullOrBlank()) {
            Log.w(TAG, "No transcription text to share")
            return
        }

        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        val chooser = Intent.createChooser(shareIntent, context.getString(R.string.share_transcription)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        context.startActivity(chooser)
        Log.i(TAG, "Launched share chooser for transcription (${text.length} chars)")
    }

    private fun handleShareBackAction(context: Context, intent: Intent) {
        val text = intent.getStringExtra(EXTRA_TRANSCRIPTION_TEXT)
        val sourcePackage = intent.getStringExtra(EXTRA_SOURCE_PACKAGE)

        if (text.isNullOrBlank()) {
            Log.w(TAG, "No transcription text to share back")
            return
        }

        // Get app name for better logging/user feedback
        val appName = try {
            val pm = context.packageManager
            val appInfo = pm.getApplicationInfo(sourcePackage ?: "", 0)
            pm.getApplicationLabel(appInfo).toString()
        } catch (e: Exception) {
            sourcePackage ?: "App"
        }

        Log.i(TAG, "Share Back to $appName ($sourcePackage): ${text.take(50)}...")

        ShareBackHelper.shareBack(
            context = context,
            packageName = sourcePackage,
            appName = appName,
            transcriptionText = text,
            onSuccess = {
                Log.i(TAG, "Share Back initiated successfully")
                com.antivocale.app.util.ToastCompat.show(context, context.getString(R.string.share_back))
            },
            onError = { error ->
                Log.e(TAG, "Share Back failed: $error")
                com.antivocale.app.util.ToastCompat.show(context, error, Toast.LENGTH_LONG)
            }
        )
    }
}
