package com.antivocale.app.ui

import android.content.Intent
import android.os.Bundle
import android.util.Log
import com.antivocale.app.MainActivity
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.antivocale.app.data.PreferencesManager
import dagger.hilt.android.AndroidEntryPoint
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * TASK-1200 (TASK-1123 in-place reading 1/2): the translucent half-screen
 * transcript sheet. Launched by the result notification's content
 * PendingIntent AND the progressive interim's content PendingIntent
 * (never the nav graph): the empty task affinity keeps it
 * out of the app's task, so it floats over whatever app the user was
 * reading and the sheet's dismissal (back, scrim tap, swipe-down: all
 * [ModalBottomSheet]'s onDismissRequest) plain [finish]es, returning to
 * that app without the main app ever appearing. The reading body is the
 * shared [TranscriptSheetContent]; the row load is the shared
 * [TranscriptReadingLoader] (TASK-1201: the bubble host reads the same
 * way).
 */
@AndroidEntryPoint
class TranscriptSheetActivity : ComponentActivity() {

    @Inject lateinit var preferencesManager: PreferencesManager
    @Inject lateinit var readingLoader: TranscriptReadingLoader

    companion object {
        const val EXTRA_TASK_ID = "task_id"
    }

    private var content by mutableStateOf<TranscriptReadingContent?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val taskId = intent.getStringExtra(EXTRA_TASK_ID)
        if (taskId.isNullOrBlank()) {
            finish()
            return
        }
        setContent {
            TranscriptReadingTheme(preferencesManager) {
                SheetScaffold(content = content, onDismiss = ::finish)
            }
        }
        lifecycleScope.launch {
            // TASK-1207: the live refresh is state-driven (fable refuted the
            // text-stagnation stop: chunks arrive every 20-50s, so the old
            // loop froze the sheet after ~4s). repeatOnLifecycle(STARTED):
            // a backgrounded sheet stops reading the database entirely.
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                refreshReadingWhileActive(
                    taskId = taskId,
                    load = readingLoader::load,
                    probe = readingLoader::probeRefreshState,
                    onUpdate = { content = it },
                    onRowMissing = {
                        Log.w(TAG, "Sheet row not found (deleted mid-run?), opening the main app")
                        startActivity(Intent(this@TranscriptSheetActivity, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        finish()
                    },
                )
            }
        }
    }
}

/**
 * The sheet itself: the codebase's [ModalBottomSheet] (the
 * VoiceNoteFolderGrantSheet idiom) owns the scrim, the drag handle, the
 * swipe-down settle and the back handling inside this translucent
 * window; every dismissal path routes to the one [onDismiss], which only
 * finishes the activity.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SheetScaffold(content: TranscriptReadingContent?, onDismiss: () -> Unit) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        // TASK-1207: ColorOS renders the default container/scrim opaque;
        // set both explicitly to semi-transparent values so the sheet
        // shows the app behind it on every OEM.
        containerColor = MaterialTheme.colorScheme.surface.copy(alpha = SHEET_CONTAINER_ALPHA),
        scrimColor = Color.Black.copy(alpha = SHEET_SCRIM_ALPHA),
    ) {
        TranscriptReadingBody(
            content,
            Modifier
                .fillMaxHeight(SHEET_HEIGHT_FRACTION)
                .padding(horizontal = 20.dp)
                .padding(bottom = 16.dp),
        )
    }
}

/** Half the screen: the task's own "translucent half-screen" contract. */
private const val SHEET_HEIGHT_FRACTION = 0.5f

/** TASK-1207: explicit translucent values, extracted for JVM testability. */
internal const val SHEET_CONTAINER_ALPHA = 0.92f
internal const val SHEET_SCRIM_ALPHA = 0.3f

private const val TAG = "TranscriptSheet"
