package com.antivocale.app.util

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.util.Log
import com.antivocale.app.R

/**
 * Centralized definitions for the app's notification channels.
 *
 * Each enum entry encapsulates the channel ID, display name, description,
 * importance level, and badge preference. Using an enum ensures compile-time
 * safety for channel references and makes it easy to audit all channels
 * in one place.
 *
 * Android's [NotificationManager.createNotificationChannel] is idempotent —
 * calling [create] multiple times with the same values is a no-op.
 */
/**
 * Range review (REUSE): the can-this-notification-actually-post gate that
 * InferenceEnqueue, MemoryKillStartupCheck and ModelShortcutActivity each
 * hand-rolled - and drifted (the trampoline copy missed the
 * channel-blocked half, silently dropping the switch-FAILURE notice for
 * users who silenced the result channel). One gate, both predicates:
 * app-level denial and per-channel block.
 */
fun canPostNotification(context: android.content.Context, channel: AppNotificationChannel): Boolean {
    val nm = context.getSystemService(android.app.NotificationManager::class.java) ?: return false
    if (!nm.areNotificationsEnabled()) return false
    return nm.getNotificationChannel(channel.id)?.importance !=
        android.app.NotificationManager.IMPORTANCE_NONE
}

/**
 * Range review (REUSE): the best-effort post skeleton three sites
 * hand-rolled and drifted (one site contained only the notify, one
 * skipped without logging): create the channel, gate on
 * [canPostNotification] (NOT the result factory's postIfPermitted, whose
 * gate misses the channel-off case), log the skip, and contain the
 * notify so a notification failure never breaks the caller. [build] runs
 * only past the gate: the refused-summary arms build through the result
 * factory, whose init pays a channel-create IPC (the TASK-889 lesson).
 */
fun postBestEffort(
    context: Context,
    channel: AppNotificationChannel,
    id: Int,
    tag: String,
    build: () -> Notification,
) {
    runCatching {
        channel.create(context)
        if (canPostNotification(context, channel)) {
            context.getSystemService(NotificationManager::class.java)
                .notify(id, build())
        } else {
            Log.w(tag, "Notification $id skipped: notifications disabled")
        }
    }.onFailure { e ->
        Log.w(tag, "Failed to post notification $id", e)
    }
}

enum class AppNotificationChannel(
    val id: String,
    val nameResId: Int,
    val descriptionResId: Int,
    val importance: Int,
    val showBadge: Boolean
) {
    INFERENCE(
        id = "inference_channel",
        nameResId = R.string.notification_channel_inference,
        descriptionResId = R.string.notification_channel_inference_description,
        importance = NotificationManager.IMPORTANCE_LOW,
        showBadge = false
    ),
    TRANSCRIPTION_RESULT(
        id = "transcription_result_channel",
        nameResId = R.string.notification_channel_result,
        descriptionResId = R.string.notification_channel_result_description,
        importance = NotificationManager.IMPORTANCE_HIGH,
        showBadge = true
    ),
    /**
     * TASK-684: the generic interrupted-runs summary. IMPORTANCE_DEFAULT,
     * a step down from [TRANSCRIPTION_RESULT] on purpose: the proven
     * freezer suspension pops heads-up on the result channel, while this
     * honest-but-unproven close lands as a normal status-bar entry. Its
     * own channel also gives the user a system-level toggle (the in-app
     * preference gates it too, default on).
     */
    INTERRUPTED_RUNS(
        id = "interrupted_runs_channel",
        nameResId = R.string.notification_channel_interrupted_runs,
        descriptionResId = R.string.notification_channel_interrupted_runs_description,
        importance = NotificationManager.IMPORTANCE_DEFAULT,
        showBadge = true
    ),
    EXTRACTION(
        id = "extraction_channel",
        nameResId = R.string.notification_channel_extraction,
        descriptionResId = R.string.notification_channel_extraction_description,
        importance = NotificationManager.IMPORTANCE_LOW,
        showBadge = false
    ),
    TASKER_FALLBACK(
        id = "tasker_fallback_channel",
        nameResId = R.string.notification_channel_tasker_fallback,
        descriptionResId = R.string.notification_channel_tasker_fallback_description,
        importance = NotificationManager.IMPORTANCE_HIGH,
        showBadge = true
    ),
    /**
     * TASK-963: the wiped-import recovery notice (a platform storage
     * cleaner deleted an external model's files while its record
     * survived). IMPORTANCE_DEFAULT like [INTERRUPTED_RUNS]: informative,
     * not heads-up, and its own channel so the user can silence recovery
     * notices without touching result notifications. The Recover action
     * starts a multi-gigabyte download the USER chose to run, on whatever
     * network they can see when they tap.
     */
    MODEL_REPAIR(
        id = "model_repair_channel",
        nameResId = R.string.notification_channel_model_repair,
        descriptionResId = R.string.notification_channel_model_repair_description,
        importance = NotificationManager.IMPORTANCE_DEFAULT,
        showBadge = true
    );

    companion object {
        /**
         * TASK-272: channels removed from the enum whose system
         * registrations survive upgrades (the platform keeps them; they
         * would linger as dead toggles in the app's notification
         * settings). Called once at startup; deleting an absent channel
         * is a no-op.
         */
        private val REMOVED_CHANNEL_IDS = listOf(
            // The voice-note offer channel died with the offer mode; the
            // automatic form surfaces through the result channel.
            "voice_note_offer_channel",
        )

        fun cleanupRemovedChannels(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            REMOVED_CHANNEL_IDS.forEach { nm.deleteNotificationChannel(it) }
        }
    }

    /**
     * Creates (registers) this notification channel with the system.
     * Safe to call multiple times — Android ignores duplicate registrations
     * with identical configuration.
     */
    fun create(context: Context) {
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(id, context.getString(nameResId), importance).apply {
            description = context.getString(descriptionResId)
            setShowBadge(showBadge)
        }
        notificationManager.createNotificationChannel(channel)
    }
}
