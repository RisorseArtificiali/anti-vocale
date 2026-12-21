package com.antivocale.app.data

import androidx.compose.runtime.Immutable

/**
 * Notification preferences for a specific app.
 *
 * Each app can have different notification behaviors:
 * - autoCopy: Automatically copy transcription to clipboard (useful for WhatsApp)
 * - showShareAction: Show share button in notification (useful for Telegram)
 * - notificationSound: Which notification sound to play
 * - quickShareBack: Use one-tap "Send to [App]" vs share sheet picker
 *
 * @param autoCopy Whether to auto-copy transcription to clipboard
 * @param showShareAction Whether to show share button in notification
 * @param notificationSound Notification sound identifier
 * @param quickShareBack Whether to use Quick Share Back (direct app open)
 */
@Immutable
data class AppNotificationPreferences(
    val autoCopy: Boolean,
    val showShareAction: Boolean,
    val notificationSound: String,
    val quickShareBack: Boolean = false
) {
    companion object {
        /**
         * Default sound identifier
         */
        const val DEFAULT_SOUND = "default"

        /** The field-for-field shared body of the messaging-family defaults. */
        private fun messagingDefaults() = AppNotificationPreferences(
            autoCopy = false,
            showShareAction = true,
            notificationSound = DEFAULT_SOUND,
            quickShareBack = true
        )

        /**
         * Default preferences for WhatsApp. TASK-1219: auto-copy is OFF by
         * default. The old ON default defeated the global "Auto-Copy
         * Transcription" toggle for every SHARED WhatsApp voice note (the
         * effective gate is global OR per-app; automatic background notes
         * never auto-copy), so users who switched the global toggle off
         * still had shared transcripts land on the clipboard; a user
         * reported exactly that as a privacy problem. Auto-copy stays
         * available per app for anyone who turns it on; a one-shot
         * migration clears stored keys captured from the old default.
         */
        fun whatsappDefaults() = messagingDefaults()

        /**
         * Default preferences for Telegram (share action enabled)
         */
        fun telegramDefaults() = messagingDefaults()

        /**
         * Default preferences for unknown/fallback apps
         */
        fun default() = AppNotificationPreferences(
            autoCopy = false,
            showShareAction = true,
            notificationSound = DEFAULT_SOUND,
            quickShareBack = false
        )
    }
}
