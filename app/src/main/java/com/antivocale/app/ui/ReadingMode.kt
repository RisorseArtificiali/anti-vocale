package com.antivocale.app.ui

import com.antivocale.app.R

/**
 * TASK-1200 (TASK-1123 in-place reading 1/2): what a tap on the result
 * notification opens. SHEET, the default, shows the transcript in the
 * translucent half-screen [TranscriptSheetActivity] over the app the
 * user was reading; NOTIFICATION keeps the pre-1200 behavior (the main
 * app's History with the row highlighted). BUBBLE joins from TASK-1201
 * and renders the same [com.antivocale.app.ui.components.TranscriptSheetContent]
 * as its expanded view; its value joins this enum then.
 */
enum class ReadingMode(val nameRes: Int) {
    NOTIFICATION(R.string.reading_mode_option_notification),
    SHEET(R.string.reading_mode_option_sheet);

    companion object {
        /** Unknown stored names fall back to the default, the same
         *  resolution every enum preference here uses. */
        fun fromName(name: String?): ReadingMode =
            entries.firstOrNull { it.name == name } ?: SHEET
    }
}
