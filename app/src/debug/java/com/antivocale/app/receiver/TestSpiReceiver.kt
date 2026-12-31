package com.antivocale.app.receiver

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.antivocale.app.ui.AppNavigation
import com.antivocale.app.BuildConfig
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.testing.TestSpiOps
import com.antivocale.app.util.CrashReporter
import com.antivocale.app.util.onFailureRethrowingCancel
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Test SPI for debug builds (TASK-409): a direct broadcast seam to read and
 * write the app's testable state, replacing the dozens of adb UI-driving
 * calls a device-test session otherwise burns on preference and model
 * inspection. Not a product feature.
 *
 * Registered ONLY by the debug manifest overlay (src/debug/AndroidManifest.xml),
 * so release builds of both flavors contain neither this receiver nor its
 * TEST_SPI intent filter; [BuildConfig.DEBUG] is a second, runtime gate. The
 * op handling lives in [TestSpiOps] (main source set) so the shared unit-test
 * suite compiles against it for every variant.
 *
 * Usage via adb (full op table in docs/testing-spi.md):
 *   adb shell am broadcast -a com.antivocale.app.TEST_SPI --es op get
 *
 * Responses go out on BOTH channels as one line of JSON:
 *  - resultCode RESULT_OK + setResultData (an `am broadcast` completion may
 *    surface it),
 *  - Log.i("TestSpi", json) as the always-works channel
 *    (adb shell logcat -s TestSpi:I).
 *
 * Transcription is deliberately NOT one of the ops: it already has a
 * production broadcast (TaskerRequestReceiver, com.antivocale.app.PROCESS_REQUEST).
 */
@AndroidEntryPoint
class TestSpiReceiver : BroadcastReceiver() {

    @Inject lateinit var preferencesManager: PreferencesManager
    @Inject lateinit var externalModelStore: ExternalModelStore
    @Inject lateinit var importer: com.antivocale.app.data.ExternalModelImportOperations
    @Inject lateinit var voiceNoteIdentityCache: com.antivocale.app.receiver.VoiceNoteIdentityCache
    @Inject lateinit var backendManager: com.antivocale.app.transcription.TranscriptionBackendManager
    @Inject lateinit var backendRegistry: com.antivocale.app.transcription.BackendRegistry
    // TASK-826: the armed flag behind op=voice_note_state.
    @Inject lateinit var voiceNoteDetectionCoordinators: com.antivocale.app.data.VoiceNoteDetectionCoordinators
    // TASK-911: the search and log ops run the History queries without UI.
    @Inject lateinit var logDao: com.antivocale.app.data.local.LogDao
    // TASK-912: the voice_note_simulate op drives the auto-transcriber.
    @Inject lateinit var voiceNoteAutoTranscriber: com.antivocale.app.data.VoiceNoteAutoTranscriber
    // TASK-1037: the session ops (state reads the store; pause and resume
    // dispatch through the service and need only the appContext).
    @Inject lateinit var sessionDao: com.antivocale.app.data.local.SessionDao
    // TASK-1122: the search op's similar arm reassembles spilled rows
    // through the same seam the ViewModel uses.
    @Inject lateinit var transcriptTextStore: com.antivocale.app.data.local.TranscriptTextStore
    // TASK-912: the benchmark ops drive the ONE coordinator the dialog's
    // ViewModel relays, so the op and the button measure the same thing.
    @Inject lateinit var benchmarkCoordinator: com.antivocale.app.benchmark.BenchmarkCoordinator
    // TASK-1159: op=models_state reads the device-fit chip selection from
    // the same process-singleton holder the Model tab's ViewModel exposes.
    @Inject lateinit var modelsSurfaceState: com.antivocale.app.ui.viewmodel.ModelsSurfaceState
    // TASK-1346: op=revision_plant / op=revision_state ride the SAME holder
    // the ModelViewModel's gesture and update state machine write.
    @Inject lateinit var revisionNoticesState: com.antivocale.app.ui.viewmodel.RevisionNoticesState
    // TASK-984: op=import dispatches on the process-lifetime scope instead of
    // holding the broadcast window for a multi-minute download (two am_kills
    // at ~300s were the evidence; see TestSpiOps' asyncImportScope KDoc).
    @Inject
    @com.antivocale.app.di.ApplicationScope
    lateinit var appScope: CoroutineScope

    /** TASK-1335: the deferred orphan sweep log_delete arms (the singleton;
     *  the broadcast window never carries the grace, the process scope does). */
    @Inject
    lateinit var orphanSweeper: com.antivocale.app.data.StagedAudioOrphanSweeper

    /** TASK-1378: the retired-model free op's llm-lane retirement
     *  collaborators (the same singletons the confirm activity injects). */
    @Inject
    lateinit var modelActivator: com.antivocale.app.transcription.ModelActivator

    @Inject
    lateinit var shareTargetManager: com.antivocale.app.data.ShareTargetManager

    @Inject
    lateinit var shareShortcutManager: com.antivocale.app.data.ShareShortcutManager

    // TASK-1125 slice 5: op=address_probe's model lane, the orchestrator's
    // own adapter (the SAME load bracket the punctuation and summary
    // passes ride; no second owner of the Gemma engine).
    @Inject
    lateinit var transcriptionOrchestrator: com.antivocale.app.transcription.TranscriptionOrchestrator

    companion object {
        /** TASK-984: single-sourced in TestSpiOps (the async import arm in
         *  main logs on the same channel; a twin literal there could drift
         *  and split the channel the docs tell scripts to filter on). */
        val TAG = TestSpiOps.SPI_LOG_TAG
        const val ACTION_TEST_SPI = "com.antivocale.app.TEST_SPI"

        // String extras, mirroring the Tasker receiver's extras style.
        const val EXTRA_OP = "op"
        const val EXTRA_KEY = "key"
        const val EXTRA_VALUE = "value"

        /** Catalog entry id; required by op=set key=sherpa_path. */
        const val EXTRA_ENTRY = "entry"
        const val EXTRA_URL = "url"
        const val EXTRA_FAMILY = "family"
        /** TASK-911: op=search arm, literal (default) or similar. */
        const val EXTRA_MODE = "mode"
        const val EXTRA_MODEL_TYPE = "model_type"
        /** Schema-1 index-metadata transport for op=import (TASK-912 parity). */
        const val EXTRA_LICENCE = "licence"
        const val EXTRA_STREAMING = "streaming"
        /** TASK-1346: op=revision_plant's declared revision fingerprint and
         *  optional byte size (the drifted file's remote figures). */
        const val EXTRA_SHA256 = "sha256"
        const val EXTRA_SIZE = "size"
        /** TASK-1125 step 1: op=text_links locale hint, comma separated
         *  BCP 47 tags overriding the device locale list in the request. */
        const val EXTRA_LOCALES = "locales"

        /** TASK-486: navigation destination; required by op=nav. */
        const val EXTRA_DEST = "dest"

        /** TASK-815: optional scroll spec for op=nav (top|bottom|+N/-N). */
        const val EXTRA_SCROLL = "scroll"

        /** TASK-826: op=voice_note_grant_open (no extras; the activity
         *  opens the same folder picker the Settings row uses). */
        const val OP_VOICE_NOTE_GRANT_OPEN = "voice_note_grant_open"

        /** TASK-912: op=notify_action value=<action> fires a
         *  NotificationActionReceiver action (see handleNotifyAction for
         *  the name table); the other broadcast extras ride along. */
        const val OP_NOTIFY_ACTION = "notify_action"

        /** TASK-912: op=share_open value=<file uri> mode=<mime, default
         *  audio/ogg> starts the share-target flow on a staged file. */
        const val OP_SHARE_OPEN = "share_open"

        /** TASK-912 (TASK-1207 trial loop): op=sheet_open value=<task id>
         *  starts the reading sheet for a history row, the same activity the
         *  result notification's content intent launches. Receiver-side like
         *  nav: an activity start is beyond the JVM-pure ops engine. */
        const val OP_SHEET_OPEN = "sheet_open"

        /**
         * The receiver-side ops' one JSON envelope builder (the ops engine
         * builds its own per op): every outcome, startActivity failures
         * included, answers with one line of JSON on both channels, and a
         * body with quotes/backslashes must not produce malformed JSON.
         * The SPI grant activity shares it (TASK-826 review: three inline
         * copies were two too many). TASK-984: the implementation lives in
         * TestSpiOps' companion (main source set), because the async import
         * arm also builds outcome envelopes there and the channel contract
         * must have ONE owner; these are one-line delegates so the existing
         * call sites and the grant activity stay untouched.
         */
        internal fun ack(op: String, body: org.json.JSONObject.() -> Unit = {}): String =
            TestSpiOps.ack(op, body)

        /** The always-works channel as a one-liner for the activity too. */
        internal fun logSpi(op: String, result: String) {
            TestSpiOps.logSpi(op, result)
        }
    }

    /**
     * TASK-826: op=voice_note_grant_open. Starts the debug grant activity,
     * which fires the SAME OpenDocumentTree picker the Settings row uses
     * (initial URI included) and runs the shared acceptance policy on the
     * result. The DocumentsUI USE-THIS-FOLDER tap is the one gesture the
     * OS genuinely requires; after it the persisted grant survives
     * reinstalls, so a scripted trial never navigates Settings again.
     * Like nav, receiver-side: an activity start is beyond the JVM-pure
     * ops engine. The op is deliberately absent from TestSpiOps.OPS.
     */
    private fun handleVoiceNoteGrantOpen(context: Context, sourceToken: String?): String =
        runCatching {
            context.startActivity(
                android.content.Intent(
                    context, com.antivocale.app.testing.VoiceNoteGrantSpiActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    // WhatsApp Business support: value=whatsapp_business
                    // grants the Business slot; absent = WhatsApp.
                    .putExtra(com.antivocale.app.testing.VoiceNoteGrantSpiActivity.EXTRA_SOURCE, sourceToken)
            )
            ack(OP_VOICE_NOTE_GRANT_OPEN) {
                put("launched", true)
                // Review F5: name the slot; dual-slot trials must tell the
                // acks apart (absent token = the WhatsApp default).
                put("source", sourceToken ?: "whatsapp")
                put("note", "confirm USE THIS FOLDER in the DocumentsUI dialog; " +
                    "op=voice_note_state reports grantHeld/armed after")
            }
        }.getOrElse { e ->
            ack(OP_VOICE_NOTE_GRANT_OPEN) {
                put("error", "grant picker failed to launch: ${e.message ?: e.javaClass.simpleName}")
            }
        }

    /**
     * TASK-912: op=notify_action value=<action> forwards to
     * [NotificationActionReceiver] the same broadcast a notification
     * button's PendingIntent delivers (value names the action: the nine
     * NotificationActionReceiver names copy, share, share_back,
     * use_subtitles, transcribe_audio, dismiss_choice, rerun_suspended,
     * page_prev, page_next, plus the wiped pair the slice D arm below
     * forwards to its own target). Every OTHER extra on the
     * incoming intent rides verbatim, so a script supplies task_id,
     * file_path or transcription_text exactly as the factory baked them
     * (op=notifications reads the live ones back). Receiver-side: a
     * broadcast send is beyond the JVM-pure ops engine, like nav.
     *
     * TASK-1159 slice D: forget_wiped and recover_wiped name the
     * wiped-imports notice's two quick actions. The Forget action's
     * PendingIntent is a [WipedImportRepairReceiver] broadcast, and the
     * op rides the SAME factory intent (forgetIntent, the ONE forget
     * dispatch its KDoc names: the notification's PendingIntent and the
     * banner's button are its existing riders). The CURRENT notice's
     * Recover PendingIntent addresses WipedImportRepairService directly;
     * the op rides the receiver's supported router arm (the path a staler
     * Recover PendingIntent takes), which startForegroundService's the
     * same repair intent into the same service. The forwarded intent is
     * the notification's own shape (NO extras: the notification tap
     * carries none, and the banner's in-app-origin Forget variant is an
     * in-app button, not a notification action). fired=true means the
     * broadcast was delivered, the same honesty the nine names above
     * carry: the receiver's own arms handle a nothing-dangling tap as
     * their documented no-op, and a receiver-context FGS start can hit the
     * API 31+ background restriction exactly like transcribe_file's
     * documented class (the recover arm logs it).
     */
    private fun handleNotifyAction(context: Context, intent: Intent): String {
        val name = intent.getStringExtra(EXTRA_VALUE)?.lowercase()
        // TASK-1159 slice D: the wiped-imports family's own target. Forget
        // rides the ONE forget dispatch factory; Recover rides the router
        // arm the receiver keeps for staler PendingIntents (the KDoc above
        // the receiver's REPAIR guard), landing in the same repair service
        // the current notice addresses directly.
        val wipedForward: Intent? = when (name) {
            "forget_wiped" -> WipedImportRepairReceiver.forgetIntent(context)
            "recover_wiped" ->
                Intent(WipedImportRepairReceiver.ACTION_REPAIR_WIPED_IMPORTS)
                    .setClass(context, WipedImportRepairReceiver::class.java)
            else -> null
        }
        if (wipedForward != null) {
            context.sendBroadcast(wipedForward)
            return ack(OP_NOTIFY_ACTION) { put("fired", name) }
        }
        val action = when (name) {
            "copy" -> NotificationActionReceiver.ACTION_COPY_TRANSCRIPTION
            "share" -> NotificationActionReceiver.ACTION_SHARE_TRANSCRIPTION
            "share_back" -> NotificationActionReceiver.ACTION_SHARE_BACK
            "use_subtitles" -> NotificationActionReceiver.ACTION_USE_SUBTITLES
            "transcribe_audio" -> NotificationActionReceiver.ACTION_TRANSCRIBE_AUDIO
            "dismiss_choice" -> NotificationActionReceiver.ACTION_DISMISS_CHOICE
            "rerun_suspended" -> NotificationActionReceiver.ACTION_RERUN_SUSPENDED
            "page_prev" -> NotificationActionReceiver.ACTION_PAGE_PREV
            "page_next" -> NotificationActionReceiver.ACTION_PAGE_NEXT
            else -> null
        }
        if (action == null) {
            return ack(OP_NOTIFY_ACTION) {
                put("error", "unknown action '$name' (use copy, share, share_back, " +
                    "use_subtitles, transcribe_audio, dismiss_choice, rerun_suspended, " +
                    "page_prev, page_next, forget_wiped, recover_wiped)")
            }
        }
        val forwarded = Intent(action).setClass(context, NotificationActionReceiver::class.java)
        // Whole-bundle copy, then drop the SPI's own bookkeeping keys: a
        // leftover colliding with a future action extra would hand the
        // receiver bookkeeping data; the typed putExtra overloads cannot
        // take an untyped Any, so copy-then-remove.
        intent.extras?.let { forwarded.putExtras(it) }
        for (bookkeeping in arrayOf(
            EXTRA_OP, EXTRA_KEY, EXTRA_VALUE, EXTRA_ENTRY, EXTRA_URL, EXTRA_FAMILY,
            EXTRA_MODEL_TYPE, EXTRA_MODE, EXTRA_DEST, EXTRA_SCROLL, EXTRA_LICENCE,
            EXTRA_STREAMING, EXTRA_SHA256, EXTRA_SIZE, EXTRA_LOCALES,
        )) {
            forwarded.removeExtra(bookkeeping)
        }
        context.sendBroadcast(forwarded)
        return ack(OP_NOTIFY_ACTION) { put("fired", name) }
    }

    /**
     * TASK-912: op=share_open value=<file uri> mode=<mime, default
     * audio/ogg> starts [ShareReceiverActivity] on a staged file, the same
     * intent shape another app's share sheet delivers. Receiver-side like
     * nav: an activity start is beyond the ops engine.
     */
    private fun handleShareOpen(context: Context, uriText: String?, mime: String?): String =
        runCatching {
            if (uriText.isNullOrBlank()) {
                return ack(OP_SHARE_OPEN) { put("error", "missing 'value' extra (the file uri)") }
            }
            context.startActivity(
                Intent(Intent.ACTION_SEND).apply {
                    type = if (mime.isNullOrBlank()) "audio/ogg" else mime
                    putExtra(Intent.EXTRA_STREAM, android.net.Uri.parse(uriText))
                    // The grant flag a real share sheet delivers: without it
                    // a content:// uri the app holds no grant for fails
                    // inside the activity after the ack already said
                    // launched=true.
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                    setClass(context, ShareReceiverActivity::class.java)
                }
            )
            ack(OP_SHARE_OPEN) { put("launched", true); put("uri", uriText) }
        }.getOrElse { e ->
            ack(OP_SHARE_OPEN) {
                put("error", "share open failed: ${e.message ?: e.javaClass.simpleName}")
            }
        }

    /**
     * TASK-1207 trial loop (TASK-912 family): op=sheet_open value=<task id>
     * starts [com.antivocale.app.ui.TranscriptSheetActivity] with the same
     * EXTRA_TASK_ID the result notification's content PendingIntent bakes,
     * so a scripted contrast trial opens the reading sheet without a
     * notification-shade tap. The sheet is not exported (production
     * discipline; nothing outside the app may address it), which is exactly
     * why this op exists: the shell cannot am-start it. Receiver-side like
     * nav: an activity start is beyond the JVM-pure ops engine. The
     * launched=true ack means the startActivity call ran, the same honesty
     * contract share_open carries (a background-activity-launch refusal on
     * a locked/idle ColorOS shows launched=true with no sheet: fire nav
     * first when in doubt). A task id with no row reproduces the
     * production missing-row path: the sheet opens the main app and
     * finishes.
     */
    private fun handleSheetOpen(context: Context, taskId: String?): String =
        runCatching {
            if (taskId.isNullOrBlank()) {
                return ack(OP_SHEET_OPEN) { put("error", "missing 'value' extra (the task id)") }
            }
            context.startActivity(
                com.antivocale.app.ui.TranscriptSheetActivity.launchIntent(context, taskId)
            )
            ack(OP_SHEET_OPEN) { put("launched", true); put("taskId", taskId) }
        }.getOrElse { e ->
            ack(OP_SHEET_OPEN) {
                put("error", "sheet open failed: ${e.message ?: e.javaClass.simpleName}")
            }
        }

    /**
     * TASK-486: op=nav dest=<token>. Starts MainActivity (singleTop) with the
     * debug-gated navigation extra; MainActivity routes the token to the tab
     * bar, a Settings sub-page, or a Settings section (expand + scroll).
     * TASK-1159: history:<task id> routes through the SAME highlight channel
     * the result notification's body tap rides (History tab, scroll, row
     * expansion); the task id is validated against the History rows BEFORE
     * the start because that channel is silent on a missing row.
     * TASK-1159 slice B: models:<entry id> routes to the Models tab's reveal
     * (curated exit plus scroll to the card; the card has no collapsed
     * state), and build-hidden entries are validated BEFORE the start for
     * the same reason. Dest tokens are pinned by AppNavigationTest.
     */
    private suspend fun handleNav(
        context: Context,
        dest: String?,
        scroll: String?,
        ops: TestSpiOps,
    ): String {
        // Same envelope as the ops engine: every outcome - including a
        // startActivity failure - answers with JSON on both channels.
        // handleNav is suspend (the history probe rides Room), so the
        // envelope catch below must rethrow cancellation like the ops
        // engine's own handle() does, never answer it as a JSON error.
        return runCatching {
            val parsed = com.antivocale.app.ui.AppNavigation.parse(dest)
            if (parsed == null) {
                return ack("nav") {
                    put("error", "unknown dest '$dest' (expected tab:history|models|settings, " +
                        "history:<task id>, models:import, models:gemma, models:<entry id>, " +
                        "settings:<section>, settings:<subpage>, or settings:<row>)")
                }
            }
            // TASK-815: spec validity comes first, whatever the destination:
            // a malformed spec must name the typo, not the page or the row.
            if (scroll != null && com.antivocale.app.ui.AppNavigation.parseScrollSpec(scroll) == null) {
                return ack("nav") {
                    put("error", "invalid scroll '$scroll' (expected top, bottom, or a " +
                        "signed viewport count like +2 / -1)")
                }
            }
            // TASK-1159: the nav must not launch a silent no-op on a task id
            // the History list cannot render; the probe names the id so a
            // script self-corrects. It sits before the scrollable-dest
            // rejection so a valid scroll extra on a missing row still
            // names the row.
            if (parsed is com.antivocale.app.ui.AppNavigation.Destination.HistoryRow) {
                ops.navHistoryError(parsed.taskId)?.let { message ->
                    return ack("nav") { put("error", message) }
                }
            }
            // TASK-1159 slice B: the same pre-start guard for a catalog
            // entry the build hides (the stub whistle, the runner-less
            // cohere lane): its card never composes, so the reveal would
            // arm forever. Unknown ids never reach here (the parser
            // validates the id against BuiltInBackendIds.ALL).
            if (parsed is com.antivocale.app.ui.AppNavigation.Destination.ModelCard) {
                ops.navModelsError(
                    parsed.entryId,
                    com.antivocale.app.transcription.OmniRunnerExecutor.runnerPresent(context))
                    ?.let { message ->
                        return ack("nav") { put("error", message) }
                    }
            }
            // TASK-815: a scroll extra only rides scrollable destinations;
            // anything else answers the error contract instead of a silent
            // no-op.
            if (scroll != null && !com.antivocale.app.ui.AppNavigation.isScrollableDest(parsed)) {
                val scrollable =
                    com.antivocale.app.ui.AppNavigation.scrollableDestTokens().joinToString("|")
                return ack("nav") {
                    put("error", "scroll is not supported on '$dest' (scrollable: $scrollable)")
                }
            }
            context.startActivity(
                android.content.Intent(context, com.antivocale.app.MainActivity::class.java).apply {
                    putExtra(com.antivocale.app.ui.TestNavigation.EXTRA_TEST_NAV, dest)
                    if (scroll != null) {
                        putExtra(com.antivocale.app.ui.TestNavigation.EXTRA_TEST_NAV_SCROLL, scroll)
                    }
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
            )
            ack("nav") {
                put("dest", dest)
                if (scroll != null) put("scroll", scroll)
            }
        }.onFailureRethrowingCancel()
            .getOrElse { e ->
                ack("nav") { put("error", "nav failed: ${e.message ?: e.javaClass.simpleName}") }
            }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_TEST_SPI) {
            Log.d(TAG, "Ignoring intent with action: ${intent.action}")
            return
        }
        // Belt-and-braces on top of the debug-only manifest registration.
        if (!BuildConfig.DEBUG) return

        val pendingResult = goAsync()
        // TASK-984: the async import arm's scope (see TestSpiOps). Built only
        // for op=import so every other broadcast pays nothing; the wrapper
        // shares the app scope's Job (cancellation still propagates) and only
        // adds the dispatcher, which the @ApplicationScope contract leaves to
        // each launch-site owner.
        val op = intent.getStringExtra(EXTRA_OP)
        val ops = TestSpiOps(
            preferencesManager, externalModelStore, importer, context.applicationContext,
            // TASK-736: the identity-cache dump op needs the live singleton.
            voiceNoteIdentityCache,
            // TASK-791: the unload op drives the production backend manager.
            backendManager,
            backendRegistry,
            // TASK-826: op=voice_note_state reads the live armed flag;
            // TASK-827 adds the gate state beside it (the divergence of the
            // two is a catchable signal, not an invariant).
            { source -> voiceNoteDetectionCoordinators.forSource(source).armed },
            { source -> voiceNoteDetectionCoordinators.forSource(source).gateState.value },
            logDao,
            voiceNoteAutoTranscriber,
            // TASK-1037: decode_probe2 rides the same async lane (a
            // multi-hour decode cannot live inside the broadcast window).
            // TASK-912: the benchmark op too (a slow model's run).
            // TASK-1175: the backup ops too (a marathon history export
            // or a huge archive import; poll op=backup_state).
            // TASK-1125 slice 5: address_probe too (a Gemma load plus a
            // generation; poll op=address_probe_state).
            if (op == TestSpiOps.OP_IMPORT || op == TestSpiOps.OP_DECODE_PROBE2 ||
                op == TestSpiOps.OP_BENCHMARK || op == TestSpiOps.OP_BACKUP_EXPORT ||
                op == TestSpiOps.OP_BACKUP_IMPORT || op == TestSpiOps.OP_ADDRESS_PROBE) {
                CoroutineScope(appScope.coroutineContext + Dispatchers.IO)
            } else {
                null
            },
            // TASK-1037: the session ops read the store and dispatch through
            // the service (named: follows asyncImportOutcome in the constructor).
            sessionDao = sessionDao,
            transcriptTextStore = transcriptTextStore,
            // TASK-912: the benchmark ops' engine (named like the two above).
            benchmarkCoordinator = benchmarkCoordinator,
            // TASK-1159: op=models_state's chip-selection read (the
            // ModelsSurfaceState holder the ModelViewModel also exposes).
            fitFilterOn = { modelsSurfaceState.fitFilterOn.value },
            // TASK-1346: the revision-notice holder the plant op writes and
            // the read arm reads (the same storage the gesture writes).
            revisionNotices = revisionNoticesState,
            // TASK-1335: log_delete arms the History delete's own deferred
            // orphan sweep (the singleton, never a receive-local scope: the
            // grace outlives the broadcast window by design).
            orphanSweeper = orphanSweeper,
            // TASK-1378: the retired-model free op's llm-lane retirement
            // holder, built from the same singletons the confirm activity
            // injects, so the op's free matches the dialog's Delete.
            llmLaneRetirement = com.antivocale.app.receiver.RetiredModelCleanup.LlmLaneRetirement(
                modelActivator, shareTargetManager, shareShortcutManager),
            // TASK-1125 slice 5: the address probe's model lane, the
            // orchestrator's own adapter over the SAME Gemma route the
            // punctuation and summary passes ride.
            addressModelLoader = { ctx -> transcriptionOrchestrator.activeAddressModel(ctx) })
        val key = intent.getStringExtra(EXTRA_KEY)
        val value = intent.getStringExtra(EXTRA_VALUE)
        val entry = intent.getStringExtra(EXTRA_ENTRY)
        val url = intent.getStringExtra(EXTRA_URL)
        val family = intent.getStringExtra(EXTRA_FAMILY)
        val modelType = intent.getStringExtra(EXTRA_MODEL_TYPE)
        val dest = intent.getStringExtra(EXTRA_DEST)
        val scroll = intent.getStringExtra(EXTRA_SCROLL)

        // ModelPreloadReceiver idiom: goAsync plus a scope per receive,
        // finish() in finally. A local scope (not the @ApplicationScope one,
        // whose contract forbids cancelling) so the receive is fully done
        // once finish() returns.
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob() + CrashReporter.handler)
        scope.launch {
            try {
                // TASK-486: navigation is receiver-side (it needs an activity
                // start, which the JVM-pure ops engine cannot do). The ack
                // mirrors the ops JSON shape. TASK-826: same story for the
                // grant picker.
                val json = if (op == "nav") {
                    handleNav(context, dest, scroll, ops)
                } else if (op == OP_VOICE_NOTE_GRANT_OPEN) {
                    handleVoiceNoteGrantOpen(context, intent.getStringExtra(EXTRA_VALUE))
                } else if (op == OP_NOTIFY_ACTION) {
                    handleNotifyAction(context, intent)
                } else if (op == OP_SHARE_OPEN) {
                    handleShareOpen(context, intent.getStringExtra(EXTRA_VALUE), intent.getStringExtra(EXTRA_MODE))
                } else if (op == OP_SHEET_OPEN) {
                    handleSheetOpen(context, intent.getStringExtra(EXTRA_VALUE))
                } else {
                    // handle() answers every request with JSON, errors included.
                    ops.handle(
                        op, key, value, entry, url, family, modelType, intent.getStringExtra(EXTRA_MODE),
                        intent.getStringExtra(EXTRA_LICENCE), intent.getStringExtra(EXTRA_STREAMING),
                        intent.getStringExtra(EXTRA_SHA256), intent.getStringExtra(EXTRA_SIZE),
                        intent.getStringExtra(EXTRA_LOCALES))
                }
                // PendingResult setters, the goAsync-sanctioned API for this
                // async window: onReceive has already returned and we are on IO.
                pendingResult.resultCode = Activity.RESULT_OK
                pendingResult.setResultData(json)
                Log.i(TAG, json)
            } finally {
                pendingResult.finish()
                scope.cancel()
            }
        }
    }
}
