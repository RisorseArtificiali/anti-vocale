package com.antivocale.app.receiver

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.antivocale.app.R
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.ShareShortcutManager
import com.antivocale.app.data.ShareTargetManager
import com.antivocale.app.data.catalog.RetiredModelDirs
import com.antivocale.app.di.ApplicationScope
import com.antivocale.app.transcription.ModelActivator
import com.antivocale.app.util.formatFileSize
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * TASK-1223: the retired-model notice's Free up space confirm. The
 * notification action targets THIS activity directly (API 31+ trampoline
 * rules forbid a receiver or service from starting one); a translucent,
 * not-exported activity holding one explicit dialog: what gets freed, its
 * size, Delete or Cancel. Cancel records nothing (the notice may re-offer
 * on a later scan); Delete drives the shared [RetiredModelCleanup.freeUp],
 * which frees exactly the named retired artifacts and records the decision
 * when the pass clears them all (a partial failure leaves the offer
 * alive).
 */
@AndroidEntryPoint
class RetiredModelConfirmActivity : ComponentActivity() {

    @Inject lateinit var preferences: PreferencesManager
    @Inject @ApplicationScope lateinit var applicationScope: CoroutineScope

    /** TASK-1378: the Free arm's llm-lane retirement collaborators (all
     *  Hilt singletons), handed to the shared freeUp so an active llm
     *  selection is deactivated and its share surface retired exactly like
     *  the Models-tab delete arms. */
    @Inject lateinit var modelActivator: ModelActivator
    @Inject lateinit var shareTargetManager: ShareTargetManager
    @Inject lateinit var shareShortcutManager: ShareShortcutManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The scan output can only ever contain frozen-set members, so the
        // requested names need no pre-filter of their own: narrowing the
        // scan to the asked-for names is the whole boundary check here
        // (freeUp enforces the frozen set again at delete time).
        val wanted = intent.getStringArrayListExtra(EXTRA_ARTIFACT_NAMES)?.toSet().orEmpty()
        // The scan walks a possibly multi-GB retired tree for the advisory
        // sizes, so it never touches the main thread; the dialog shows when
        // it returns.
        lifecycleScope.launch(Dispatchers.IO) {
            val artifacts = RetiredModelDirs.scan(
                java.io.File(filesDir, RetiredModelDirs.MODELS_SUBDIR))
                .filter { it.name in wanted }
            withContext(Dispatchers.Main) {
                if (isDestroyed || isFinishing) return@withContext
                if (artifacts.isEmpty()) {
                    // A stale notice tapped after the artifacts are gone (or
                    // a crafted extra naming nothing retired): nothing to
                    // confirm, no decision.
                    Log.i(TAG, "Confirm opened with no retired artifacts present; finishing")
                    finish()
                } else {
                    showConfirm(artifacts)
                }
            }
        }
    }

    private fun showConfirm(artifacts: List<RetiredModelDirs.RetiredArtifact>) {
        val total = artifacts.sumOf { it.sizeBytes }
        val namesLine = artifacts.joinToString(", ") { it.displayName }
        val body = getString(R.string.retired_model_confirm_text, namesLine, formatFileSize(total))
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.retired_model_confirm_title)
            .setMessage(body)
            .setPositiveButton(R.string.retired_model_delete) { dialog, _ ->
                dialog.dismiss()
                delete(artifacts.map { it.name })
            }
            .setNegativeButton(android.R.string.cancel) { dialog, _ ->
                dialog.dismiss()
                // No decision: the one-time anchor is the choice, so a
                // dismissal leaves the offer able to repost.
                finish()
            }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun delete(names: List<String>) {
        applicationScope.launch(Dispatchers.IO) {
            runCatching {
                RetiredModelCleanup.freeUp(
                    applicationContext, preferences, names,
                    RetiredModelCleanup.LlmLaneRetirement(
                        modelActivator, shareTargetManager, shareShortcutManager))
            }
                .onFailure { e -> Log.e(TAG, "Retired-model free failed", e) }
                .onSuccess { freed ->
                    Log.i(TAG, "Retired-model free completed (${formatFileSize(freed)})")
                }
            runOnUiThread { finish() }
        }
    }

    companion object {
        private const val TAG = "RetiredModelConfirm"

        /** The retired artifact BASE names (frozen-set members) to confirm
         *  and free. The activity re-filters against the frozen set, so an
         *  extra can never widen the delete. */
        const val EXTRA_ARTIFACT_NAMES = "com.antivocale.app.EXTRA_RETIRED_ARTIFACT_NAMES"

        fun intent(context: Context, artifactNames: List<String>): Intent =
            Intent(context, RetiredModelConfirmActivity::class.java).apply {
                putStringArrayListExtra(EXTRA_ARTIFACT_NAMES, ArrayList(artifactNames))
            }
    }
}
