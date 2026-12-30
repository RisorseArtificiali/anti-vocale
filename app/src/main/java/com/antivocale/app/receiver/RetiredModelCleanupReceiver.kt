package com.antivocale.app.receiver

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import com.antivocale.app.R
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.ShareShortcutManager
import com.antivocale.app.data.ShareTargetManager
import com.antivocale.app.data.catalog.RetiredModelDirs
import com.antivocale.app.di.ApplicationScope
import com.antivocale.app.service.ResultNotificationFactory
import com.antivocale.app.transcription.LlmTranscriptionBackend
import com.antivocale.app.transcription.ModelActivator
import com.antivocale.app.util.AppNotificationChannel
import com.antivocale.app.util.formatFileSize
import com.antivocale.app.util.postBestEffort
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import java.io.File

/**
 * TASK-1223: the retired-model notice family. When the startup scan finds a
 * gemma-3n artifact the removal left on disk (a per-variant directory or a
 * flat-layout file, both named in the frozen [RetiredModelDirs] set), the
 * Models-tab startup lane posts ONE notice on the fixed id below: Keep
 * records the decision, Free up space opens the explicit confirm activity
 * whose Delete frees exactly the found retired artifacts. Either choice
 * records the decision permanently, except a Free whose delete pass
 * leaves a survivor on disk (that records nothing, so the notice may
 * re-offer); the notice never posts again after a recorded decision
 * (the pure policy is [RetiredModelDirs.shouldPostNotice]; a dismissal
 * without a choice leaves the decision unset so a later scan may
 * re-offer). A startup scan retires a standing notice whenever the
 * offer is not live ([evaluateStartupScan]): no retired artifact left
 * on disk (it can leave without any choice, e.g. a storage cleaner) or
 * a decision already recorded whose cancel never landed, TASK-1276.
 *
 * Same fixed id, same channel and same best-effort post discipline as the
 * wiped-imports family, whose receiver file this mirrors.
 */
object RetiredModelNotice {

    /** Fixed id below the result allocator's 3000 base (the next documented
     *  free slot after 2507); registered in ReservedNotificationIdContractTest
     *  and the factory's contract table. */
    const val NOTIFICATION_ID = 2508

    private const val TAG = "RetiredModelNotice"

    private const val RC_KEEP = 1
    private const val RC_CONFIRM_FREE = 2

    /** The one post. Kept NOT auto-cancel: a body tap must not swallow the
     *  choice; the recorded decision's own cancel retires it. */
    fun postNotice(context: Context, artifacts: List<RetiredModelDirs.RetiredArtifact>) {
        post(context) { notification(context, artifacts) }
    }

    fun notification(
        context: Context,
        artifacts: List<RetiredModelDirs.RetiredArtifact>,
    ): Notification {
        val totalBytes = artifacts.sumOf { it.sizeBytes }
        val text = context.getString(
            R.string.retired_model_notice_text, formatFileSize(totalBytes))
        return baseBuilder(context)
            .setContentTitle(context.getString(R.string.retired_model_notice_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .addAction(
                android.R.drawable.ic_menu_save,
                context.getString(R.string.retired_model_keep),
                keepPendingIntent(context))
            .addAction(
                android.R.drawable.ic_menu_delete,
                context.getString(R.string.retired_model_free),
                confirmFreePendingIntent(context, artifacts))
            .build()
    }

    /** Retires the notice (the recorded decision's arm and the startup
     *  scan's, TASK-1276). */
    fun cancel(context: Context) = runCatching {
        context.getSystemService(NotificationManager::class.java)
            ?.cancel(NOTIFICATION_ID)
    }

    /**
     * The startup lane's whole notice evaluation (TASK-1223; the retire
     * arm TASK-1276): scan the llm storage dir, then leave the shade
     * holding exactly the states the policy names: post the family's
     * one notice while [RetiredModelDirs.shouldPostNotice] says the
     * offer is live, retire whatever stands when it does not. The
     * retire arm is the retraction point for artifacts that leave the
     * disk outside any choice arm (a storage cleaner, a file manager):
     * with no subject left to free, a standing offer would be a lie
     * whose Free up space opens a confirm that finds nothing and
     * finishes silently. It also heals a stranded cancel: the choice
     * arms record the decision and then cancel best-effort, so a notice
     * whose one-time anchor is already consumed must not keep offering
     * forever because that cancel never landed (cancel on an absent id
     * is a no-op, and the dismissal-may-re-offer property lives in the
     * post policy alone: a bare dismissal leaves the decision unset, so
     * the next scan re-posts).
     */
    suspend fun evaluateStartupScan(context: Context, preferences: PreferencesManager) {
        val found = RetiredModelDirs.scan(
            File(context.filesDir, RetiredModelDirs.MODELS_SUBDIR))
        val decided = preferences.retiredModelChoice.first()
        if (RetiredModelDirs.shouldPostNotice(found, decided)) {
            postNotice(context, found)
        } else {
            cancel(context)
        }
    }

    private fun keepPendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context, RC_KEEP,
            Intent(context, RetiredModelCleanupReceiver::class.java).apply {
                action = RetiredModelCleanupReceiver.ACTION_KEEP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    /** API 31+ trampoline rules forbid a receiver or service starting the
     *  confirm dialog, so the Free up space action targets the activity
     *  directly (explicit component: the activity is not exported). */
    private fun confirmFreePendingIntent(
        context: Context,
        artifacts: List<RetiredModelDirs.RetiredArtifact>,
    ): PendingIntent = PendingIntent.getActivity(
        context, RC_CONFIRM_FREE,
        RetiredModelConfirmActivity.intent(context, artifacts.map { it.name }),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun baseBuilder(context: Context): NotificationCompat.Builder =
        NotificationCompat.Builder(context, AppNotificationChannel.MODEL_REPAIR.id)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(ResultNotificationFactory(context).modelsTabPendingIntent())
            .setAutoCancel(false)

    private fun post(context: Context, build: () -> Notification) =
        postBestEffort(context, AppNotificationChannel.MODEL_REPAIR, NOTIFICATION_ID, TAG, build)
}

/**
 * TASK-1223: the two choice handlers, the ONE implementations the notice's
 * Keep action, the confirm activity's Delete and the debug SPI's
 * retired_model_choose op all drive. An object, not a service: both choices
 * are seconds-scale (one pref write; a bounded delete of exactly the frozen
 * named artifacts) and nothing here needs a foreground lifetime.
 */
object RetiredModelCleanup {

    private const val TAG = "RetiredModelCleanup"

    /** The recorded decision values (also the SPI's accepted `value`s). */
    const val CHOICE_KEEP = "keep"
    const val CHOICE_FREE = "free"

    /**
     * TASK-1378: the delete arms' collaborators for retiring the llm lane,
     * handed to [freeUp] by its DI call sites (the confirm activity's three
     * injected singletons; the debug SPI's), never hand-built: all three are
     * Hilt singletons. Null (the SPI's shared unit fakes) keeps the arm's
     * TASK-1223 shape, the path clear and pin scrub without the lane
     * consequences.
     */
    class LlmLaneRetirement(
        val modelActivator: ModelActivator,
        val shareTargetManager: ShareTargetManager,
        val shareShortcutManager: ShareShortcutManager,
    )

    /** The Keep arm: record the decision permanently, retire the notice.
     *  Deletes nothing. */
    suspend fun keep(context: Context, preferences: PreferencesManager) {
        preferences.saveRetiredModelChoice(CHOICE_KEEP)
        RetiredModelNotice.cancel(context)
    }

    /**
     * The Free arm: delete exactly the named artifacts (every name must be
     * in the frozen retired set; anything else is dropped, so a crafted
     * extra can never widen the delete), then clear the generic llm
     * modelPath preference when it pointed at or inside a deleted
     * artifact (no dangling active path may survive its own files, partial
     * pass included; the matching refinement pin naming llm is scrubbed
     * beside it, TASK-1333), and, when that path belonged to the ACTIVE llm
     * backend, deactivate the selection and retire the llm share surface
     * exactly like the delete arms (TASK-1378; a null [LlmLaneRetirement]
     * keeps the arm's pre-1378 shape for callers without the singletons),
     * and, only when the pass cleared every requested
     * artifact (a partial failure leaves the offer alive so the survivor
     * keeps its notice and retry surface), record the decision and retire
     * the notice. Returns the freed byte total: the bytes that actually
     * left the disk, also on a partial pass (a partially emptied survivor
     * contributes the bytes its own failed pass did remove, measured
     * before vs after; the boolean return only says something survived,
     * TASK-1277).
     */
    suspend fun freeUp(
        context: Context,
        preferences: PreferencesManager,
        names: Collection<String>,
        llmLaneRetirement: LlmLaneRetirement? = null,
    ): Long {
        val modelsDir = File(context.filesDir, RetiredModelDirs.MODELS_SUBDIR)
        var freed = 0L
        val deletedTargets = mutableListOf<File>()
        val requestedTargets = mutableListOf<File>()
        for (name in names.distinct()) {
            // The delete boundary: only frozen retired names are eligible.
            if (name !in RetiredModelDirs.allArtifactNames) continue
            val target = File(modelsDir, name)
            if (!target.exists()) continue
            requestedTargets += target
            val size = RetiredModelDirs.artifactSize(target)
            if (target.deleteRecursively()) {
                freed += size
                deletedTargets += target
                Log.i(TAG, "Freed retired model artifact '${target.name}' " +
                    "(${formatFileSize(size)})")
            } else {
                // TASK-1277: deleteRecursively may have removed some
                // children before failing; the count is the before/after
                // delta, not the boolean.
                freed += (size - RetiredModelDirs.artifactSize(target)).coerceAtLeast(0L)
                Log.w(TAG, "Failed to delete retired model artifact '${target.name}'")
            }
        }
        // The active path must never outlive its own files, so it clears
        // whenever anything actually went away, partial pass included.
        if (deletedTargets.isNotEmpty()) {
            clearDanglingActivePath(preferences, deletedTargets, llmLaneRetirement)
            // The decision is the one-time anchor, so it records only when
            // the pass actually cleared every requested artifact. The disk
            // re-check, not the delete return values, is the witness: a
            // partially deletable tree still exists, and a recorded choice
            // over it would strand the survivor with no notice, no card
            // and no retry surface.
            if (requestedTargets.none { it.exists() }) {
                preferences.saveRetiredModelChoice(CHOICE_FREE)
                RetiredModelNotice.cancel(context)
            }
        }
        return freed
    }

    /**
     * The scripted free arm (the debug SPI): scan, refuse when nothing
     * retired is present (a decision must not be recorded for a delete
     * that did not happen), else free the found artifacts. Answers null
     * when refused, the freed byte total otherwise; 0 means no bytes left
     * the disk (every pass failed without removing anything, or the found
     * artifacts were themselves empty; a fully successful empty delete
     * still records the decision). A partial pass answers the partial total
     * and records no decision either; the decision is recorded exactly
     * when no survivor remains. The confirm dialog rides the same
     * [freeUp]: its Delete records the decision only when the pass
     * cleared the found artifacts, so a delete that did not happen
     * records nothing there too.
     */
    suspend fun freeFoundIfPresent(
        context: Context,
        preferences: PreferencesManager,
        llmLaneRetirement: LlmLaneRetirement? = null,
    ): Long? {
        val found = RetiredModelDirs.scan(
            File(context.filesDir, RetiredModelDirs.MODELS_SUBDIR))
        if (found.isEmpty()) return null
        return freeUp(context, preferences, found.map { it.name }, llmLaneRetirement)
    }

    /** The generic llm modelPath is a FILE path. It dangles when it IS a
     *  deleted artifact's own path or lives inside a deleted directory;
     *  the path-prefix check covers both layouts without remembering the
     *  pre-deletion shape. */
    private suspend fun clearDanglingActivePath(
        preferences: PreferencesManager,
        deletedTargets: List<File>,
        llmLaneRetirement: LlmLaneRetirement?,
    ) {
        if (deletedTargets.isEmpty()) return
        val savedPath = preferences.modelPath.firstOrNull()
        if (savedPath == null) {
            // TASK-1378 (review F1): a blank path with llm selected is
            // ALREADY the incoherent state this arm closes (a pre-1378
            // partial free, or the heal lane, cleared the path without
            // resetting the backend), and the artifacts this pass deletes
            // are the model that lane would load; the retirement must fire
            // here too, or the recorded decision would strand the
            // selection with no retry surface left.
            retireLlmLaneIfActive(preferences, llmLaneRetirement)
            return
        }
        val active = File(savedPath).absolutePath
        val dangles = deletedTargets.any { deleted ->
            active == deleted.absolutePath ||
                active.startsWith(deleted.absolutePath + File.separator)
        }
        if (dangles) {
            preferences.clearModelPath()
            // TASK-1333: clearing the generic path retires the llm lane
            // outright, so a refinement pin naming llm would dead-end every
            // two-pass accurate-side load; mirror the delete arms' scrub.
            preferences.clearRefinementPinIfNaming(LlmTranscriptionBackend.BACKEND_ID)
            Log.i(TAG, "Cleared the active model path: it pointed inside a freed artifact")
            retireLlmLaneIfActive(preferences, llmLaneRetirement)
        }
    }

    /**
     * TASK-1378: the Free arm's parity with the delete arms. When the llm
     * lane was the ACTIVE backend and its model just went (a dangling path
     * this pass cleared, or a path already blank: the pre-1378 incoherent
     * state), the path handling alone is not enough: the selection would
     * surface a load error on next launch
     * instead of a coherent reset (the TASK-365 no-dangling-preference
     * contract [ModelActivator.deactivateLlm] closes for the delete arms),
     * and the llm share surface would stay offered. So on the llm lane the
     * arm deactivates and retires exactly like ModelViewModel's gemma delete
     * with no sibling variant: deactivate, alias off, shortcut refresh. The
     * gate reads the backend AFTER the clear (the selection preference is
     * independent of the path), and deactivateLlm never touches the
     * refinement pin, so the TASK-1333 scrub above keeps its shape; its
     * repeated clearModelPath is an idempotent rewrite of the same key, and
     * it also clears the llm drift flag (TASK-1358: the model is gone, a
     * stale flag has no one to warn, the delete arms' own rationale). A
     * null retirement keeps the arm's pre-1378 behavior (the SPI's shared
     * unit fakes have no singletons to pass).
     */
    private suspend fun retireLlmLaneIfActive(
        preferences: PreferencesManager,
        llmLaneRetirement: LlmLaneRetirement?,
    ) {
        if (llmLaneRetirement == null) return
        if (preferences.transcriptionBackend.first() != LlmTranscriptionBackend.BACKEND_ID) return
        llmLaneRetirement.modelActivator.deactivateLlm()
        llmLaneRetirement.shareTargetManager.onModelDeletedNow(LlmTranscriptionBackend.BACKEND_ID)
        llmLaneRetirement.shareShortcutManager.refresh()
        Log.i(TAG, "Deactivated the llm backend selection: its active model was freed")
    }
}

/**
 * TASK-1223: the notice's Keep action. Not exported and filterless, reached
 * only through its explicit PendingIntent (the wiped-imports receiver's
 * pattern). No goAsync: the one pref write rides the application scope.
 */
@AndroidEntryPoint
class RetiredModelCleanupReceiver : BroadcastReceiver() {

    @Inject lateinit var preferences: PreferencesManager
    @Inject @ApplicationScope lateinit var applicationScope: CoroutineScope

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_KEEP) return
        runCatching {
            applicationScope.launch(Dispatchers.IO) {
                runCatching { RetiredModelCleanup.keep(context.applicationContext, preferences) }
                    .onFailure { e -> Log.e(TAG, "Retired-model keep failed", e) }
            }
        }.onFailure { e -> Log.e(TAG, "Failed to launch the retired-model keep", e) }
    }

    companion object {
        private const val TAG = "RetiredModelCleanup"
        const val ACTION_KEEP = "com.antivocale.app.RETIRED_MODEL_KEEP"
    }
}
