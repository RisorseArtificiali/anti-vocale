package com.antivocale.app.service

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.antivocale.app.R
import com.antivocale.app.data.PerAppPreferencesManager
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.prefsOrDefault
import com.antivocale.app.transcription.AutoCopyPolicy
import com.antivocale.app.util.ClipboardWriter
import com.antivocale.app.util.ToastCompat
import com.antivocale.app.util.TranscriptSignature
import kotlinx.coroutines.flow.first

/**
 * TASK-1220: the ONE auto-copy delivery path. Both lanes (InferenceService
 * and TranscriptionNotificationListener) call [maybeCopy]; the previous
 * hand-synced private twins with their keep-in-sync comments are gone, and
 * the effective gate itself lives in [AutoCopyPolicy] (the pure, JVM-tested
 * object), so the decision cannot diverge between the lanes anymore.
 */
object TranscriptionAutoCopy {

    private const val TAG = "TranscriptionAutoCopy"

    /**
     * Copies [transcriptionText] to the clipboard when [AutoCopyPolicy] says
     * so: the global toggle's expressed state (null = never touched) against
     * [sourcePackage]'s per-app preference (the defaults when there is no
     * source app). The AI-disclaimer signature resolves through the caller's
     * preferences when the copy happens.
     *
     * @return true when the text was copied (rides the result notification
     *   subText, TASK-385).
     */
    suspend fun maybeCopy(
        context: Context,
        preferencesManager: PreferencesManager,
        perAppPreferencesManager: PerAppPreferencesManager,
        transcriptionText: String,
        sourcePackage: String?,
    ): Boolean {
        val globalExplicit = preferencesManager.autoCopyEnabledExplicit.first()
        // The per-app read is skipped when its value cannot matter (an
        // explicit global OFF blocks regardless); prefsOrDefault is the ONE
        // per-app-prefs-with-defaults read (TASK-757).
        val perAppAutoCopy = if (globalExplicit == false) false
        else perAppPreferencesManager.prefsOrDefault(sourcePackage).autoCopy

        if (!AutoCopyPolicy.shouldCopy(globalExplicit, perAppAutoCopy)) return false

        // TASK-647: the clipboard is an exit surface; the signature (when
        // enabled) rides exactly here, and the write itself is the shared
        // ClipboardWriter.
        val sig = TranscriptSignature.effectiveSpec(
            preferencesManager, context.getString(R.string.signature_default_text))
        ClipboardWriter.copy(
            context,
            context.getString(R.string.clipboard_label_transcription),
            TranscriptSignature.apply(transcriptionText, sig.text, sig.position))
        Log.i(TAG, "Auto-copied transcription (${transcriptionText.length} chars), source=$sourcePackage, globalExplicit=$globalExplicit, perApp=$perAppAutoCopy")
        Handler(Looper.getMainLooper()).post {
            ToastCompat.show(context, R.string.copied_to_clipboard)
        }
        return true
    }
}
