package com.antivocale.app.ui

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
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

        /**
         * TASK-1207 (reuse review): the ONE sheet-launch intent builder,
         * shared by the result notification's content PendingIntent and the
         * debug SPI's op=sheet_open, so the scripted trial fires exactly the
         * intent a notification tap fires. CLEAR_TOP (the code-review
         * anti-stacking fix): standard launchMode would otherwise STACK a
         * new sheet for every launch while one is showing, and dismissing
         * the newest would reveal a stale older sheet instead of the source
         * app; with standard mode CLEAR_TOP destroys and recreates, so
         * onCreate re-reads the fresh task id.
         */
        fun launchIntent(context: Context, taskId: String): Intent =
            Intent(context, TranscriptSheetActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(EXTRA_TASK_ID, taskId)
    }

    private var content by mutableStateOf<TranscriptReadingContent?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        applyBackgroundBlur()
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
    /**
     * TASK-1207 contrast fix (maintainer trial: with the bleed now visible,
     * the transcript competed with the underlying app's colors). Blur what
     * is behind this window (frosted glass): the background stays
     * perceptibly there but stops carrying readable structure under the
     * transcript. API 31+ (the blur API floor) and only when the device
     * actually renders cross-window blurs; below 31, or with blurs
     * disabled, the window stays as shipped (the 0.92 panel over a crisp
     * background).
     */
    private fun applyBackgroundBlur() {
        // Code review: the API-31 property read must sit BEHIND the SDK
        // gate; evaluated as shouldBlurBehind's argument it ran on every
        // onCreate and crashed with NoSuchMethodError on minSdk..30.
        if (Build.VERSION.SDK_INT < 31) return
        if (!shouldBlurBehind(
                Build.VERSION.SDK_INT,
                windowManager.isCrossWindowBlurEnabled,
            )
        ) {
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
        window.attributes = window.attributes.apply {
            blurBehindRadius = (BLUR_BEHIND_RADIUS_DP * resources.displayMetrics.density).toInt()
        }
    }
}

/** The blur gate: API floor + the device's own cross-window blur support. */
internal fun shouldBlurBehind(sdkInt: Int, crossWindowBlurEnabled: Boolean): Boolean =
    sdkInt >= 31 && crossWindowBlurEnabled

/** Frosted-glass radius; large enough to erase text-sized structure. */
internal const val BLUR_BEHIND_RADIUS_DP = 48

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
        // TASK-1207 (altitude review): the 0.92-alpha container defeats M3's
        // contentColorFor exact-equality match, so LocalContentColor lands
        // Unspecified for the whole sheet subtree and any future text node
        // without an explicit color would paint black in dark mode (the
        // body's explicit textColor is the belt; this is the braces).
        contentColor = MaterialTheme.colorScheme.onSurface,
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
