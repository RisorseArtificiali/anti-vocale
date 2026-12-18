package com.antivocale.app.ui

import android.os.Build
import com.antivocale.app.R

/**
 * TASK-1200 (TASK-1123 in-place reading 1/2): what a tap on the result
 * notification opens. SHEET shows the transcript in the translucent
 * half-screen [TranscriptSheetActivity] over the app the user was
 * reading; NOTIFICATION, the default since 2026-12-17, keeps the pre-1200
 * behavior (the main app's History with the row highlighted). BUBBLE
 * (TASK-1201) floats the result as an Android Bubble whose expanded view
 * renders the same
 * [com.antivocale.app.ui.components.TranscriptSheetContent] through
 * [BubbleActivity].
 */
enum class ReadingMode(val nameRes: Int) {
    NOTIFICATION(R.string.reading_mode_option_notification),
    SHEET(R.string.reading_mode_option_sheet),
    BUBBLE(R.string.reading_mode_option_bubble);

    companion object {
        /**
         * Unknown stored names fall back to the default, the same
         * resolution every enum preference here uses. TASK-1201: a stored
         * BUBBLE resolves to SHEET below [bubbleAvailableAt], so every
         * consumer (notification builder, repost, settings display) reads
         * one answer for what BUBBLE means on this device instead of each
         * layer re-deriving the degrade.
         */
        fun fromName(name: String?, sdkInt: Int = Build.VERSION.SDK_INT): ReadingMode {
            // Unknown/absent = the preference default (maintainer decision
            // 2026-12-17: NOTIFICATION; a corrupted or pre-choice value must
            // resolve the same way an unset one does).
            val resolved = entries.firstOrNull { it.name == name } ?: NOTIFICATION
            return if (resolved == BUBBLE && !bubbleAvailableAt(sdkInt)) SHEET else resolved
        }

        /**
         * TASK-1201: the one owner of the bubble's availability fact.
         * BUBBLE rides the conversation-shortcut chain the proven
         * mechanism needs (API 31+). [offeredAt] and [fromName]'s degrade
         * both derive from this.
         */
        fun bubbleAvailableAt(sdkInt: Int): Boolean =
            sdkInt >= Build.VERSION_CODES.S

        /**
         * TASK-1201: the settings dropdown's offered set (and the tour
         * picker's). Below the gate only the sheet and the plain
         * notification exist.
         */
        fun offeredAt(sdkInt: Int = Build.VERSION.SDK_INT): List<ReadingMode> =
            if (bubbleAvailableAt(sdkInt)) entries
            else entries.filter { it != BUBBLE }
    }
}
