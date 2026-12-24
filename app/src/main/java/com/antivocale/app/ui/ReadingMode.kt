package com.antivocale.app.ui

import android.app.NotificationManager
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
         * both derive from this. TASK-1221 note: a caller using this as
         * the guard for RAW API 31 calls (SettingsTab's reader of the
         * two bubble gates) must compare SDK_INT inline instead: lint's
         * NewApi does not follow a parameterized helper guard, and the
         * androidx annotation has no Kotlin value-parameter target to
         * teach it.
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

        /**
         * TASK-1221: whether the reading-mode picker shows its system
         * bubble-gate hint. Pure and JVM-pinned in ReadingModeTest; the
         * call site owns only the reads. The DETECTABLE system gates where
         * BUBBLE is offered are [NotificationManager.areBubblesEnabled] and
         * [NotificationManager.getBubblePreference] (both API 31, verified
         * against the Android docs; the full record with URLs is in the
         * TASK-1221 notes), so below [bubbleAvailableAt] the reads do not
         * exist and there is no hint. Nulls are a failed read: the hint
         * shows only on a gate the system positively reports as closed,
         * never on a guess. SELECTED counts as closed because only
         * BUBBLE_PREFERENCE_ALL floats a result without the user first
         * tapping the shade's bubble affordance. The OEM-only master
         * switch (ColorOS, device-proven 2026-12-10) is invisible to
         * every framework read, so even an open gate never promises a
         * rendered bubble: the hint's copy must not promise one either.
         */
        fun bubbleGateHintVisible(
            mode: ReadingMode,
            bubblesFeatureEnabled: Boolean?,
            appBubblePreference: Int?,
            sdkInt: Int = Build.VERSION.SDK_INT,
        ): Boolean =
            mode == BUBBLE &&
                bubbleAvailableAt(sdkInt) &&
                (bubblesFeatureEnabled == false ||
                    (appBubblePreference != null &&
                        appBubblePreference != NotificationManager.BUBBLE_PREFERENCE_ALL))
    }
}
