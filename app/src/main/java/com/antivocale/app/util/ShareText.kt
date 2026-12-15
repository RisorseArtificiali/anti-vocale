package com.antivocale.app.util

import android.content.Context
import android.content.Intent

/**
 * TASK-1200: the single owner of the activity-context plain-text share
 * chooser (the History row's share lane, hoisted from HistoryTab when the
 * transcript sheet became the second caller). The caller passes the FINAL
 * text: the TASK-647/650 exit-surface signature stays at each caller's
 * single owner, exactly like [ClipboardWriter].
 *
 * No NEW_TASK flag: from an Activity the chooser shares that activity's
 * task (the lane's shipped behavior). PendingIntent and receiver share
 * sites cannot use a Context-derived chooser at all and build their own
 * flagged intents; they are deliberately not callers.
 */
object ShareText {

    fun plainText(context: Context, content: String) {
        val sendIntent = Intent().apply {
            action = Intent.ACTION_SEND
            putExtra(Intent.EXTRA_TEXT, content)
            type = "text/plain"
        }
        context.startActivity(
            Intent.createChooser(sendIntent, context.getString(com.antivocale.app.R.string.share_transcription)))
    }
}
