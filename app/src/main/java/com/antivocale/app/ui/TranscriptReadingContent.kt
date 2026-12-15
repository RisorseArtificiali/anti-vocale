package com.antivocale.app.ui

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.antivocale.app.R
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.local.LogDao
import com.antivocale.app.data.local.TimedSegmentsConverter
import com.antivocale.app.data.local.TranscriptTextStore
import com.antivocale.app.ui.components.TranscriptSheetContent
import com.antivocale.app.ui.theme.AntiVocaleTheme
import com.antivocale.app.ui.theme.TextScale
import com.antivocale.app.ui.theme.ThemeMode
import com.antivocale.app.ui.theme.fromName
import com.antivocale.app.util.SubtitleFormatter
import com.antivocale.app.util.TranscriptSignature
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * TASK-1201: everything an in-place reading host ([TranscriptSheetActivity],
 * [BubbleActivity]) renders for one row. The row is the source of truth
 * (the notification's baked text would drift from edits and the TASK-598
 * annotation needs the cues anyway).
 */
data class TranscriptReadingContent(
    val transcript: String,
    val summary: String?,
    val audioDurationSeconds: Double,
    val senderName: String?,
    val signature: TranscriptSignature.Spec,
)

/**
 * TASK-1201: the ONE row-to-content load both reading hosts share. Before
 * the bubble the derivation lived inside the sheet; a second copy for the
 * bubble host would have duplicated the parts-seam reads and the TASK-598
 * surface derivation, the exact drift class the reading-surface law
 * exists to close.
 *
 * The full text and cues ride the parts seam's reader law
 * ([TranscriptTextStore.fullTextOfRow]), then the TASK-598 surface
 * derivation (annotatedOrStored) and the exit signature resolve off-main
 * like every other heavy read here.
 */
class TranscriptReadingLoader @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferencesManager: PreferencesManager,
    private val transcriptTextStore: TranscriptTextStore,
    private val logDao: LogDao,
) {
    /** Null when no row carries [taskId]: the caller finishes. */
    suspend fun load(taskId: String): TranscriptReadingContent? =
        withContext(Dispatchers.Default) {
            val row = logDao.getByTaskId(taskId) ?: return@withContext null
            val text = transcriptTextStore.fullTextOfRow(row)
            val cues = transcriptTextStore.fullCuesOf(taskId)
            TranscriptReadingContent(
                transcript = SubtitleFormatter.annotatedOrStored(
                    text, TimedSegmentsConverter.fromJson(cues)),
                summary = row.summary,
                audioDurationSeconds = row.audioDurationSeconds,
                senderName = row.senderName,
                signature = TranscriptSignature.effectiveSpec(
                    preferencesManager, context.getString(R.string.signature_default_text)),
            )
        }
}

/**
 * TASK-1201: the reading hosts' shared render glue, so the spinner, the
 * null-row placeholder, and the [TranscriptSheetContent] call exist once.
 * The host owns only the window chrome and passes its sizing [modifier].
 */
@Composable
fun TranscriptReadingBody(content: TranscriptReadingContent?, modifier: Modifier) {
    val loaded = content
    if (loaded == null) {
        Box(
            modifier = modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center,
        ) {
            CircularProgressIndicator(modifier = Modifier.size(40.dp))
        }
    } else {
        TranscriptSheetContent(
            transcript = loaded.transcript,
            summary = loaded.summary,
            audioDurationSeconds = loaded.audioDurationSeconds,
            senderName = loaded.senderName,
            signature = loaded.signature,
            modifier = modifier,
        )
    }
}

/**
 * The reading hosts' shared theme law: the SYSTEM dark/light (these hosts
 * read over other apps, where the app-internal mode pin would look
 * foreign); the text-size step stays the user's app-wide preference.
 */
@Composable
fun TranscriptReadingTheme(
    preferencesManager: PreferencesManager,
    content: @Composable () -> Unit,
) {
    val textScaleName by preferencesManager.textScalePreference.collectAsState(
        initial = PreferencesManager.DEFAULT_TEXT_SCALE)
    AntiVocaleTheme(mode = ThemeMode.SYSTEM,
        textScale = TextScale.fromName(textScaleName)) {
        content()
    }
}
