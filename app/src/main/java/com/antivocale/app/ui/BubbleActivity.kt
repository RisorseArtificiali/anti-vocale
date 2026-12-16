package com.antivocale.app.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.antivocale.app.data.PreferencesManager
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * TASK-1201 (TASK-1124 in-place reading 2/2): the expanded view of the
 * result bubble. Launched ONLY by the system from the notification's
 * [android.app.Notification.BubbleMetadata] (the manifest entry carries
 * resizeableActivity + allowEmbedded, the two flags without which the
 * system silently posts a plain notification instead). The reading body
 * is the shared [TranscriptSheetContent] the translucent sheet renders,
 * loaded by the shared [TranscriptReadingLoader]; the host owns only the
 * window chrome (the system draws the bubble container and its collapse
 * and close controls).
 *
 * Dismissal matches the sheet's semantics: every path plain [finish]es,
 * collapsing or dismissing the bubble. No [android.app.enableEdgeToEdge]
 * call on purpose: the bubble window has no system bars to go
 * edge-to-edge with, and the default decor insets keep the content clear
 * of the system's bubble controls.
 */
@AndroidEntryPoint
class BubbleActivity : ComponentActivity() {

    @Inject lateinit var preferencesManager: PreferencesManager
    @Inject lateinit var readingLoader: TranscriptReadingLoader

    companion object {
        const val EXTRA_TASK_ID = "task_id"
    }

    private var content by mutableStateOf<TranscriptReadingContent?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val taskId = intent.getStringExtra(EXTRA_TASK_ID)
        if (taskId.isNullOrBlank()) {
            finish()
            return
        }
        setContent {
            TranscriptReadingTheme(preferencesManager) {
                BubbleHost(content = content)
            }
        }
        lifecycleScope.launch {
            // TASK-1207: the same live-refresh law as the sheet (the bubble
            // is a reading surface too; a frozen snapshot showed the launch
            // text forever). The bubble just vanishes when the row is gone.
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                refreshReadingWhileActive(
                    taskId = taskId,
                    load = readingLoader::load,
                    probe = readingLoader::probeRefreshState,
                    onUpdate = { content = it },
                    onRowMissing = { finish() },
                )
            }
        }
    }
}

/** The expanded panel: an opaque surface filling the bubble window. */
@Composable
private fun BubbleHost(content: TranscriptReadingContent?) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.surface,
    ) {
        TranscriptReadingBody(
            content,
            Modifier
                .fillMaxSize()
                .padding(20.dp),
        )
    }
}
