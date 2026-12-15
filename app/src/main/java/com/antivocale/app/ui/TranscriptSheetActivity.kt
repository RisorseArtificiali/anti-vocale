package com.antivocale.app.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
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
import dagger.hilt.android.AndroidEntryPoint
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * TASK-1200 (TASK-1123 in-place reading 1/2): the translucent half-screen
 * transcript sheet. Launched ONLY by the result notification's content
 * PendingIntent (never the nav graph): the empty task affinity keeps it
 * out of the app's task, so it floats over whatever app the user was
 * reading and the sheet's dismissal (back, scrim tap, swipe-down: all
 * [ModalBottomSheet]'s onDismissRequest) plain [finish]es, returning to
 * that app without the main app ever appearing. The reading body is the
 * shared [TranscriptSheetContent], the same composable TASK-1201's
 * bubble expands.
 */
@AndroidEntryPoint
class TranscriptSheetActivity : ComponentActivity() {

    @Inject lateinit var preferencesManager: PreferencesManager
    @Inject lateinit var transcriptTextStore: TranscriptTextStore
    @Inject lateinit var logDao: LogDao

    companion object {
        const val EXTRA_TASK_ID = "task_id"
    }

    private var content by mutableStateOf<SheetContent?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val taskId = intent.getStringExtra(EXTRA_TASK_ID)
        if (taskId.isNullOrBlank()) {
            finish()
            return
        }
        setContent {
            val textScaleName by preferencesManager.textScalePreference.collectAsState(
                initial = PreferencesManager.DEFAULT_TEXT_SCALE)
            // The sheet follows the SYSTEM dark/light (it reads over other
            // apps, where the app-internal mode pin would look foreign);
            // the text-size step stays the user's app-wide preference.
            AntiVocaleTheme(mode = ThemeMode.SYSTEM,
                textScale = TextScale.fromName(textScaleName)) {
                SheetScaffold(content = content, onDismiss = ::finish)
            }
        }
        load(taskId)
    }

    /**
     * The row is the source of truth (the notification's baked text would
     * drift from edits and the TASK-598 annotation needs the cues anyway):
     * the full text and cues ride the parts seam's reader law, then the
     * TASK-598 surface derivation (annotatedOrStored) and the exit
     * signature resolve off-main like every other heavy read here. The
     * inline fast paths mirror LogsViewModel.fullTextOf's shape: a flag-0
     * row's columns ARE the whole payloads, so only a spilled row pays
     * the store's reassembly reads.
     */
    private fun load(taskId: String) {
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.Default) {
                val row = logDao.getByTaskId(taskId) ?: return@withContext null
                val text = if (row.resultInParts) {
                    transcriptTextStore.fullTextOf(taskId)
                } else {
                    row.result
                }
                val cues = transcriptTextStore.fullCuesOf(taskId)
                SheetContent(
                    transcript = SubtitleFormatter.annotatedOrStored(
                        text, TimedSegmentsConverter.fromJson(cues)),
                    summary = row.summary,
                    audioDurationSeconds = row.audioDurationSeconds,
                    senderName = row.senderName,
                    signature = TranscriptSignature.effectiveSpec(
                        preferencesManager, getString(R.string.signature_default_text)),
                )
            }
            if (loaded == null) finish() else content = loaded
        }
    }
}

/** Everything the sheet renders, loaded once from the row by taskId. */
private data class SheetContent(
    val transcript: String,
    val summary: String?,
    val audioDurationSeconds: Double,
    val senderName: String?,
    val signature: TranscriptSignature.Spec,
)

/**
 * The sheet itself: the codebase's [ModalBottomSheet] (the
 * VoiceNoteFolderGrantSheet idiom) owns the scrim, the drag handle, the
 * swipe-down settle and the back handling inside this translucent
 * window; every dismissal path routes to the one [onDismiss], which only
 * finishes the activity.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SheetScaffold(content: SheetContent?, onDismiss: () -> Unit) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        val loaded = content
        if (loaded == null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(SHEET_HEIGHT_FRACTION),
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
                modifier = Modifier
                    .fillMaxHeight(SHEET_HEIGHT_FRACTION)
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 16.dp),
            )
        }
    }
}

/** Half the screen: the task's own "translucent half-screen" contract. */
private const val SHEET_HEIGHT_FRACTION = 0.5f
