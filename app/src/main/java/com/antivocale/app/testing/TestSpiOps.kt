package com.antivocale.app.testing

import com.antivocale.app.data.ExternalModelDeleter
import com.antivocale.app.data.ExternalModelRecord
import com.antivocale.app.util.onFailureRethrowingCancel
import java.io.File
import com.antivocale.app.data.ExternalModelImportOperations
import com.antivocale.app.data.ExternalModelImporter
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.ModelFamily
import com.antivocale.app.data.local.toLogEntry
import com.antivocale.app.entities.ExtractionContext
import com.antivocale.app.entities.TranscriptEntityExtractor
import com.antivocale.app.transcription.AddressExtractionEngine
import com.antivocale.app.transcription.AddressModel
import com.antivocale.app.transcription.ModelFamilySupport
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.SettingsBackupTransfer
import com.antivocale.app.data.SettingsBackupTransfer.ImportOutcome
import com.antivocale.app.transcription.preCopyGateForSelectedBackend
import com.antivocale.app.data.download.RevisionProbe
import com.antivocale.app.data.prefsOrDefault
import com.antivocale.app.data.resetVoiceNoteWatermark
import com.antivocale.app.data.voiceNoteDetectionEnabled
import com.antivocale.app.data.voiceNoteIncomingOnly
import com.antivocale.app.data.voiceNoteTreeUri
import com.antivocale.app.transcription.BuiltInBackendIds
import com.antivocale.app.transcription.TinyAsrPackQuarantine
import com.antivocale.app.transcription.InferenceProvider
import com.antivocale.app.transcription.LlmTranscriptionBackend
import com.antivocale.app.transcription.PunctuationPolicy
import com.antivocale.app.transcription.RemoteOmnivoiceBackend
import com.antivocale.app.transcription.TranscriptFuzzySearch
import com.antivocale.app.transcription.standaloneVariantTitle
import com.antivocale.app.ui.theme.ThemeMode
import com.antivocale.app.ui.theme.TextScale
import com.antivocale.app.ui.theme.ThemeType
import com.antivocale.app.ui.DeviceFitSuggestion
import com.antivocale.app.ui.onboarding.TourStep
import com.antivocale.app.ui.onboarding.TourStepState
import com.antivocale.app.ui.components.RevisionNoticeUi
import com.antivocale.app.ui.viewmodel.deriveExternalModelsState
import com.antivocale.app.util.DeviceCompatibility
import com.antivocale.app.util.MarkdownExport
import com.antivocale.app.util.SubtitleFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/** TASK-989: the not-wired envelope's one wording (the wired-surface ops share it). */
private const val NOT_WIRED = "import surface not wired (open the Models tab once)"


/**
 * Engine of the debug-only test SPI (TASK-409): the op handling behind
 * [com.antivocale.app.receiver.TestSpiReceiver], which lives in the debug
 * source set and is registered only by the debug manifest overlay.
 *
 * Why this class sits in `main` and not next to the receiver: the shared unit
 * test source set (src/test) compiles against every variant, including the
 * release ones where the debug receiver class does not exist. Keeping the op
 * handling here lets `TestSpiOpsTest` compile for all variants while the thin
 * receiver stays debug-only. Nothing else in `main` references this class, so
 * R8 strips it from both minified release flavors; only debug builds ship it.
 *
 * Every response is one line of JSON (grep-friendly): the receiver mirrors it
 * into setResultData and Log.i("TestSpi"). Not a product feature; an
 * engineering affordance for agent/CI device testing, replacing dozens of adb
 * UI-driving calls per session. Usage docs: docs/testing-spi.md.
 */
internal class TestSpiOps(
    private val preferences: PreferencesManager,
    private val externalModels: ExternalModelStore,
    private val importer: ExternalModelImportOperations,
    /** Needed by the notify_memory_error op; the debug receiver passes its context. */
    private val appContext: android.content.Context? = null,
    /** TASK-736 device debugging: the RAM identity cache snapshot. Debug
     *  builds pass it; the main-source default keeps release construction
     *  unchanged. */
    private val identityCache: com.antivocale.app.receiver.VoiceNoteIdentityCache? = null,
    /** TASK-791 device proof: the unload op needs the live backend manager
     *  (same debug-passes-it story as the two params above). TASK-1135:
     *  voice_note_simulate resolves the batch pre-copy gate through the
     *  pair, the same one-shot resolution the coordinator runs per
     *  reconcile; null under the shared unit fakes (an explicit no-gate). */
    private val backendManager: com.antivocale.app.transcription.TranscriptionBackendManager? = null,
    private val backendRegistry: com.antivocale.app.transcription.BackendRegistry? = null,
    /** TASK-826: the detection coordinator's armed flag, passed by the
     *  debug receiver as { coordinator.armed }; null under the shared unit
     *  fakes, where the op answers null for the field. */
    private val detectionArmed: ((com.antivocale.app.data.VoiceNoteSource) -> Boolean)? = null,
    /** TASK-827 review F3: the coordinator's gate state next to armed, so a
     *  scripted trial can see the DESIRED-vs-completed divergence the
     *  coordinator's KDoc names (gateState=Active with armed=false after a
     *  failed subscribe); same null-under-fakes story. */
    private val detectionGateState: ((com.antivocale.app.data.VoiceNoteSource) -> com.antivocale.app.data.VoiceNoteGateState)? = null,
    /** TASK-911: the search and log ops run the History queries without UI.
     *  Debug receiver passes the real dao; the shared unit fakes answer the
     *  error envelope (same null-under-fakes story as the params above). */
    private val logDao: com.antivocale.app.data.local.LogDao? = null,
    /** TASK-912: the voice_note_simulate op drives the auto-transcriber.
     *  Same null-under-fakes story. */
    private val voiceNoteAutoTranscriber: com.antivocale.app.data.VoiceNoteAutoTranscriber? = null,
    /** TASK-984: when set, op=import validates synchronously, dispatches the
     *  import on this process-lifetime scope and acks immediately, because a
     *  multi-hundred-MB download inside the broadcast receiver exceeds the
     *  ~5min broadcast window and the system am_kills the process for a slow
     *  receiver (live evidence: two kills at 299.6s/302.0s importing a 1.39GB
     *  model, TASK-981). TASK-1037: decode_probe2 rides the same lane (a
     *  multi-hour decode); TASK-912: the benchmark op too (a slow model's
     *  10s-sample run outruns the window; completion polls via
     *  op=benchmark_state); TASK-1175: the backup ops too (a marathon
     *  history export can outrun the window; completion polls via
     *  op=backup_state). The launch inherits this scope's context, so the
     *  dispatcher stays the owner's choice (the receiver composes IO in; the
     *  unit tests pass Unconfined for deterministic completion). The outcome
     *  lands on the TestSpi logcat channel; completion is polled via
     *  op=records. Null keeps the synchronous behavior the JVM unit fakes
     *  exercise (they run under runTest and await the record directly);
     *  only the debug receiver passes the scope. */
    private val asyncImportScope: CoroutineScope? = null,
    /** TASK-984: where the async import's outcome line goes. Default logs
     *  on the SPI channel; the unit tests capture it so the outcome
     *  contract (imported/backendId vs failed/error) is asserted, not just
     *  trusted (android.util.Log is a no-op stub under the JVM fakes). */
    private val asyncImportOutcome: (String) -> Unit = { line ->
        android.util.Log.i(SPI_LOG_TAG, line)
    },
    /** TASK-1037 phase 3: the resumable-session store (session_state op).
     *  Debug receiver passes the real dao; the shared unit fakes answer the
     *  error envelope (the same null-under-fakes story as the params above). */
    private val sessionDao: com.antivocale.app.data.local.SessionDao? = null,
    /** TASK-1122 (GH #190): the similar arm's reassembly must match the
     *  ViewModel's (a spilled row's list field is the prefix; scoring it
     *  would rank a different corpus than the shipped search). Debug
     *  receiver passes the real store; the shared unit fakes answer the
     *  error envelope (the same null-under-fakes story as [logDao]). */
    private val transcriptTextStore: com.antivocale.app.data.local.TranscriptTextStore? = null,
    /** TASK-912: the benchmark ops drive the SAME coordinator the Model
     *  tab's dialog ViewModel relays (one engine: gates, config assembly,
     *  the Cohere exec lane, the cancel race), so the op measures exactly
     *  what the button measures. Debug receiver passes the singleton; the
     *  shared unit fakes answer the error envelope. */
    private val benchmarkCoordinator: com.antivocale.app.benchmark.BenchmarkCoordinator? = null,
    /** TASK-1125 AC1 spike: the text_links op's classifier. Null (the debug
     *  receiver's default) resolves the SYSTEM TextClassifier through
     *  TextClassificationManager; the Robolectric suite injects a fake so
     *  the JSON mapping is asserted without a device (same null-under-fakes
     *  story as the params above). */
    private val textClassifier: android.view.textclassifier.TextClassifier? = null,
    /** TASK-1159: op=models_state's read of the device-fit chip selection,
     *  the ModelsSurfaceState holder the receiver injects (the same storage
     *  the Model tab's ViewModel exposes). Null under the shared unit fakes,
     *  where the ack's fitFilterOn field answers null. */
    private val fitFilterOn: (() -> Boolean)? = null,
    /** TASK-1335: the deferred orphan sweep log_delete arms, the History
     *  delete's own path. Debug receiver passes the singleton; null under
     *  the shared unit fakes, which then simply do not arm anything. */
    private val orphanSweeper: com.antivocale.app.data.StagedAudioOrphanSweeper? = null,
    /** TASK-1346: the revision notices holder (op=revision_plant /
     *  op=revision_state), the SAME storage the ModelViewModel's gesture
     *  and update state machine write. Debug receiver passes the
     *  singleton; null under the shared unit fakes answers the
     *  not-wired error envelope. */
    private val revisionNotices: com.antivocale.app.ui.viewmodel.RevisionNoticesState? = null,
    /** TASK-1378: the retired-model free arm's llm-lane retirement
     * collaborators, so op=retired_model_choose drives the SAME
     * consequence the confirm dialog's Delete drives (an active llm
     * backend selection deactivated, its share surface retired). Debug
     * receiver builds the holder from the injected singletons; null under
     * the shared unit fakes keeps the arm's pre-1378 shape (the same
     * null-under-fakes story as the params above). */
    private val llmLaneRetirement: com.antivocale.app.receiver.RetiredModelCleanup.LlmLaneRetirement? = null,
    /** TASK-1125 slice 5: op=address_probe's model lane, the orchestrator's
     * own [com.antivocale.app.transcription.AddressModel] adapter (the SAME
     * load bracket the punctuation and summary passes ride; loading outside
     * the pass budget, engine left resident after). A suspend-lambda seam,
     * not the orchestrator itself: the JVM suite fakes the lane without
     * constructing the orchestrator. Null under the shared unit fakes
     * answers the not-wired error envelope (the same story as the params
     * above). */
    private val addressModelLoader: (suspend (android.content.Context) -> Result<AddressModel>)? = null,
) {
    /** TASK-974: the record_delete op runs the shared delete semantics over
     *  the same store+preferences pair every other op uses. */
    private val externalModelDeleter = ExternalModelDeleter(externalModels, preferences)

    suspend fun handle(
        op: String?,
        key: String? = null,
        value: String? = null,
        entry: String? = null,
        url: String? = null,
        family: String? = null,
        modelType: String? = null,
        mode: String? = null,
        licence: String? = null,
        streaming: String? = null,
        sha256: String? = null,
        size: String? = null,
        locales: String? = null,
    ): String = runCatching {
        when (op) {
            OP_GET -> get()
            OP_SET -> set(key, value, entry)
            OP_RECORDS -> records()
            OP_RECORD_DELETE -> recordDelete(value)
            OP_IDENTITY_CACHE -> identityCache()
            OP_IMPORT -> importModel(url, family, modelType, entry, licence, streaming)
            OP_IMPORT_STATE -> importState()
            OP_IMPORT_CANCEL -> importCancel()
            OP_IMPORT_RETRY -> importRetry()
            OP_NOTIFY_MEMORY_ERROR -> notifyMemoryError()
            OP_CLIPBOARD -> clipboard()
            OP_NOTIFICATIONS -> notifications()
            OP_UNLOAD -> unload()
            OP_RAM_TIER -> ramTier(value)
            OP_VOICE_NOTE_STATE -> voiceNoteState(value)
            OP_MODEL_DOWNLOAD -> modelDownload(entry, value)
            OP_CLEAR_ORPHANED -> clearOrphaned(entry, value)
            OP_BUNDLE_EXPORT -> bundleExport(entry, value)
            OP_BUNDLE_IMPORT -> bundleImport(value)
            OP_MODEL_PRESENT -> modelPresent(entry, value)
            OP_BACKUP_EXPORT -> backupExport(value)
            OP_BACKUP_IMPORT -> backupImport(value)
            OP_BACKUP_STATE -> backupStateOp()
            OP_SEARCH -> search(value, mode)
            OP_LOG -> insertLog(value, entry)
            OP_LOG_READ -> readLog(value)
            OP_LOG_DELETE -> deleteLog(value)
            OP_VOICE_NOTE_WATERMARK_RESET -> resetWatermark(value)
            OP_VOICE_NOTE_SIMULATE -> simulateVoiceNote(value, entry)
            OP_NOTIFY_TEXT -> notifyText(value, entry)
            OP_BUBBLE_SPIKE -> bubbleSpike(value)
            OP_DECODE_PROBE -> decodeProbe(value, entry)
            OP_DECODE_PROBE2 -> decodeProbeAsync(value, entry)
            OP_DECODE_PROBE2_STATE -> decodeProbeStateOp()
            OP_SESSION_STATE -> sessionState()
            OP_SESSION_RESUME -> sessionResume(value)
            OP_WORD_TAP -> wordTap(value, entry)
            OP_PLAYBACK_TOGGLE -> playbackToggle(value)
            OP_PLAYBACK_STATE -> playbackState(value)
            OP_PLAYBACK_STOP -> playbackStop()
            OP_NOTIFY_ROW -> notifyRow(value)
            OP_MODELS_STATE -> modelsState()
            OP_BENCHMARK -> benchmark(value, entry)
            OP_BENCHMARK_STATE -> benchmarkStateOp()
            OP_BENCHMARK_CANCEL -> benchmarkCancel()
            OP_SESSION_PAUSE -> sessionPause(value)
            OP_SESSION_CANCEL -> sessionCancel(value)
            OP_TRANSCRIBE_FILE -> transcribeFile(value, entry, mode)
            OP_RETRANSCRIBE -> retranscribe(value, entry)
            OP_ASK_PROBE -> askProbe(value)
            OP_AUTO_COPY_STATE -> autoCopyState(value, entry)
            OP_RETIRED_MODEL_STATE -> retiredModelState()
            OP_RETIRED_MODEL_CHOOSE -> retiredModelChoose(value)
            OP_EMBED_FILE -> embedFile(value)
            OP_TEXT_LINKS -> textLinks(value, entry, locales)
            OP_ADDRESS_PROBE -> addressProbe(value, entry, locales)
            OP_ADDRESS_PROBE_STATE -> addressProbeStateOp()
            OP_TOAST_READ -> toastRead()
            OP_SHARE_URI_SHAPE -> shareUriShape()
            OP_DIALOG -> dialogOp(value, entry)
            OP_TOUR -> tourOp(value)
            OP_REVISION_PLANT -> revisionPlant(entry, value, key, sha256, size)
            OP_REVISION_STATE -> revisionStateRead(entry, value)
            OP_TINYASR_CRASH_SIM -> tinyAsrCrashSim(value, entry)
            OP_HELP -> help()
            else -> help(error = if (op == null) null else "unknown op '$op'")
        }
    }.onFailureRethrowingCancel()
        .getOrElse { e ->
            JSONObject()
                .put("op", op ?: OP_HELP)
                .put("error", e.message ?: e.javaClass.simpleName)
                .toString()
        }

    private suspend fun get(): String {
        val backend = preferences.transcriptionBackend.first()
        val paths = JSONObject()
        for (id in BuiltInBackendIds.ALL) {
            paths.put(id, preferences.sherpaModelPath(id).first() ?: JSONObject.NULL)
        }
        paths.put(LlmTranscriptionBackend.BACKEND_ID, preferences.modelPath.first() ?: JSONObject.NULL)
        return JSONObject()
            .put("op", OP_GET)
            .put("vadEnabled", preferences.vadEnabled.first())
            .put("freezeProtectionEnabled", preferences.freezeProtectionEnabled.first())
            .put("progressiveEnabled", preferences.progressiveTranscription.first())
            .put("earlyPreviewEnabled", preferences.earlyPreviewEnabled.first())
            .put("interruptedRunNotifications", preferences.interruptedRunNotifications.first())
            // TASK-740: the two-pass refinement model pin (empty = inherit).
            .put("refinementModelBackendId", preferences.refinementModelBackendId.first())
            // TASK-588.1: the advanced-reveal state (the conformance test
            // pins every flow exposed, keyed by its flow name).
            .put("settingsTranscriptionAdvancedExpanded", preferences.settingsTranscriptionAdvancedExpanded.first())
            .put("punctuationMode", preferences.punctuationMode.first())
            .put("punctuationPrompt", preferences.punctuationPrompt.first())
            .put("threadCount", preferences.threadCount.first())
            .put("keepAliveTimeoutMinutes", preferences.keepAliveTimeout.first())
            .put("subtitleChoiceTimeoutMinutes", preferences.subtitleChoiceTimeoutMinutes.first())
            .put("inferenceProvider", preferences.inferenceProvider.first())
            .put("transcriptionLanguage", preferences.transcriptionLanguage.first())
            .put("transcriptionBackend", backend)
            .put("activeModelPath", activeModelPath(backend) ?: JSONObject.NULL)
            .put("paths", paths)
            .put("summarizeEnabled", preferences.summarizeEnabled.first())
            .put("keywordBiasing", preferences.keywordBiasing.first())
            .put("biasingScore", preferences.biasingScore.first())
            .put("autoCopyEnabled", preferences.autoCopyEnabled.first())
            // TASK-1220: null = key never written (never touched), the state the policy keys on.
            .put("autoCopyEnabledExplicit", preferences.autoCopyEnabledExplicit.first() ?: JSONObject.NULL)
            .put("signatureEnabled", preferences.signatureEnabled.first())
            .put("signatureText", preferences.signatureText.first())
            .put("signaturePosition", preferences.signaturePosition.first())
            .put("memoryProtection", preferences.memoryProtection.first())
            // TASK-1358: the one-shot healed-path drift flag (entry ids,
            // the demotedBackends serialization form; empty = nothing armed).
            .put("healedPathDrift", JSONArray(preferences.healedPathDrift.first()))
            .put("externalAutomationEnabled", preferences.externalAutomationEnabled.first())
            .put("openTranscribeEnabled", preferences.openTranscribeEnabled.first())
            .put("voiceNoteIdentityEnabled", preferences.voiceNoteIdentityEnabled.first())
            // TASK-271: the voice-note detection gate (offer notifications).
            .put("voiceNoteDetectionEnabled", preferences.voiceNoteDetectionEnabled.first())
            // TASK-271: the SAF tree grant URI (the one read route), or null.
            .put("voiceNoteTreeUri", preferences.voiceNoteTreeUri.first() ?: JSONObject.NULL)
            // WhatsApp Business support: the Business client's pair.
            .put("voiceNoteBusinessDetectionEnabled", preferences.voiceNoteBusinessDetectionEnabled.first())
            .put("voiceNoteBusinessTreeUri", preferences.voiceNoteBusinessTreeUri.first() ?: JSONObject.NULL)
            // TASK-966: the watched-folder source's pair (no watermark
            // twin: that source has no keyed catch-up).
            .put("voiceNoteWatchedDetectionEnabled", preferences.voiceNoteWatchedDetectionEnabled.first())
            .put("voiceNoteWatchedTreeUri", preferences.voiceNoteWatchedTreeUri.first() ?: JSONObject.NULL)
            // TASK-1187: the received-only pair, one per WhatsApp client,
            // plus the counters (Settings-rendered) and the skip ledger
            // (read-only diagnostic; the transcriber owns writes).
            .put("voiceNoteIncomingOnly", preferences.voiceNoteIncomingOnly.first())
            .put("voiceNoteBusinessIncomingOnly", preferences.voiceNoteBusinessIncomingOnly.first())
            .put("voiceNoteIncomingSkipCount", preferences.voiceNoteIncomingSkipCount.first())
            .put("voiceNoteBusinessIncomingSkipCount", preferences.voiceNoteBusinessIncomingSkipCount.first())
            .put("voiceNoteSkippedLedgerJson", preferences.voiceNoteSkippedLedgerJson.first() ?: JSONObject.NULL)
            // TASK-778: the persisted catch-up watermark (read-only diagnostic;
            // the detector owns writes). TASK-891: one per source.
            .put("voiceNoteWatermark", preferences.voiceNoteWatermark.first() ?: JSONObject.NULL)
            .put("voiceNoteBusinessWatermark", preferences.voiceNoteBusinessWatermark.first() ?: JSONObject.NULL)
            .put("voiceNoteWatchedWatermark", preferences.voiceNoteWatchedWatermark.first() ?: JSONObject.NULL)
            // TASK-681: the LAN-offload config (endpoint visible for E2E
            // verification; the key is masked to its last 4 chars).
            .put("remoteOmnivoiceEnabled", preferences.remoteOmnivoiceEnabled.first())
            .put("remoteOmnivoiceEndpoint", preferences.remoteOmnivoiceEndpoint.first())
            .put("remoteOmnivoiceApiKeyMasked", preferences.remoteOmnivoiceApiKey.first()
                .takeLast(4).let { if (it.length < 4) "" else "****$it" })
            .put("remoteOmnivoiceModel", preferences.remoteOmnivoiceModel.first())
            .put("compactResultActions", preferences.compactResultActions.first())
            .put("languageChipEnabled", preferences.languageChipEnabled.first())
            // TASK-575: read-only over the SPI (records are written by loads).
            .put("measuredModelMemory", preferences.measuredModelMemory.first().entries.joinToString(",") { e -> e.key + "=" + e.value.runs + "runs" })
            // TASK-675: read-only over the SPI too (decodes write entries, a
            // manual selection clears them; device tests only need to read).
            .put("demotedBackends", JSONArray(preferences.demotedBackends.first()))
            .put("advancedSharingEnabled", preferences.advancedSharingEnabled.first())
            .put("advancedShareFormats", preferences.advancedShareFormats.first())
            .put("showRetranscribeButton", preferences.showRetranscribeButton.first())
            .put("groupLogsByConversation", preferences.groupLogsByConversation.first())
            .put("showTechnicalDetails", preferences.showTechnicalDetails.first())
            // TASK-939: the word-tap seek read-along gate (device trials
            // seed it before expanding a row).
            .put("wordTapSeek", preferences.wordTapSeek.first())
            .put("vadAdvisoryDismissed", preferences.vadAdvisoryDismissed.first())
            .put("onboardingCompleted", preferences.onboardingCompleted.first())
            // TASK-685: the seeded Models-filter favorite (null = untouched,
            // "" = cleared; device trials read the seed without UI scraping).
            .put("modelFilterLanguage", preferences.modelFilterLanguage.first() ?: JSONObject.NULL)
            // TASK-741: the scheduled folder watch, raw JSON, read-only for
            // now (verify a seeded state without UI scraping; the set/seed
            // key lands with slice 3's worker trial). The conformance test
            // pins this key by flow name. CAPPED like the clipboard payload:
            // the store's size contract admits ~1MB snapshots, and an
            // uncapped value would blow the Binder transaction buffer for
            // EVERY get broadcast, not just this row.
            .put("scheduledFoldersTruncated", (preferences.scheduledFoldersJson.first()?.length ?: 0) > SPI_STRING_CAP)
            .put("scheduledFoldersJson", preferences.scheduledFoldersJson.first()
                ?.let { it.take(SPI_STRING_CAP) } ?: JSONObject.NULL)
            .put("swipeActionMode", preferences.swipeActionMode.first())
            .put("themePreference", preferences.themePreference.first())
            .put("textScalePreference", preferences.textScalePreference.first())
            // TASK-1200: the reading-mode routing, readable and settable so
            // device trials flip it without scraping the Settings tree.
            .put("readingMode", preferences.readingMode.first())
            .put("refinementEnabled", preferences.refinementEnabled.first())
            .put("speakerLabelsEnabled", preferences.speakerLabelsEnabled.first())
            // TASK-1095: the diarization sensitivity step (a SpeakerSensitivity
            // name; device trials flip it without scraping the subpage).
            .put("speakerSensitivity", preferences.speakerSensitivity.first())
            // TASK-670 (GH #83): the named-labels privacy gate, readable and
            // settable over the SPI so device trials can flip it.
            .put("speakerIdEnabled", preferences.speakerIdEnabled.first())
            // TASK-1125 tranche 6: the entity-chips master switch.
            .put("entityChipsEnabled", preferences.entityChipsEnabled.first())
            .put("themeMode", preferences.themeMode.first())
            .put("defaultPrompt", preferences.defaultPrompt.first())
            .put("summaryPrompt", preferences.summaryPrompt.first())
            .put("summaryPreset", preferences.summaryPreset.first())
            .put("outputFolderUri", preferences.outputFolderUri.first() ?: JSONObject.NULL)
            .put("transcriptExportFormat", preferences.transcriptExportFormat.first())
            .put("markdownExportContent", preferences.markdownExportContent.first())
            .put("autoSaveSourceNames", preferences.autoSaveSourceNames.first())
            .put("externalCatalogUrl", preferences.externalCatalogUrl.first())
            .toString()
    }

    /**
     * Saved path of the currently selected backend: the record's dir for
     * `external:` ids, the generic preference for llm, the keyed sherpa
     * preference otherwise (null for an unknown id; no fallback guessing).
     */
    private suspend fun activeModelPath(backend: String): String? = when {
        backend.startsWith(ExternalModelRecord.BACKEND_ID_PREFIX) ->
            externalModels.records().firstOrNull { it.backendId == backend }?.dir
        BuiltInBackendIds.isLlm(backend) -> preferences.modelPath.first()
        else -> preferences.sherpaModelPath(backend).first()
    }

    /**
     * Boolean preferences as one table: every key shares the strict
     * true/false parse (a coerced "yes" would make a test run silently mean
     * false), and SET_KEYS derives from the map so a writable key can never
     * be missing from help.
     */
    private val booleanKeys: Map<String, suspend (Boolean) -> Unit> = mapOf(
        "vad" to preferences::saveVadEnabled,
        "freeze_protection" to preferences::saveFreezeProtectionEnabled,
        "progressive" to preferences::saveProgressiveTranscription,
        // TASK-186: the early-preview gate (device trials flip it per clip).
        "early_preview" to preferences::saveEarlyPreviewEnabled,
        "interrupted_run_notifications" to preferences::saveInterruptedRunNotifications,
        // TASK-994 knob (spot-filled below in floatKeys).
        "summarize" to preferences::saveSummarizeEnabled,
        "refinement_enabled" to preferences::saveRefinementEnabled,
        // TASK-939: the word-tap seek gate (device trials flip it per row).
        "word_tap_seek" to preferences::saveWordTapSeek,
        "speaker_labels_enabled" to preferences::saveSpeakerLabelsEnabled,
        // TASK-670: the named-labels privacy gate.
        "speaker_id_enabled" to preferences::saveSpeakerIdEnabled,
        // TASK-1125 tranche 6: the entity-chips master switch (the
        // _enabled suffix mirrors the DataStore key, the sibling gates'
        // naming convention).
        "entity_chips_enabled" to preferences::saveEntityChipsEnabled,
        "voice_note_identity_enabled" to preferences::saveVoiceNoteIdentityEnabled,
        // TASK-271: the voice-note detection gate (device trials flip it).
        "voice_note_detection_enabled" to preferences::saveVoiceNoteDetectionEnabled,
        // WhatsApp Business support: the Business client's detection gate.
        "voice_note_business_detection_enabled" to preferences::saveVoiceNoteBusinessDetectionEnabled,
        // TASK-1187: the received-only gate, one per WhatsApp client.
        "voice_note_incoming_only" to preferences::saveVoiceNoteIncomingOnly,
        "voice_note_business_incoming_only" to preferences::saveVoiceNoteBusinessIncomingOnly,
        "auto_copy" to preferences::saveAutoCopyEnabled,
        // GH #223 (TASK-1195): the source-audio naming gate (device trials).
        "auto_save_source_names" to preferences::saveAutoSaveSourceNames,
        "vad_advisory" to preferences::saveVadAdvisoryDismissed,
        "onboarding" to preferences::saveOnboardingCompleted,
        "group_logs" to preferences::saveGroupLogsByConversation,
        "advanced_sharing" to preferences::saveAdvancedSharingEnabled,
        "advanced_share_formats" to preferences::saveAdvancedShareFormats,
        "show_retranscribe" to preferences::saveShowRetranscribeButton,
        "memory_protection" to preferences::saveMemoryProtection,
        // TASK-274: consent gate for the exported automation receivers.
        "external_automation" to preferences::saveExternalAutomationEnabled,
        // TASK-785: symmetric with the sibling gates; the BridgeApplication
        // collector flips the provider component off any write, SPI included.
        "open_transcribe" to preferences::saveOpenTranscribeEnabled,
        // TASK-681: the LAN-offload gate (device E2E drives the whole
        // enable + configure + select sequence over the SPI).
        "remote_enabled" to preferences::saveRemoteOmnivoiceEnabled,
        "compact_result_actions" to preferences::saveCompactResultActions,
        "technical_details" to preferences::saveShowTechnicalDetails,
        "language_chip" to preferences::saveLanguageChipEnabled,
        "signature_enabled" to preferences::saveSignatureEnabled,
    )

    /**
     * Enum-valued preferences, validated against the app's own option sets:
     * the app resolves several of these silently to a default (provider to
     * CPU, punctuation to AUTO), which would make a typo'd test run look
     * like a real one.
     */
    private val choiceKeys: Map<String, Pair<List<String>, suspend (String) -> Unit>> = mapOf(
        // TASK-685 review R4: validated against the filter's offered entries
        // (a typo'd code would render an empty Models tab); blank is the
        // explicit clear and stays accepted.
        "model_filter_language" to Pair(
            com.antivocale.app.transcription.Language.FILTER_ENTRIES + "",
            preferences::saveModelFilterLanguage),
        "punctuation" to Pair(PUNCTUATION_MODES, preferences::savePunctuationMode),
        // TASK-1095: validated against the enum's names (a typo'd step must
        // fail loudly, not silently resolve to BALANCED mid trial).
        "speaker_sensitivity" to Pair(
            com.antivocale.app.transcription.diarization.SpeakerSensitivity.entries.map { it.name },
            preferences::saveSpeakerSensitivity),
        "provider" to Pair(InferenceProvider.options, preferences::saveInferenceProvider),
        // TASK-1200: validated against the enum's names (a typo'd mode must
        // fail loudly, not silently resolve to SHEET mid trial).
        "reading_mode" to Pair(
            com.antivocale.app.ui.ReadingMode.entries.map { it.name },
            preferences::saveReadingMode),
        "swipe_action" to Pair(PreferencesManager.SWIPE_ACTION_MODES, preferences::saveSwipeActionMode),
        // TASK-993: validated against SummaryPreset's keys (a typo'd preset
        // must fail loudly, not silently normalize and run the wrong pass).
        "summary_preset" to Pair(
            com.antivocale.app.transcription.SummaryPreset.entries.map { it.key },
            preferences::saveSummaryPreset),
        "theme" to Pair(THEME_TYPES, preferences::saveThemePreference),
        "theme_mode" to Pair(THEME_MODES, preferences::saveThemeMode),
        "text_scale" to Pair(TEXT_SCALES, preferences::saveTextScale),
        "signature_position" to Pair(PreferencesManager.SIGNATURE_POSITIONS, preferences::saveSignaturePosition),
        // GH #92: device tests flip the auto-save format over adb.
        "transcript_export_format" to Pair(
            SubtitleFormatter.Format.entries.map { it.name },
            preferences::saveTranscriptExportFormat,
        ),
        // GH #211: what a Markdown auto-save carries; read only when the
        // format is MD, but always writable for device trials.
        "markdown_content" to Pair(
            MarkdownExport.Content.entries.map { it.name },
            preferences::saveMarkdownExportContent,
        ),
    )

    /** TASK-994: float preferences (the biasing-strength knob). */
    private val floatKeys: Map<String, suspend (Float) -> Unit> = mapOf(
        "biasing_score" to preferences::saveBiasingScore,
    )

    /** Free-text preferences: written as given, no parse. */
    private val textKeys: Map<String, suspend (String) -> Unit> = mapOf(
        "punctuation_prompt" to preferences::savePunctuationPrompt,
        // TASK-858: the whistle keyword-biasing terms (newline-separated).
        "keyword_biasing" to preferences::saveKeywordBiasing,
        "default_prompt" to preferences::saveDefaultPrompt,
        "summary_prompt" to preferences::saveSummaryPrompt,
        "signature_text" to preferences::saveSignatureText,
        // TASK-643: blank clears the key (a saved default literal would become a
        // phantom override at the next version bump); any other value saves.
        "external_catalog_url" to { v ->
            if (v.isNullOrBlank()) preferences.clearExternalCatalogUrl()
            else preferences.saveExternalCatalogUrl(v)
        },
        // An unset SAF folder is null, not "": blank clears.
        "output_folder" to { preferences.saveOutputFolderUri(it.ifBlank { null }) },
        // TASK-741: the folder-watch records + snapshots, raw JSON (the get
        // row's writable twin; a scripted trial seeds the store directly.
        // The tree GRANT still needs one real picker pass: a seeded uri
        // without a persisted permission is scan-abandoned by design).
        "scheduled_folders" to { preferences.saveScheduledFoldersJson(it.ifBlank { null }) },
        "language" to preferences::saveTranscriptionLanguage,
        "model_path" to preferences::saveModelPath,
        // TASK-681: the LAN-offload config triple.
        "remote_endpoint" to preferences::saveRemoteOmnivoiceEndpoint,
        "remote_api_key" to preferences::saveRemoteOmnivoiceApiKey,
        "remote_model" to preferences::saveRemoteOmnivoiceModel,
    )

    /**
     * TASK-469: ONE dispatch table for op=set, built from the documented
     * typed tables plus the four validators that used to ride a hand-listed
     * SPECIAL_SET_KEYS and a `when` (a new branch could dispatch fine yet
     * vanish from help: the drift this map deletes by construction). Each
     * entry validates, writes, and returns an error message or null.
     */
    private val setDispatch: Map<String, suspend (value: String, entry: String?) -> String?> =
        buildMap {
            // Duplicate keys must fail construction, not silently overwrite:
            // an overlap between the tables would hand the key to whichever
            // put ran last, inverting the old dispatch precedence with no
            // signal anywhere (SET_KEYS dedupes, the doc test sees one row).
            fun putUnique(key: String, handler: suspend (value: String, entry: String?) -> String?) {
                val previous = putIfAbsent(key, handler)
                require(previous == null) {
                    "SPI set key '$key' defined twice; tables must stay disjoint"
                }
            }
            booleanKeys.forEach { (key, save) ->
                putUnique(key) { value, _ ->
                    val enabled = value.toBooleanStrictOrNull()
                        ?: return@putUnique "$key expects true or false, got '$value'"
                    save(enabled)
                    null
                }
            }
            floatKeys.forEach { (key, save) ->
                putUnique(key) { value, _ ->
                    val parsed = value.toFloatOrNull()
                        ?: return@putUnique "$key expects a number, got '$value'"
                    save(parsed)
                    null
                }
            }
            choiceKeys.forEach { (key, spec) ->
                val (options, save) = spec
                putUnique(key) { value, _ ->
                    if (value !in options) {
                        return@putUnique "$key expects one of ${options.joinToString(", ")}, got '$value'"
                    }
                    save(value)
                    null
                }
            }
            // (key, unit suffix for the error message, saver). keep_alive's
            // TASK-451 rationale applies to all: any positive int honored
            // downstream, the dropdowns offer the curated sets.
            val positiveIntKeys = listOf(
                Triple("subtitle_timeout", "minutes", preferences::saveSubtitleChoiceTimeoutMinutes),
                Triple("keep_alive", "minutes", preferences::saveKeepAliveTimeout),
                // sherpa-onnx rejects num_threads < 1 at the native load.
                Triple("threads", "threads", preferences::saveThreadCount),
            )
            textKeys.forEach { (key, save) ->
                putUnique(key) { value, _ ->
                    save(value)
                    null
                }
            }
            // TASK-451: strictly positive; non-positive silently falls back to
            // the default in NativeKeepAlive.setTimeout while get would report
            // the stored value. Values outside the dropdown
            // (SettingsViewModel.timeoutOptions) are accepted on purpose: any
            // positive int is honored downstream, and a timing test may want 3.
            // TASK-515 (reuse review): the third positive-int validator
            // tipped the copy count; one typed table now serves all of them
            // (the TASK-469 shape: the table IS the dispatch). TASK-929 added
            // the non-negative sibling below, so the shared loop takes the
            // lower bound and its adjective as parameters.
            fun putIntKeys(keys: List<Triple<String, String, suspend (Int) -> Unit>>, min: Int, adjective: String) {
                keys.forEach { (key, unit, save) ->
                    putUnique(key) { value, _ ->
                        val n = value.toIntOrNull()
                        if (n == null || n < min) {
                            "$key expects a $adjective integer ($unit), got '$value'"
                        } else {
                            save(n)
                            null
                        }
                    }
                }
            }
            putIntKeys(positiveIntKeys, 1, "positive")
            // TASK-929 device trial: 0 is the What's-New arm value (the probe
            // pops only when the stored versionCode differs from the running
            // one); a negative would never match a real versionCode.
            putIntKeys(
                listOf(Triple("whats_new_version", "versionCode", preferences::saveWhatsNewLastShownVersion)),
                0, "non-negative",
            )
            putUnique("backend") { value, _ ->
                if (!isKnownBackend(value)) {
                    "unknown backend '$value' (expected a catalog id, '${LlmTranscriptionBackend.BACKEND_ID}', " +
                        "'${RemoteOmnivoiceBackend.BACKEND_ID}' or '${ExternalModelRecord.BACKEND_ID_PREFIX}<record id>')"
                } else {
                    preferences.saveTranscriptionBackend(value)
                    null
                }
            }
            // TASK-740: the two-pass refinement model pin. Blank = inherit
            // the active backend; any known backend id pins phase 2.
            putUnique("refinement_model") { value, _ ->
                if (value.isBlank() || isKnownBackend(value)) {
                    preferences.saveRefinementModelBackendId(value)
                    null
                } else {
                    "unknown backend '$value' (blank, a catalog id, '${LlmTranscriptionBackend.BACKEND_ID}', " +
                        "'${RemoteOmnivoiceBackend.BACKEND_ID}' or '${ExternalModelRecord.BACKEND_ID_PREFIX}<record id>')"
                }
            }
            putUnique("sherpa_path") { value, entry ->
                if (entry == null || entry !in BuiltInBackendIds.ALL) {
                    "sherpa_path requires entry=<catalog id> " +
                        "(${BuiltInBackendIds.ALL.joinToString(", ")}); got '${entry ?: "none"}'"
                } else {
                    preferences.saveSherpaModelPath(entry, value)
                    null
                }
            }
        }

    /** Every key accepted by op=set: the dispatch map IS the list (TASK-469). */
    val SET_KEYS: List<String> = setDispatch.keys.sorted()

    /**
     * TASK-649: keys whose handlers document blank-clear semantics. `am
     * broadcast --es value ""` DROPS the empty extra at the shell layer, so
     * the value arrives null; for these keys that null IS the intentional
     * blank (the documented way to clear), not a malformed broadcast.
     */
    private val blankClearingKeys = setOf(
        "external_catalog_url", "output_folder", "signature_text",
        "punctuation_prompt", "default_prompt", "summary_prompt",
        // TASK-858: blank is the biasing's off (no terms).
        "keyword_biasing",
        // TASK-740: blank is the pin's documented clear (inherit active).
        "refinement_model",
    )

    private suspend fun set(key: String?, value: String?, entry: String?): String {
        if (key == null) return setError("missing key extra")
        val effectiveValue = if (value == null && key in blankClearingKeys) "" else value
        if (effectiveValue == null) return setError("missing value extra for key '$key'")
        val value = effectiveValue
        // Lookup and invocation must stay separate: a found handler whose
        // validation passes returns null, which must not collapse into the
        // unknown-key branch.
        val handler = setDispatch[key] ?: return setError("unknown key '$key'")
        val error = handler(value, entry)
        if (error != null) return setError(error)
        return setAck(key, value, entry)
    }

    /**
     * The three prompt savers persist a capped copy (PROMPT_CAP); every other
     * text key stores verbatim. The ack must mirror what the store keeps:
     * echoing a truncated value for a verbatim key would recreate the exact
     * ack-vs-readback divergence this exists to close (TASK-485).
     */
    private val promptCappedKeys = setOf("summary_prompt", "punctuation_prompt", "default_prompt", "keyword_biasing")
    private fun setAck(key: String, value: String, entry: String?): String = JSONObject()
        .put("op", OP_SET)
        .put("key", key)
        .apply { if (key == "sherpa_path") put("entry", entry) }
        .put(
            "value",
            if (key in promptCappedKeys) {
                value.take(PreferencesManager.PROMPT_CAP)
            } else {
                value
            }
        )
        .toString()

    /**
     * Same rule as TaskerRequestReceiver.isKnownBackendId (llm + built-in ids +
     * the external: prefix; dangling external ids fail loudly downstream at
     * model load), keyed on [BuiltInBackendIds] instead of the catalog asset so
     * this class stays JVM-testable without BundledCatalog.attach. The catalog
     * is pinned to that id set by BundledModelCatalogTest, so both checks
     * accept the same ids.
     */
    private fun isKnownBackend(id: String): Boolean = BuiltInBackendIds.isSelectableBackendId(id)

    /** Every set error carries the full key list: a debugging tool should self-describe. */
    private fun setError(message: String): String = JSONObject()
        .put("op", OP_SET)
        .put("error", message)
        .put("supportedKeys", JSONArray(SET_KEYS))
        .toString()

    /**
     * TASK-736: the voice-note identity cache (RAM, names included - this
     * is the explicit adb inspection surface the E2E debugging needed; the
     * field report came back "no label" and nothing else could tell a
     * never-cached note from a duration-mismatch refusal).
     */
    private fun identityCache(): String {
        val cache = identityCache ?: return JSONObject()
            .put("op", OP_IDENTITY_CACHE)
            .put("error", "cache not wired")
            .toString()
        val array = JSONArray()
        for (note in cache.snapshot()) {
            array.put(
                JSONObject()
                    .put("package", note.packageName)
                    .put("sender", note.sender)
                    .put("durationSeconds", note.durationSeconds)
                    .put("postedAtMs", note.postedAtMs))
        }
        return JSONObject()
            .put("op", OP_IDENTITY_CACHE)
            .put("accepting", cache.accepting)
            .put("count", array.length())
            .put("entries", array)
            .toString()
    }

    /**
     * ALL records, not just the valid ones: dangling entries (dir removed from
     * disk) are exactly what a debugging session needs to see. Each element is
     * the record's own persisted JSON ([ExternalModelRecord.toJson], which is
     * what the store serializes) plus the derived backendId.
     */
    private suspend fun records(): String {
        val list = externalModels.records()
        val array = JSONArray()
        for (record in list) {
            array.put(record.toJson().put("backendId", record.backendId))
        }
        return JSONObject()
            .put("op", OP_RECORDS)
            .put("count", list.size)
            .put("records", array)
            .toString()
    }

    /**
     * TASK-974: delete one imported external record, the scripted twin of the
     * Models tab's delete (trials could import via op=import but never clean
     * up after themselves, so devices accumulated dangling debris with dead
     * pinned sources). [value] is the record id from op=records; the
     * external: backend prefix is tolerated and stripped. ONE call does the
     * whole cleanup through the shared [ExternalModelDeleter]: record, files,
     * and the selection resets when the deleted model was the active backend
     * or the refinement pin, so a scripted teardown never dangles a
     * selection. One deliberate divergence from the UI delete: no immediate
     * share-alias resync (the op stays free of Android framework
     * dependencies); the aliases converge at the next startup sync. An
     * unknown id is idempotent: deleted=false, no side effects.
     */
    private suspend fun recordDelete(value: String?): String {
        if (value.isNullOrBlank()) {
            throw IllegalArgumentException("missing 'value' extra (a record id, see op=records)")
        }
        val id = value.removePrefix(ExternalModelRecord.BACKEND_ID_PREFIX)
        val record = externalModels.records().firstOrNull { it.id == id }
        val outcome = record?.let { externalModelDeleter.delete(it) }
            ?: ExternalModelDeleter.Outcome(
                existed = false, resetActiveBackend = false, clearedRefinementPin = false)
        return JSONObject()
            .put("op", OP_RECORD_DELETE)
            .put("id", id)
            .put("deleted", outcome.existed)
            .put("resetActiveBackend", outcome.resetActiveBackend)
            .put("clearedRefinementPin", outcome.clearedRefinementPin)
            .toString()
    }

    /**
     * TASK-550 device pass: the external-model import, driven without UI. The
     * importer classifies the url (catalog-entry JSON, schema-1 CDN manifest,
     * or HuggingFace repo), exactly the path the import dialog uses. The
     * [displayName]/[licence]/[streaming] extras are the schema-1
     * index-metadata transport (TASK-912 parity with the dialog's catalog
     * pick): a manifest URL like the streaming Fritter's needs streaming=true
     * here, exactly as its catalog entry authors it.
     *
     * TASK-984 CONTRACT: with [asyncImportScope] set (the receiver, i.e.
     * every real device) this op is FIRE-AND-ACK: validation errors answer
     * synchronously, the download dispatches on the scope, the ack carries
     * dispatched=true, and the imported record arrives LATER as an outcome
     * line on the SPI channel (then via op=records; poll, do not parse
     * `record` out of the ack). Only the null-scope JVM fakes get the
     * synchronous record in the ack.
     */
    private suspend fun importModel(
        url: String?,
        family: String?,
        modelType: String?,
        displayName: String?,
        licence: String?,
        streaming: String?,
    ): String {
        if (url.isNullOrBlank()) {
            throw IllegalArgumentException("missing 'url' extra")
        }
        // TASK-618: optional family override, because URL imports are
        // detect-then-tell by design (the UI dialog owns the chooser) and a
        // headless test must be able to make the same choice the user makes.
        // Errors are THROWN: handle()'s runCatching wrapper already renders
        // them as the {op, error} envelope (one construction site, not four).
        val familyOverride = family?.let { raw ->
            ModelFamily.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                ?: throw IllegalArgumentException(
                    "unknown family '$raw' (use one of: " +
                        ModelFamily.entries.joinToString("/") { it.name } + ")")
        }
        val parsedFamily = familyOverride ?: ModelFamily.TRANSDUCER
        // Catalog-entry JSON carries its own family AND modelType; either
        // override would be silently dropped there, so say so instead of
        // diverging from the dialog path the SPI mirrors. Checked BEFORE the
        // pair validation: on an entry URL the override is the specific
        // error, not the pair incoherence (review round). The nullable
        // [familyOverride], not the resolved [parsedFamily], drives the
        // test: an EXPLICIT family=TRANSDUCER on an entry URL is still an
        // override the entry would drop (simplify round: the resolved
        // default made it indistinguishable from absent).
        if ((familyOverride != null || modelType != null) &&
            ExternalModelImporter.isCatalogEntryUrl(url)
        ) {
            throw IllegalArgumentException(
                "family/model_type overrides apply to repo URLs only; entry JSON carries its own")
        }
        // model_type carries the CTC subtype (the dialog's nemo/zipformer
        // selector). Validated against the resolved family HERE (review
        // round): the repo-URL import path never runs isValidModelType, and
        // an incoherent pair (family=TRANSDUCER with nemo_ctc) would persist
        // and native-exit at load, the exit(255) class, debug build or not.
        if (modelType != null && !ModelFamilySupport.isValidModelType(parsedFamily, modelType)) {
            throw IllegalArgumentException(
                "model_type '$modelType' is not valid for family ${parsedFamily.name}")
        }
        // Streaming extra: a strict "true"/"false" (a typo must not silently
        // mean false, which would trip the bare-manifest rejection below with
        // no hint why).
        val streamingFlag = streaming?.let { raw ->
            when (raw.lowercase()) {
                "true" -> true
                "false" -> false
                else -> throw IllegalArgumentException(
                    "streaming extra '$raw' is not a boolean (use true or false)")
            }
        } ?: false
        // TASK-984: every check above stays in the SYNCHRONOUS reply so a
        // bad call still answers its error envelope. Only the download,
        // which can run for many minutes, moves off the broadcast. Both
        // arms run the SAME import call through this lambda: a future
        // importer parameter added to one arm cannot silently diverge the
        // other.
        val runImport: suspend () -> ExternalModelRecord = {
            importer.importFromUrlWithMetadata(
                url,
                displayName = displayName,
                licence = licence,
                modelType = modelType,
                family = parsedFamily,
                streaming = streamingFlag,
            )
        }
        val scope = asyncImportScope
        if (scope != null) {
            // TASK-989: with the Models surface wired, prefer ITS dispatch:
            // the import then rides the ViewModel path, so the state
            // renders in the UI and cancel/retry are live scriptable
            // affordances (op=import_cancel / op=import_retry; observation
            // via op=import_state and op=records). Only reachable with all
            // optional extras at their defaults: the bridge's dispatch is
            // the dialog's own shape (entry JSONs and manifests carry their
            // own family; a bare repo URL defaults to TRANSDUCER exactly as
            // the dialog's untouched selector does).
            //
            // One busy check covering BOTH lanes (simplify round): the
            // wired surface's own state AND the headless arm's guard: a
            // headless import in flight must also refuse a wired dispatch,
            // or two multi-GB downloads race one importer and one store.
            // Residual (review round): the check is check-then-act; a wired
            // and a headless dispatch arriving in the same millisecond can
            // still both pass it (the wired Importing state only flips once
            // the ViewModel coroutine enters its mutex). Accepted for a
            // debug tool: same-lane dispatches serialize on the ViewModel
            // mutex and the headless CAS.
            val wiredImporting = ExternalImportSpiBridge.importInFlight?.invoke() == true
            if (wiredImporting || asyncImportInFlight.get()) {
                throw IllegalArgumentException(
                    "an import is already in flight (op=import_state reports the " +
                        "wired one; op=records and the TestSpi channel the headless one)")
            }
            val wiredDispatch = ExternalImportSpiBridge.dispatchUrlImport
            if (wiredDispatch != null && displayName == null &&
                family == null && modelType == null && licence == null && streaming == null
            ) {
                wiredDispatch(url)
                return ack(OP_IMPORT) {
                    put("dispatched", true)
                    put("surface", "viewmodel")
                    put("url", url)
                }
            }
            if (!asyncImportInFlight.compareAndSet(false, true)) {
                throw IllegalArgumentException(
                    "an async import is already in flight; poll op=records or the " +
                        "TestSpi logcat channel for its outcome")
            }
            // No dispatcher HERE: the scope's own context decides (the
            // @ApplicationScope contract puts the dispatcher choice at the
            // owner site; the receiver passes the app scope composed with
            // IO, and the unit tests pass Unconfined for determinism).
            scope.launch {
                headlessImportJob = kotlin.coroutines.coroutineContext[Job]
                try {
                    val record = runImport()
                    asyncImportOutcome(ack(OP_IMPORT) {
                        put("result", "imported")
                        put("backendId", record.backendId)
                    })
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    asyncImportOutcome(ack(OP_IMPORT) {
                        put("result", "failed")
                        put("error", t.message ?: t.javaClass.simpleName)
                    })
                } finally {
                    asyncImportInFlight.set(false)
                }
            }
            return ack(OP_IMPORT) {
                put("dispatched", true)
                put("url", url)
            }
        }
        val record = runImport()
        return ack(OP_IMPORT) {
            put("record", record.toJson().put("backendId", record.backendId))
        }
    }

    /**
     * TASK-791 device proof: unloads every loaded model through the
     * production TranscriptionBackendManager.unloadAll path (the same call
     * the UI Unload buttons make), so a mid-generation unload can be fired
     * on device without a UI tap. The drain-release wiring under test makes
     * this safe while a native call is in flight; the reply means the
     * LOGICAL unload ran, not that native memory is already freed (see the
     * manager's TASK-789 KDoc). Debug receiver only.
     */
    private fun unload(): String {
        val manager = requireNotNull(backendManager) {
            "unload requires the backend manager; this construction is debug-only"
        }
        manager.unloadAll()
        return JSONObject().put("op", OP_UNLOAD).put("unloaded", true).toString()
    }

    /**
     * The effective tier both tier-reading ops answer with: the SAME
     * derivation the Models tab reads at composition (honors the
     * process-only debug override). Null without a context (the unit fakes).
     */
    private fun effectiveRamTier(): DeviceCompatibility.RamTier? =
        appContext?.let { DeviceCompatibility.ramTier(it) }

    /**
     * TASK-1021: force the device RAM tier (value: constrained|standard|
     * high|off; anything else answers usage). PROCESS-ONLY: a restart
     * clears it. The Models tab reads the tier at composition, so after
     * setting it re-enter the tab (switch away and back) to recompose.
     */
    private fun ramTier(value: String?): String {
        val forced = when (value?.lowercase()) {
            "constrained", "entry" -> DeviceCompatibility.RamTier.CONSTRAINED
            "standard", "mid" -> DeviceCompatibility.RamTier.STANDARD
            "high" -> DeviceCompatibility.RamTier.HIGH
            "off", null -> null
            else -> return """{"op":"ram_tier","error":"value must be constrained|standard|high|off"}"""
        }
        DeviceCompatibility.debugTierOverride = forced
        val effective = effectiveRamTier()
        return JSONObject().put("op", "ram_tier").put("forced", forced?.name ?: JSONObject.NULL)
            .put("effective", effective?.name ?: JSONObject.NULL)
            .put("note", "process-only; re-enter the Models tab to recompose").toString()
    }

    /**
     * TASK-1159: the Models tab's surface readback, READ-ONLY (no preference
     * writes; ram_tier above is the write side of the band axis). Every
     * field reads the SAME source the tab consumes: the tier through
     * [DeviceCompatibility.ramTier] (the derivation the header's chips gate
     * on, honors ram_tier's process-only override), the chip selection
     * through the ModelsSurfaceState holder lambda the receiver injects,
     * and the recovery banner through [deriveExternalModelsState], the one
     * derivation ModelViewModel.externalModelState runs (same store flow,
     * same dead-source preference, same repairer predicate; no parallel
     * derivation exists). The chips' BAND axis is what fitChips answers:
     * the transient axes (the collapsible header, curated mode) are
     * composable-local and stay out; a script controls them (nav leaves
     * curated, the header defaults expanded). Context-derived fields are
     * null under the shared unit fakes (the voice_note_state convention);
     * fitFilterOn is additionally null when the receiver lambda is not
     * wired.
     */
    private suspend fun modelsState(): String {
        val records = externalModels.recordsFlow.first()
        val dead = preferences.wipedRepairDeadSources.first()
        val state = deriveExternalModelsState(records, dead, externalModels::isLoadable)
        val tier = effectiveRamTier()
        val budget = tier?.let { DeviceFitSuggestion.budgetMb[it] }
        return JSONObject()
            .put("op", OP_MODELS_STATE)
            .put("tier", tier?.name ?: JSONObject.NULL)
            .put("budgetMb", budget ?: JSONObject.NULL)
            .put("fitChips", budget != null)
            .put("fitFilterOn", fitFilterOn?.invoke() ?: JSONObject.NULL)
            .put("recoveryBanner", state.recoverableNames.isNotEmpty())
            .put("recoveryCount", state.recoverableNames.size)
            .toString()
    }

    /**
     * TASK-1159: the models:<entry id> nav's pre-start guard, the
     * navHistoryError pattern (receiver-supporting logic lives here so the
     * JVM suite drives it). The parser has already validated the id against
     * BuiltInBackendIds.ALL; this probe names the one gate the pure parser
     * cannot see: entries HIDDEN ON THIS BUILD (the stub whistle, the
     * runner-less Cohere lane) never compose their card, so the tab's
     * reveal would arm forever and a repeat nav would not refire: the exact
     * silent-no-op class the history probe closed. The render loop's
     * cleanup-work exception (a hidden entry still offering Clear for an
     * orphaned dir) stays outside the reveal's promise: that corner
     * validates card presence by dump, not by nav. [runnerPresent] is the
     * receiver's own OmniRunnerExecutor.runnerPresent(context), passed as a
     * parameter so the suite drives both arms.
     */
    internal fun navModelsError(entryId: String, runnerPresent: Boolean): String? {
        if (BuiltInBackendIds.hiddenOnThisBuild(entryId, runnerPresent)) {
            return "entry '$entryId' is hidden on this build (stub whistle or runner-less " +
                "cohere; its card renders only for on-disk cleanup work, which the reveal " +
                "cannot promise; the uiautomator dump and op=records cover that corner)"
        }
        return null
    }

    /** Both history ops share the same null-under-fakes guard. */
    private val dao: com.antivocale.app.data.local.LogDao
        get() = requireNotNull(logDao) {
            "history ops require the log dao; this construction is debug-only"
        }

    /** TASK-1122: the search op's reassembly seam, same guard story. */
    private val partsStore: com.antivocale.app.data.local.TranscriptTextStore
        get() = requireNotNull(transcriptTextStore) {
            "history ops require the transcript text store; this construction is debug-only"
        }

    /** One rendered search hit: the full result rides so the preview can cap. */
    private data class SearchHit(val id: String, val score: Double?, val result: String)

    /**
     * TASK-911: run the History search the way the ViewModel does, no UI.
     * mode=literal (default) is the DAO's SQL LIKE arm; mode=similar scores
     * the same recent window with [TranscriptFuzzySearch], best-first.
     * Rows carry an 80-char result preview so a device test can verify a
     * hit without pulling the database; at most [SEARCH_ROW_CAP] rows are
     * rendered, with the full match count beside them.
     */
    private suspend fun search(query: String?, mode: String?): String {
        if (query.isNullOrBlank()) throw IllegalArgumentException("missing 'value' extra (the query)")
        val arm = mode?.lowercase().orEmpty()
        if (arm !in listOf("", "literal", "similar")) {
            throw IllegalArgumentException("unknown mode '$mode' (use literal or similar)")
        }
        val rows = if (arm == "similar") {
            // The SAME ranking pipeline AND the same reassembly the
            // ViewModel uses (a spilled row's list field is the prefix),
            // so the op is a faithful trial oracle, not a parallel
            // implementation.
            TranscriptFuzzySearch.scoreRanked(
                partsStore.reassembledRows(dao.getAll().first()), query) { it.result }
                .map { (score, row) -> SearchHit(row.id, score, row.result) }
        } else {
            dao.searchAll(query).first().map { row -> SearchHit(row.id, null, row.result) }
        }
        val rendered = JSONArray()
        for (hit in rows.take(SEARCH_ROW_CAP)) {
            val entry = JSONObject().put("id", hit.id)
            hit.score?.let { entry.put("score", Math.round(it * 1000.0) / 1000.0) }
            entry.put("preview", hit.result.take(80))
            rendered.put(entry)
        }
        return JSONObject()
            .put("op", OP_SEARCH)
            .put("mode", if (arm == "similar") "similar" else "literal")
            .put("query", query)
            .put("count", rows.size)
            .put("rows", rendered)
            .toString()
    }

    /**
     * TASK-911: plant a SUCCESS history row without real audio, so a
     * search or history trial can stage arbitrary transcript text (a
     * deliberately mis-heard word, a repetition loop, a paragraph gap).
     * value = the result text. The row carries modelName=spi-planted so a
     * later cleanup can tell it apart from real transcripts.
     * TASK-912 (2026-12-14 device-trial gap): entry = the row's absolute
     * audio file path (optional), so playback trials can plant a PLAYABLE
     * row (the file must exist under the app's uid, e.g. staged under
     * files/shared_audio); absent keeps the original file-less plant.
     */
    private suspend fun insertLog(text: String?, filePath: String?): String {
        if (text.isNullOrBlank()) throw IllegalArgumentException("missing 'value' extra (the result text)")
        val now = System.currentTimeMillis()
        val row = com.antivocale.app.data.local.LogEntity(
            id = java.util.UUID.randomUUID().toString(),
            timestamp = now,
            taskId = "spi-log-$now",
            type = "AUDIO",
            status = "SUCCESS",
            result = text,
            filePath = filePath?.takeIf { it.isNotBlank() },
            modelName = PLANTED_MARKER,
        )
        dao.insert(row)
        return JSONObject().put("op", OP_LOG).put("id", row.id).toString()
    }

    /**
     * TASK-912: one history row by id, no run-as DB pull. Every column the
     * lean projection carries is rendered, each string capped at
     * [LOG_READ_FIELD_CAP] so the whole reply stays far under the binder
     * limit even for repetition-loop rows (the TASK-506 class); only the
     * heavy blobs (segments, firstPassTranscript, rawTranscript) are
     * absent from the row by design, because getById's projection leaves
     * them out. TASK-1132: the raw original ships as ONE bounded prefix
     * slice straight off the dao (the reply needs at most
     * [LOG_READ_FIELD_CAP] chars, so the field cap is the slice bound; the
     * old whole-column materialize-then-trim walked the multi-MB payload
     * only to keep its head), so the punctuation-pass trials keep their
     * oracle.
     */
    private suspend fun readLog(id: String?): String {
        if (id.isNullOrBlank()) throw IllegalArgumentException("missing 'value' extra (the row id)")
        val row = dao.getById(id) ?: throw IllegalArgumentException("no row with id '$id'")
        fun capped(value: String?): Any = value?.take(LOG_READ_FIELD_CAP) ?: JSONObject.NULL
        return JSONObject()
            .put("op", OP_LOG_READ)
            .put("id", row.id)
            .put("timestamp", row.timestamp)
            .put("taskId", row.taskId)
            .put("type", row.type)
            .put("status", row.status)
            .put("prompt", capped(row.prompt))
            .put("result", capped(row.result))
            .put("errorMessage", capped(row.errorMessage))
            .put("durationMs", row.durationMs)
            .put("filePath", capped(row.filePath))
            .put("audioDurationSeconds", row.audioDurationSeconds)
            .put("sourcePackageName", capped(row.sourcePackageName))
            .put("senderName", capped(row.senderName))
            .put("isPartial", row.isPartial)
            .put("failedChunkCount", row.failedChunkCount)
            .put("modelName", capped(row.modelName))
            // The slice is already bounded by the cap; a null column stays
            // null, so no take() remains on this field.
            .put("rawTranscript", dao.rawTranscriptSlice(row.id, 1, LOG_READ_FIELD_CAP) ?: JSONObject.NULL)
            .put("summary", capped(row.summary))
            .put("summarySkipReason", capped(row.summarySkipReason))
            .put("speakerSkipReason", capped(row.speakerSkipReason))
            .put("failureContext", capped(row.failureContext))
            .put("processingContext", capped(row.processingContext))
            .put("detectedLanguage", capped(row.detectedLanguage))
            .put("languagePin", capped(row.languagePin))
            .put("savedFolderName", capped(row.savedFolderName))
            .put("savedFileName", capped(row.savedFileName))
            .put("saveFailureReason", capped(row.saveFailureReason))
            .put("contentHash", capped(row.contentHash))
            .put("switchedToSibling", row.switchedToSibling)
            // TASK-1316: the origin pair (the emulator leg proves the
            // day-only render end to end through this op).
            .put("originTimestampMs", row.originTimestampMs ?: JSONObject.NULL)
            .put("originDayOnly", row.originDayOnly)
            .toString()
    }

    /**
     * TASK-912: delete one row by id, or value="planted" to sweep every
     * SPI-planted trial row (the marker the log op writes), so a scripted
     * trial can restore clean state without touching real transcripts.
     * TASK-1204 review: the single-row arm also removes the row's own
     * reading-bubble shortcut (the row is read BEFORE deletion to get its
     * task id; the planted sweep has none, planted rows carry no
     * shortcuts).
     * TASK-1335: both arms arm the deferred orphan sweep (the History
     * delete's own path); no file is unlinked at deletion time.
     */
    private suspend fun deleteLog(value: String?): String {
        if (value.isNullOrBlank()) {
            throw IllegalArgumentException("missing 'value' extra (a row id, or 'planted')")
        }
        val deleted: Int
        if (value.equals("planted", ignoreCase = true)) {
            deleted = dao.deleteByModelNameWithParts(PLANTED_MARKER)
        } else {
            val taskId = dao.getById(value)?.taskId
            deleted = dao.deleteByIdWithParts(value)
            if (deleted > 0 && taskId != null) {
                com.antivocale.app.service.BubbleConversations.removeForTask(appContext!!, taskId)
            }
        }
        // TASK-1335: NO unlink at deletion time (the premortem's hand-staged
        // fixture and in-flight stories); the debug op arms the same
        // deferred orphan sweep the History delete arms, guarded the same
        // way (nothing actually deleted arms nothing), so the trial cannot
        // diverge from the product arms. Null under the shared unit fakes,
        // which then simply do not arm anything.
        if (deleted > 0) orphanSweeper?.scheduleAfterRowDeletion()
        return JSONObject().put("op", OP_LOG_DELETE).put("deleted", deleted).toString()
    }

    /**
     * TASK-1037 phase 1, the device proof of the decode-and-discard resume:
     * decode the file twice (full; then from the offset) and report whether
     * the offset run's samples are byte-identical to the full decode sliced
     * at the offset. value = the audio file path (readable by the app's uid;
     * stage it under files/shared_audio like PROCESS_REQUEST does), entry =
     * the offset in 16 kHz output samples. The EOS refusal (offset at or past
     * the decoded length) is itself a probe arm: it proves the
     * ConversionFailed refusal fires instead of a silent empty stint. Runs
     * synchronously inside the broadcast: keep the file short (the 2-3 min
     * clip class); long-file stints belong to phase 3's async ops.
     */
    // ---- TASK-1037 phase 3: the resumable-session ops ----

    /**
     * op=session_state: the session table (the live set by construction) with
     * each session's frozen identity, progress and counters, plus the store's
     * contiguous-prefix offset and chunk count. The device-proof read: an
     * am-kill mid-run must leave an ACTIVE row whose prefix end matches the
     * last checkpoint, and a cold start must leave it PAUSED_SYSTEM.
     */
    private suspend fun sessionState(): String {
        val dao = sessionDao
            ?: throw IllegalArgumentException("session store not wired (debug receiver passes the dao)")
        val sessions = JSONArray()
        for (session in dao.getActiveSessions() + dao.getPausedSessions()) {
            val prefixEnd = runCatching { dao.contiguousPrefixEnd(session.taskId) }.getOrDefault(0L)
            val chunkCount = runCatching { dao.getChunks(session.taskId).size }.getOrDefault(0)
            sessions.put(JSONObject()
                .put("taskId", session.taskId)
                .put("state", session.state)
                .put("filePath", session.filePath)
                .put("fileSizeBytes", session.fileSizeBytes)
                .put("fileMtimeMs", session.fileMtimeMs)
                .put("backendId", session.backendId)
                .put("modelPath", session.modelPath)
                .put("languagePin", session.languagePin ?: JSONObject.NULL)
                .put("source", session.source)
                .put("sourcePackage", session.sourcePackage ?: JSONObject.NULL)
                .put("senderName", session.senderName ?: JSONObject.NULL)
                .put("totalOutputSamples", session.totalOutputSamples ?: JSONObject.NULL)
                .put("accumulatedComputeMs", session.accumulatedComputeMs)
                .put("failedChunkCount", session.failedChunkCount)
                .put("blankChunkCount", session.blankChunkCount)
                .put("retriedChunkCount", session.retriedChunkCount)
                .put("crashAtOffsetCount", session.crashAtOffsetCount)
                .put("prefixEnd", prefixEnd)
                .put("chunkCount", chunkCount)
                // Phase 5: the same derivation the paused notification
                // renders (the device convergence check reads this).
                .put("remainingMinutes",
                    com.antivocale.app.transcription.SessionProgress.remainingMinutes(
                        prefixEndSamples = prefixEnd,
                        totalSamples = session.totalOutputSamples,
                        accumulatedComputeMs = session.accumulatedComputeMs)
                        ?: JSONObject.NULL)
                .put("createdAtMs", session.createdAtMs)
                .put("updatedAtMs", session.updatedAtMs))
        }
        return JSONObject()
            .put("op", OP_SESSION_STATE)
            .put("sessions", sessions)
            .put("count", sessions.length())
            .toString()
    }

    /**
     * op=word_tap, value=&lt;row id&gt;, entry=&lt;token index or "mid"&gt; (TASK-1079):
     * the History word-tap flow without the Compose click. Derives the row's
     * taps exactly as the History tab does (annotatedWithTaps over the stored
     * text and cues, TranscriptWordTaps.of positional pairing), resolves the
     * Nth rendered token's audio start, and drives the SAME seekTo the tapped
     * word drives (an idle row STARTS at the word). The reply carries the
     * token, its start, and the controller state right after, so a scripted
     * device proof reads the seek without hearing the audio.
     */
    private suspend fun wordTap(id: String?, entry: String?): String {
        if (id.isNullOrBlank()) throw IllegalArgumentException("missing 'value' extra (the row id)")
        val row = dao.getById(id) ?: throw IllegalArgumentException("no row with id '$id'")
        // getById's lean projection omits the segments blob by design, and
        // TASK-1122 increment 2: a cues-spilled row's column is only the
        // prefix. Both arms ride the parts seam (the History tab's source).
        val cues = com.antivocale.app.data.local.TimedSegmentsConverter.fromJson(
            partsStore.fullCuesOf(row.taskId))
        if (cues.isEmpty()) {
            throw IllegalArgumentException("row '$id' carries no cues")
        }
        // The History tab's two arms, in order: the diarized annotated arm,
        // else the plain polished alignment (single-speaker rows, drifted
        // annotations); the envelope estimate backs wordless cues in both.
        val fullText = partsStore.fullTextOf(row.taskId)
        val annotated = com.antivocale.app.util.SubtitleFormatter.annotatedWithTaps(fullText, cues)
        val taps: com.antivocale.app.ui.components.TranscriptWordTaps?
        val rendered: String
        if (annotated != null) {
            rendered = annotated.text
            taps = com.antivocale.app.ui.components.TranscriptWordTaps.of(
                annotated.text, annotated.startsMs)
        } else {
            val aligned = com.antivocale.app.util.SubtitleFormatter
                .alignPolishedText(fullText, cues)
                ?: throw IllegalArgumentException("row '$id' gains no taps (alignment failed)")
            rendered = fullText
            taps = com.antivocale.app.ui.components.TranscriptWordTaps.of(
                rendered,
                aligned.flatMap { cue ->
                    (cue.words.ifEmpty {
                        com.antivocale.app.transcription.TimedWords.proportionalEstimate(
                            cue.text, cue.startMs, cue.endMs).orEmpty()
                    }).map { it.startMs }
                })
        }
        if (taps == null) throw IllegalArgumentException("token count drifted from the rendering")
        val tokens = rendered.split(Regex("\\s+")).filter { it.isNotBlank() }
        val index = when (entry?.trim()) {
            null, "", "mid" -> tokens.size / 2
            else -> entry.trim().toIntOrNull()
                ?.takeIf { it in tokens.indices }
                ?: throw IllegalArgumentException("entry must be a token index 0..${tokens.size - 1} or 'mid'")
        }
        var offset = 0
        var seen = 0
        var from = 0
        while (offset < rendered.length) {
            if (rendered[offset].isWhitespace()) { offset++; continue }
            from = offset
            while (offset < rendered.length && !rendered[offset].isWhitespace()) offset++
            if (seen == index) break
            seen++
        }
        val startMs = taps.startMsAt(from)
            ?: throw IllegalArgumentException("no start at token $index")
        playbackController().seekTo(row.taskId, row.filePath, startMs)
        // The prepared listener lands in ~100ms on-device; the state read is
        // meaningful once durationMs is populated.
        kotlinx.coroutines.delay(1_500)
        return JSONObject()
            .put("op", OP_WORD_TAP)
            .put("id", row.id)
            .put("taskId", row.taskId)
            .put("tokenIndex", index)
            .put("token", tokens[index])
            .put("startMs", startMs)
            .put("nowPlaying", nowPlayingJson(playbackController(), row.taskId))
            .toString()
    }

    /**
     * TASK-912: op=playback_toggle, value=&lt;row id&gt;: the History play
     * button's exact action. The button calls
     * `playback.toggle(taskId, filePath, cues)` with the row's cues parsed
     * off the parts seam (the lean projection omits them; a spilled row's
     * column is only the prefix), so this op does the same on the SPI's own
     * controller (built like the History tab's; playback_stop releases it).
     * It is a TOGGLE like the button: the second call on the active row
     * pauses, the third resumes. Where the button shows the audio-gone
     * dialog, the op answers the error envelope (a script needs the loud
     * arm; the muted no-op would read as success). The reply waits ~1.5s
     * like word_tap so durationMs populates before the state is read.
     */
    private suspend fun playbackToggle(id: String?): String {
        if (id.isNullOrBlank()) throw IllegalArgumentException("missing 'value' extra (the row id)")
        val row = dao.getById(id) ?: throw IllegalArgumentException("no row with id '$id'")
        val filePath = row.filePath
        if (filePath == null ||
            !com.antivocale.app.ui.components.playbackFileExists(filePath)
        ) {
            throw IllegalArgumentException(
                "row '$id' has no playable audio (filePath=${filePath ?: "null"};" +
                    " planted rows need a real file to play)")
        }
        val cues = com.antivocale.app.data.local.TimedSegmentsConverter.fromJson(
            partsStore.fullCuesOf(row.taskId))
        playbackController().toggle(row.taskId, filePath, cues)
        // The prepared listener lands in ~100ms on-device; durationMs is
        // meaningful once it fires (word_tap's settle).
        kotlinx.coroutines.delay(1_500)
        return JSONObject()
            .put("op", OP_PLAYBACK_TOGGLE)
            .put("id", row.id)
            .put("taskId", row.taskId)
            .put("nowPlaying", nowPlayingJson(playbackController(), row.taskId))
            .toString()
    }

    /**
     * op=playback_state, value=&lt;taskId optional&gt;: the SPI playback
     * controller's NowPlaying (null when idle). The TASK-1079 device proof's
     * read side.
     */
    private fun playbackState(value: String?): String = JSONObject()
        .put("op", OP_PLAYBACK_STATE)
        .put("nowPlaying", nowPlayingJson(playbackController(), value?.takeIf { it.isNotBlank() }))
        .toString()

    /**
     * op=playback_stop: pause and release the SPI playback controller (the
     * scripted trial's cleanup; the controller is NOT the History tab's own
     * instance, so this never touches a user-started playback).
     */
    private fun playbackStop(): String {
        val controller = spiPlayback
        spiPlayback = null
        if (controller == null) return JSONObject()
            .put("op", OP_PLAYBACK_STOP).put("stopped", false).toString()
        controller.release()
        return JSONObject().put("op", OP_PLAYBACK_STOP).put("stopped", true).toString()
    }

    private fun nowPlayingJson(
        controller: com.antivocale.app.ui.components.ResultPlaybackController,
        taskId: String?,
    ): Any {
        val state = controller.state.value ?: return JSONObject.NULL
        return JSONObject()
            .put("taskId", state.taskId)
            .put("playing", state.playing)
            .put("positionMs", state.positionMs)
            .put("durationMs", state.durationMs)
            .put("matchesTask", taskId == null || taskId == state.taskId)
    }

    /** The SPI's own playback controller, built like the History tab's
     * (rememberResultPlayback's construction, non-composable). COMPANION
     * state: the receiver builds a fresh TestSpiOps per broadcast. */
    private fun playbackController(): com.antivocale.app.ui.components.ResultPlaybackController {
        spiPlayback?.let { return it }
        val context = appContext ?: throw IllegalArgumentException(
            "playback not wired (debug receiver passes the app context)")
        val attrs = android.media.AudioAttributes.Builder()
            .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val audioManager = context.getSystemService(android.content.Context.AUDIO_SERVICE)
            as android.media.AudioManager
        val controller = com.antivocale.app.ui.components.ResultPlaybackController(
            audioFocus = com.antivocale.app.ui.components.PlatformAudioFocus(audioManager, attrs),
            speechAttributes = attrs,
        )
        spiPlayback = controller
        return controller
    }

    // ---- TASK-912: the benchmark ops (the Model tab's button, no tap) ----

    /** The resolved dispatch target the coordinator takes (the button's args). */
    private data class BenchmarkDispatch(
        val backendId: String,
        val modelPath: String,
        val displayName: String,
    )

    /**
     * The entry-id to dispatch-target resolution the Model tab performs at
     * click time: a built-in entry resolves the variant's saved dir through
     * the SAME downloader call the button makes (an undownloaded variant is
     * the button's silent no-op; here it must be the loud error a script
     * needs) and titles it through the SAME standalone-title resolve the
     * button's dialog now titles through (TASK-1225); an
     * `external:` id resolves the record the ExternalModelsSection click
     * passes (record dir + display name).
     */
    private suspend fun resolveBenchmarkTarget(entryId: String, variant: String?): BenchmarkDispatch {
        return if (entryId.startsWith(com.antivocale.app.data.ExternalModelRecord.BACKEND_ID_PREFIX)) {
            val record = externalModels.byId(
                entryId.removePrefix(com.antivocale.app.data.ExternalModelRecord.BACKEND_ID_PREFIX))
                ?: throw IllegalArgumentException(
                    "no external record for '$entryId' (op=records lists the imported ones)")
            BenchmarkDispatch(record.backendId, record.dir, record.displayName)
        } else {
            val context = requireContext(OP_BENCHMARK)
            val catalogEntry = com.antivocale.app.data.catalog.BundledCatalog.byId(entryId)
                ?: throw IllegalArgumentException(
                    "unknown catalog entry '$entryId' (or pass an external:<id> backend id)")
            val variantName = variant?.takeIf { it.isNotBlank() } ?: catalogEntry.defaultVariant.name
            if (catalogEntry.variant(variantName) == null) {
                throw IllegalArgumentException("entry '$entryId' has no variant '$variantName'")
            }
            val path = com.antivocale.app.transcription.SherpaModelDownloader.of(entryId)
                .getModelPath(context, variantName)
                ?: throw IllegalArgumentException(
                    "variant '$entryId/$variantName' is not downloaded " +
                        "(op=model_download can fetch it first)")
            BenchmarkDispatch(
                entryId, path,
                context.standaloneVariantTitle(entryId, variantName))
        }
    }

    /**
     * TASK-912: op=benchmark, value=&lt;entry id&gt;, entry=&lt;variant
     * name optional&gt;: the Model tab's benchmark button without the tap.
     * Dispatches through the SAME [BenchmarkCoordinator] the dialog's
     * ViewModel relays, so the run measures exactly what the button
     * measures (the 1176 honesty rules: prefs + language policy + provider
     * config assembly, the Cohere exec lane with its ENTRY-keyed result
     * id, the shared 10s sample). ASYNC like op=import: a slow model
     * outruns the broadcast window, so the run rides the async lane and
     * the ack carries the dispatch; poll op=benchmark_state for the
     * outcome. One process-wide run at a time: a dispatch while one runs
     * cancels it first (the dialog's own restart semantics; on the exec
     * lane the cancel also destroys the omni_runner subprocess).
     */
    private suspend fun benchmark(entryId: String?, variant: String?): String {
        val coordinator = benchmarkCoordinator ?: throw IllegalArgumentException(
            "benchmark requires the benchmark coordinator; this construction is debug-only")
        val scope = asyncImportScope ?: throw IllegalArgumentException(
            "benchmark requires the async scope (debug receiver passes it)")
        if (entryId.isNullOrBlank()) throw IllegalArgumentException("missing 'value' extra (the entry id)")
        val target = resolveBenchmarkTarget(entryId, variant)
        coordinator.startBenchmark(target.backendId, target.modelPath, target.displayName, scope)
        return JSONObject()
            .put("op", OP_BENCHMARK)
            .put("dispatched", true)
            .put("backendId", target.backendId)
            .put("target", target.displayName)
            .put("note", "poll op=benchmark_state; op=benchmark_cancel stops the run")
            .toString()
    }

    /**
     * TASK-912: op=benchmark_state: the coordinator's live run state as one
     * JSON line (idle / running with progress / complete with the persisted
     * result / error with the message), plus the target name. Debug-build
     * note: the dialog's ViewModel relays the same flows, so a run this op
     * started renders in an open benchmark dialog too (one engine, one
     * state).
     */
    private fun benchmarkStateOp(): String {
        val coordinator = benchmarkCoordinator ?: throw IllegalArgumentException(
            "benchmark requires the benchmark coordinator; this construction is debug-only")
        val json = JSONObject().put("op", OP_BENCHMARK_STATE)
        when (val s = coordinator.state.value) {
            is com.antivocale.app.benchmark.BenchmarkState.Idle -> json.put("state", "idle")
            is com.antivocale.app.benchmark.BenchmarkState.Running ->
                json.put("state", "running").put("progress", s.progress)
            is com.antivocale.app.benchmark.BenchmarkState.Complete ->
                json.put("state", "complete").put("result", JSONObject(s.result.toJson()))
            is com.antivocale.app.benchmark.BenchmarkState.Error ->
                json.put("state", "error").put("error", s.message)
        }
        json.put("target", coordinator.targetName.value)
        return json.toString()
    }

    /**
     * TASK-912: op=benchmark_cancel: the dialog Cancel button's own call.
     * Cancels the in-flight run whatever started it (button or op) and, on
     * the exec lane, destroys the omni_runner subprocess; the reply says
     * whether a run was actually in flight.
     */
    private fun benchmarkCancel(): String {
        val coordinator = benchmarkCoordinator ?: throw IllegalArgumentException(
            "benchmark requires the benchmark coordinator; this construction is debug-only")
        // The coordinator computes the fact inside the cancel's own critical
        // section (review R3: a pre-snapshot would answer true for a run
        // that finished in between).
        val cancelled = coordinator.cancelBenchmark()
        return JSONObject()
            .put("op", OP_BENCHMARK_CANCEL)
            .put("cancelled", cancelled)
            .toString()
    }

    /**
     * op=session_resume, value=&lt;taskId&gt;: dispatch a resume through the
     * production path ([AudioRequestIntent.resumeSession] + [InferenceEnqueue]),
     * the same shape the paused notification's Resume action rides. The ack
     * says whether the start succeeded; the drain's validation (fingerprint,
     * frozen model) is observed via the log row and session_state.
     */
    private suspend fun sessionResume(taskId: String?): String {
        val context = appContext
            ?: throw IllegalArgumentException("resume dispatch needs the app context")
        if (taskId.isNullOrBlank()) {
            throw IllegalArgumentException("missing 'value' extra (the session taskId)")
        }
        val outcome = com.antivocale.app.service.InferenceEnqueue.start(
            context, com.antivocale.app.service.AudioRequestIntent.resumeSession(context, taskId))
        return JSONObject()
            .put("op", OP_SESSION_RESUME)
            .put("taskId", taskId)
            .put("outcome", outcome.javaClass.simpleName)
            .toString()
    }

    /**
     * op=session_pause, value=&lt;taskId&gt;: dispatches the production
     * ACTION_PAUSE_TASK control delivery (the same intent the History row
     * and the notification's Pause button send). The ack says whether the
     * service start was dispatched; arming is the orchestrator gate's
     * business inside the service (a stale or unknown id is a logged
     * no-op). The pause itself lands at the next chunk boundary; verify
     * via session_state (PAUSED_USER) and the row (PAUSED).
     */
    private fun sessionPause(taskId: String?): String =
        // TASK-1037 phase 4: the op rides the SAME production delivery the
        // History row and the notification button use (the control-service
        // intent), so a device proof exercises the real path; the
        // orchestrator gate makes a stale or unknown id a logged no-op
        // inside the service. The start is only restricted when no service
        // is running (nothing pausable anyway), reported as dispatched
        // false with the reason instead of failing the broadcast.
        dispatchControl(OP_SESSION_PAUSE, taskId,
            com.antivocale.app.service.AudioRequestIntent::pauseTask)

    /**
     * op=session_cancel, value=&lt;taskId&gt;: dispatches the production
     * ACTION_CANCEL_TASK control delivery (the History row's cancel), so a
     * device proof can time how fast a running pass stops (TASK-1060.5's
     * cancel latency). Same ack shape as session_pause; the outcome lands on
     * the log row (CANCELLED) and in session_state.
     */
    private fun sessionCancel(taskId: String?): String =
        dispatchControl(OP_SESSION_CANCEL, taskId,
            com.antivocale.app.service.AudioRequestIntent::cancelTask)

    /** The shared control-delivery body of session_pause and session_cancel. */
    private fun dispatchControl(
        op: String,
        taskId: String?,
        build: (android.content.Context, String) -> android.content.Intent,
    ): String {
        val context = appContext
            ?: throw IllegalArgumentException("$op dispatch needs the app context")
        if (taskId.isNullOrBlank()) {
            throw IllegalArgumentException("missing 'value' extra (the session taskId)")
        }
        var failure: String? = null
        val dispatched = try {
            context.startService(build(context, taskId))
            true
        } catch (e: Exception) {
            failure = e.javaClass.simpleName
            false
        }
        val reply = JSONObject()
            .put("op", op)
            .put("taskId", taskId)
            .put("dispatched", dispatched)
        failure?.let { reply.put("error", it) }
        return reply.toString()
    }

    /**
     * op=transcribe_file, value=&lt;absolute app-readable path&gt;: the
     * scripted enqueue instrument. Dispatches a transcription request for a
     * staged file through the production enqueue path with the share origin
     * (the session-eligible shape, TASK-1037), so a device proof can start a
     * real run with no activity, no BAL gate, and no unlock. The task id is
     * spi-tr-prefixed so scripted runs stay identifiable in History beside
     * real ones. Errors: missing path, or the path is not a readable file.
     */
    /**
     * TASK-1220: op=auto_copy_state reads, writes or clears the auto-copy
     * gates the new GLOBAL-WINS policy consumes. `entry` absent = the GLOBAL
     * lane: `value` absent reads (`explicit` is null = key never written,
     * i.e. never touched), "true"/"false" writes, "clear" removes the key so
     * the never-touched state re-resolves (the restore story; a plain write
     * of false would leave the device in the explicit-OFF state, which the
     * three-state semantic distinguishes). `entry` = package = the PER-APP
     * lane: `value` absent reads, "true"/"false" writes. Both lanes ack with
     * the resulting state.
     */
    private suspend fun autoCopyState(value: String?, entry: String?): String {
        val json = if (entry.isNullOrBlank()) {
            when (value) {
                null -> {}
                "true", "false" -> preferences.saveAutoCopyEnabled(value.toBoolean())
                "clear" -> preferences.clearAutoCopyEnabled()
                else -> throw IllegalArgumentException("unsupported value '$value' for op=$OP_AUTO_COPY_STATE (absent=read, true|false=write, clear=remove the key)")
            }
            JSONObject()
                .put("op", OP_AUTO_COPY_STATE).put("lane", "global")
                .put("explicit", preferences.autoCopyEnabledExplicit.first() ?: JSONObject.NULL)
                .put("enabled", preferences.autoCopyEnabled.first())
                .put("cleared", value == "clear")
        } else {
            val context = requireContext(OP_AUTO_COPY_STATE)
            val pkg = entry.trim()
            val perApp = com.antivocale.app.data.PerAppPreferencesManager(context)
            when (value) {
                null, "true", "false" -> {
                    if (value != null) {
                        perApp.updatePreferencesForPackage(pkg) { copy(autoCopy = value.toBoolean()) }
                    }
                    JSONObject()
                        .put("op", OP_AUTO_COPY_STATE).put("lane", "per_app").put("entry", pkg)
                        .put("autoCopy", perApp.getCurrentPreferences(pkg).autoCopy)
                }
                else -> throw IllegalArgumentException("unsupported value '$value' for the per-app lane (absent=read, true|false=write)")
            }
        }
        return json.toString()
    }

    /**
     * op=retired_model_state: the retired-model notice's read (TASK-1223).
     * Scans files/models for retired artifacts exactly as the startup notice
     * lane does (the frozen [RetiredModelDirs] sets), and reports the
     * recorded keep-or-free decision (null = never decided, the state the
     * notice keys on) and whether the notice is CURRENTLY posted (null when
     * the shade cannot be reached). Under the unit fakes the context-derived
     * fields degrade honestly, like voice_note_state's probes.
     */
    private suspend fun retiredModelState(): String {
        val context = requireContext(OP_RETIRED_MODEL_STATE)
        val found = com.antivocale.app.data.catalog.RetiredModelDirs.scan(
            java.io.File(context.filesDir, com.antivocale.app.data.catalog.RetiredModelDirs.MODELS_SUBDIR))
        val decision = preferences.retiredModelChoice.firstOrNull()
        val posted = runCatching {
            context.getSystemService(android.app.NotificationManager::class.java)
                ?.activeNotifications
                ?.any { it.id == com.antivocale.app.receiver.RetiredModelNotice.NOTIFICATION_ID }
        }.getOrNull()
        val foundJson = org.json.JSONArray()
        for (artifact in found) {
            foundJson.put(JSONObject()
                .put("name", artifact.name)
                .put("displayName", artifact.displayName)
                .put("directory", artifact.isDirectory)
                .put("sizeBytes", artifact.sizeBytes))
        }
        return JSONObject()
            .put("op", OP_RETIRED_MODEL_STATE)
            .put("found", foundJson)
            .put("decision", decision ?: JSONObject.NULL)
            .put("posted", posted ?: JSONObject.NULL)
            .toString()
    }

    /**
     * op=retired_model_choose, value=keep|free|reset: the retired-model
     * notice's choice arms without the taps (TASK-1223). keep and free drive
     * the SAME [com.antivocale.app.receiver.RetiredModelCleanup] handlers the
     * notification actions and the confirm dialog drive; free re-scans first
     * and refuses when nothing retired is present (a decision must not be
     * recorded for a delete that did not happen). reset REMOVES the decision
     * key so the never-decided state re-resolves (the auto_copy_state clear
     * precedent: the scripted restore story).
     */
    private suspend fun retiredModelChoose(value: String?): String {
        val context = requireContext(OP_RETIRED_MODEL_CHOOSE)
        var freed: Long? = null
        when (value) {
            com.antivocale.app.receiver.RetiredModelCleanup.CHOICE_KEEP ->
                com.antivocale.app.receiver.RetiredModelCleanup.keep(context, preferences)
            com.antivocale.app.receiver.RetiredModelCleanup.CHOICE_FREE -> {
                freed = com.antivocale.app.receiver.RetiredModelCleanup.freeFoundIfPresent(
                    context, preferences, llmLaneRetirement)
                    ?: return JSONObject().put("op", OP_RETIRED_MODEL_CHOOSE)
                        .put("error", "no retired artifacts present; nothing to free").toString()
                // TASK-1284: the verdict keys on the post-pass disk state,
                // the same re-check discipline freeUp itself uses to record
                // the decision (existence on disk, never the delete return
                // values). A persisted free attests an EARLIER pass, so a
                // reappeared artifact whose delete fails or frees nothing
                // must answer the error envelope instead of riding the stale
                // decision; a byte-ful partial carries the bytes that did go
                // away, and a clean disk answers success even at 0 bytes (an
                // empty artifact deletes successfully, TASK-1281).
                val survivors = com.antivocale.app.data.catalog.RetiredModelDirs.scan(
                    java.io.File(context.filesDir, com.antivocale.app.data.catalog.RetiredModelDirs.MODELS_SUBDIR))
                if (survivors.isNotEmpty()) {
                    val envelope = JSONObject().put("op", OP_RETIRED_MODEL_CHOOSE)
                        .put("error", "delete incomplete; retired artifacts remain")
                    if (freed > 0L) envelope.put("freedBytes", freed)
                    return envelope.toString()
                }
            }
            "reset" -> preferences.clearRetiredModelChoice()
            else -> throw IllegalArgumentException("unsupported value '$value' for op=$OP_RETIRED_MODEL_CHOOSE (keep|free|reset)")
        }
        val json = JSONObject()
            .put("op", OP_RETIRED_MODEL_CHOOSE)
            .put("value", value)
            .put("decision", preferences.retiredModelChoice.firstOrNull() ?: JSONObject.NULL)
        freed?.let { json.put("freedBytes", it) }
        return json.toString()
    }

    private fun transcribeFile(path: String?, entry: String?, sourcePackage: String?): String {
        val context = appContext
            ?: throw IllegalArgumentException("transcribe dispatch needs the app context")
        if (path.isNullOrBlank()) {
            throw IllegalArgumentException("missing 'value' extra (the absolute file path)")
        }
        val file = java.io.File(path)
        if (!file.isFile) {
            throw IllegalArgumentException("not a file: $path")
        }
        val taskId = "spi-tr-${System.currentTimeMillis()}-" +
            java.util.UUID.randomUUID().toString().substring(0, 8)
        // TASK-1084: entry carries the optional speaker-count hint
        // ("2", "3", ...); absent or unparseable = auto.
        val speakerHint = entry?.trim()?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val intent = com.antivocale.app.service.AudioRequestIntent.make(
            context, com.antivocale.app.service.InferenceService.SOURCE_SHARE,
            taskId, file.absolutePath,
            // TASK-1220 emulator leg: mode optionally carries the source
            // package, so the per-app auto-copy arm of the gate is exercised
            // (absent = no source app, exactly the production share shape).
            sourcePackage = sourcePackage?.takeIf { it.isNotBlank() },
            speakerCountHint = speakerHint)
        val outcome = com.antivocale.app.service.InferenceEnqueue.start(context, intent)
        return JSONObject()
            .put("op", OP_TRANSCRIBE_FILE)
            .put("taskId", taskId)
            .put("outcome", outcome.javaClass.simpleName)
            .toString()
    }

    /**
     * op=retranscribe, value=&lt;row id&gt;, entry=&lt;backend id&gt;: the History
     * row's "retranscribe with another model" action (TASK-1159 slice D),
     * the RetranscribeDialog pick's own dispatch. The guards answer the
     * error envelope BEFORE any effect: an unknown row, a row that is not
     * AUDIO or carries no file (the button's own gate), a gone audio file
     * (where the UI toasts, the op is the loud arm), an unknown backend
     * id, or a backend with no installed model (the dialog lists
     * installed backends only). The dispatch is LogsViewModel's
     * dispatchTranscription shape verbatim (fresh task id, the row's
     * prompt and file, SOURCE_RETRANSCRIBE, the chosen backend override,
     * the row's sender and origin stamps; the language/count/labels
     * riders stay absent exactly like the backend arm) through
     * [com.antivocale.app.service.InferenceEnqueue.start], the ONE
     * enqueue path. The fresh task id carries the spi-re- prefix so
     * scripted runs stay identifiable beside real ones (the
     * transcribe_file precedent; the task-id derivation is each caller's
     * contract, AudioRequestIntent's KDoc). The ack mirrors
     * transcribe_file's: the outcome names the enqueue Outcome (the UI's
     * Failed arm posts a user-facing history error the SPI ack reports
     * instead). The TASK-432 long-audio advisory is deliberately NOT
     * evaluated: it is a confirm dialog the receiver cannot host, every
     * non-UI origin (Tasker, share, Open Transcribe, transcribe_file)
     * already enqueues without it, and the pipeline's own duration valve
     * stays the enforcement; mind long audio when scripting. The
     * active-backend re-run WITHOUT a chosen model is notify_action
     * value=rerun_suspended's arm (documented in the docs table).
     */
    private suspend fun retranscribe(rowId: String?, backendId: String?): String {
        if (rowId.isNullOrBlank()) {
            throw IllegalArgumentException("missing 'value' extra (the row id)")
        }
        if (backendId.isNullOrBlank()) {
            throw IllegalArgumentException(
                "missing 'entry' extra (the backend id to re-run with; the active-backend " +
                    "re-run is notify_action value=rerun_suspended's arm)")
        }
        // The registry is the receiver's injected pair (the dialog's own
        // membership source); the shared unit fakes construct without it
        // and this arm answers the not-wired envelope like the dao guard.
        val registry = requireNotNull(backendRegistry) {
            "retranscribe requires the backend registry; this construction is debug-only"
        }
        val context = requireContext(OP_RETRANSCRIBE)
        val row = dao.getById(rowId)
            ?: throw IllegalArgumentException("no row with id '$rowId'")
        val entry = row.toLogEntry()
        if (entry.type != com.antivocale.app.ui.viewmodel.LogEntry.Type.AUDIO) {
            throw IllegalArgumentException(
                "row '$rowId' is ${entry.type.name}, not AUDIO; the retranscribe " +
                    "action exists on audio rows only")
        }
        val filePath = entry.filePath
            ?: throw IllegalArgumentException("row '$rowId' has no audio file")
        if (!File(filePath).isFile) {
            throw IllegalArgumentException(
                "audio file is gone: $filePath (the button shows the gone-file " +
                    "toast; a script needs the loud arm)")
        }
        val descriptor = registry.byBackendId(backendId)
            ?: throw IllegalArgumentException(
                "unknown backend id '$backendId' (op=get paths names the saved ones; " +
                    "external: ids come from op=records)")
        // The dialog's own installed filter (getAvailableAudioBackendsWithModels
        // is the manager list plus this path check; every backend supportsAudio
        // today, so the path check IS the picker's effective membership).
        if (descriptor.modelPathFlow(preferences).first().isNullOrBlank()) {
            throw IllegalArgumentException(
                "backend '$backendId' has no installed model (the retranscribe " +
                    "picker lists installed backends only; op=get paths or model_path)")
        }
        val taskId = "spi-re-${System.currentTimeMillis()}-" +
            java.util.UUID.randomUUID().toString().substring(0, 8)
        val serviceIntent = android.content.Intent(
            context, com.antivocale.app.service.InferenceService::class.java).apply {
            putExtra(com.antivocale.app.receiver.TaskerRequestReceiver.EXTRA_TASK_ID, taskId)
            putExtra(
                com.antivocale.app.receiver.TaskerRequestReceiver.EXTRA_REQUEST_TYPE,
                com.antivocale.app.receiver.TaskerRequestReceiver.REQUEST_TYPE_AUDIO)
            putExtra(com.antivocale.app.receiver.TaskerRequestReceiver.EXTRA_PROMPT, entry.prompt)
            putExtra(com.antivocale.app.receiver.TaskerRequestReceiver.EXTRA_FILE_PATH, filePath)
            putExtra(
                com.antivocale.app.service.InferenceService.EXTRA_SOURCE,
                com.antivocale.app.service.InferenceService.SOURCE_RETRANSCRIBE)
            putExtra(
                com.antivocale.app.service.InferenceService.EXTRA_BACKEND_OVERRIDE, backendId)
            entry.sourcePackageName?.let {
                putExtra(com.antivocale.app.service.InferenceService.EXTRA_SOURCE_PACKAGE, it) }
            entry.senderName?.let {
                putExtra(com.antivocale.app.service.InferenceService.EXTRA_SENDER_NAME, it) }
            entry.originTimestampMs?.let {
                putExtra(
                    com.antivocale.app.service.InferenceService.EXTRA_ORIGIN_TIMESTAMP_MS, it) }
            if (entry.originDayOnly) {
                putExtra(
                    com.antivocale.app.service.InferenceService.EXTRA_ORIGIN_DAY_ONLY, true) }
        }
        val outcome = com.antivocale.app.service.InferenceEnqueue.start(context, serviceIntent)
        return JSONObject()
            .put("op", OP_RETRANSCRIBE)
            .put("rowId", rowId)
            .put("backendId", backendId)
            .put("taskId", taskId)
            .put("outcome", outcome.javaClass.simpleName)
            .toString()
    }

    /**
     * op=ask_probe, value=&lt;question&gt;: the Ask AI chip's own retrieval and
     * prompt (TASK-1159 slice D), the most advanced arm demonstrable in
     * the JVM. The Gemma gate runs FIRST (the chip renders only when a
     * model is configured, so an unconfigured ask answers the error
     * envelope BEFORE the retrieval effect), then the SAME term
     * retrieval, reassembly, ranking and verbatim fallback the chip's
     * tap runs ([AskTranscriptsViewModel.retrieve], the shared companion
     * function) and the SAME grounded prompt build (buildPrompt with the
     * localized instruction). The reply carries the retrieved sources
     * (row id plus an 80-char preview, the search op's cap precedent),
     * the count and the prompt's length; the PROMPT BODY is deliberately
     * not returned (it is assembled transcript text; the reply stays
     * within the shapes existing ops already return). The generation
     * arm (Gemma load plus answer) is deliberately NOT run: it needs
     * the loaded LLM and its answer surface is the dialog, a
     * device-visible surface; a script validates the retrieval here and
     * the full ask on device through the chip itself. An empty
     * retrieval answers sourceCount=0 promptChars=0, the ViewModel's own
     * no-matches arm (the honest result, not an error).
     */
    private suspend fun askProbe(question: String?): String {
        if (question.isNullOrBlank()) {
            throw IllegalArgumentException("missing 'value' extra (the question)")
        }
        val modelPath = preferences.modelPath.first()
        if (modelPath.isNullOrBlank()) {
            throw IllegalArgumentException(
                "no Gemma model configured (the Ask chip renders only with Gemma; " +
                    "set key=model_path or op=get paths.llm reports the current one)")
        }
        val context = requireContext(OP_ASK_PROBE)
        val q = question.trim()
        val sources = com.antivocale.app.ui.viewmodel.AskTranscriptsViewModel
            .retrieve(dao, partsStore, q)
        // The ViewModel's own arm: an empty retrieval never builds a prompt
        // (the honest no-matches Answer with sourceCount=0); the op mirrors
        // that instead of reporting the instruction-only length.
        val promptChars = if (sources.isEmpty()) 0 else
            com.antivocale.app.ui.viewmodel.AskTranscriptsViewModel.buildPrompt(
                context.getString(com.antivocale.app.R.string.ask_transcripts_instruction),
                q, sources).length
        val rendered = JSONArray()
        for (source in sources) {
            rendered.put(JSONObject().put("id", source.id).put("preview", source.result.take(80)))
        }
        return JSONObject()
            .put("op", OP_ASK_PROBE)
            .put("question", q)
            .put("sourceCount", sources.size)
            .put("sources", rendered)
            .put("promptChars", promptChars)
            .put("note", "retrieval and prompt only; the Gemma generation arm is " +
                "deliberately not run (it needs the loaded LLM; the chip's dialog " +
                "is the device surface for the answer)")
            .toString()
    }

    /**
     * op=toast_read, no extras: the last user-visible TOAST message (TASK-1159
     * slice E). Every production toast rides ToastCompat (the five former raw
     * makeText sites migrated in this slice, the re-run feedback family this
     * op exists to verify), which records the shown message in debug builds
     * only; the recorded value is the app-rendered text (a localized string
     * or template), never transcription text, and no toast in the app can
     * carry transcription anyway. Read-only with no effect to fire, so there
     * is no null-under-fakes arm: the engine reads the same process-global
     * recording the receiver's process writes. The nothing-recorded state
     * answers the ERROR envelope instead of ok-with-null, because a script
     * verifying that feedback fired must see a missing toast loudly (the
     * TASK-1308 silent-ok class). The recording is process RAM, so a
     * restart clears it. Snackbars are deliberately OUT: they render through
     * three composable-local SnackbarHosts with no shared owner, and
     * instrumenting each emission site is the scattered-readback class the
     * slice rejected (inventory in the task).
     */
    /**
     * TASK-1315: the seven dialog surfaces TASK-1159 slice C tagged. The
     * entry carries "action" or "action:argument" (absent entry = read):
     * the actions ARE the dialog buttons' own calls through the
     * [DialogSpiBridge] handles, so a scripted trial exercises the
     * production path and the reply carries STRUCTURAL state only (which
     * dialog, which arm, which row; never transcript text). `intake` rides
     * the History browse FAB's real intake, the ONE honest opener for the
     * two intake-gated dialogs (the long-audio advisory and the
     * browse-arm duplicate); the ack says dispatched, the dialog appears
     * when the gate fires exactly as on a pick.
     */
    private fun dialogOp(value: String?, entry: String?): String {
        val targets = "long_audio_warning|duplicate_browse|duplicate_share|delete_confirm|clear_history|share_format|voices"
        val target = value
            ?: throw IllegalArgumentException("missing dialog target; valid targets (value=): $targets")
        val actions = when (target) {
            "long_audio_warning" -> "read|intake|confirm|cancel"
            "duplicate_browse" -> "read|intake|open|reprocess"
            "duplicate_share" -> "read|open|reprocess"
            "delete_confirm" -> "read|open|confirm|cancel"
            "clear_history" -> "read|open|confirm|cancel"
            "share_format" -> "read|open|pick|cancel"
            "voices" -> "read|open|pick|cancel"
            else -> throw IllegalArgumentException("unknown dialog '$target'; valid targets (value=): $targets")
        }
        fun actionError(): Nothing =
            throw IllegalArgumentException(
                "unknown action '${entry ?: "(absent entry = read)"}' for $target; valid actions (entry=): $actions")
        fun parseAction(): Pair<String, String?> {
            val raw = entry ?: return "read" to null
            val sep = raw.indexOf(':')
            return if (sep < 0) raw to null else raw.substring(0, sep) to raw.substring(sep + 1)
        }
        val (action, arg) = parseAction()
        val ack = JSONObject().put("op", OP_DIALOG).put("target", target)
        return when (target) {
            "long_audio_warning" -> when (action) {
                "read" -> ack.readArm(DialogSpiBridge.longAudio)
                "intake" -> ackDispatchIntake(arg, ack)
                "confirm" -> ack.act("confirm", DialogSpiBridge.confirmLongAudio, DialogSpiBridge.longAudio)
                "cancel" -> ack.act("cancel", DialogSpiBridge.cancelLongAudio, DialogSpiBridge.longAudio)
                else -> actionError()
            }
            "duplicate_browse" -> when (action) {
                "read" -> ack.readArm(DialogSpiBridge.browseDuplicate)
                "intake" -> ackDispatchIntake(arg, ack)
                "open" -> ack.act("open", DialogSpiBridge.openBrowseDuplicate, DialogSpiBridge.browseDuplicate)
                "reprocess" -> ack.act("reprocess", DialogSpiBridge.reprocessBrowseDuplicate, DialogSpiBridge.browseDuplicate)
                else -> actionError()
            }
            "duplicate_share" -> when (action) {
                "read" -> {
                    val list = DialogSpiBridge.shareDuplicate ?: notWiredShare()
                    ack.put("pending", list() ?: org.json.JSONArray())
                }
                "open" -> ack.actArg("open", arg, DialogSpiBridge.openShareDuplicate, "taskId", ::notWiredShare)
                "reprocess" -> ack.actArg("reprocess", arg, DialogSpiBridge.reprocessShareDuplicate, "taskId", ::notWiredShare)
                else -> actionError()
            }
            "delete_confirm" -> when (action) {
                "read" -> ack.readArm(DialogSpiBridge.deleteConfirm)
                "open" -> {
                    val sep = arg?.indexOf('/')
                    if (arg.isNullOrBlank() || sep == null || sep <= 0 || sep == arg.length - 1) {
                        throw IllegalArgumentException(
                            "delete_confirm open addresses 'entryId/variant' (entry=sherpa-onnx/tdt shape); got '$arg'")
                    }
                    val entryId = arg.substring(0, sep)
                    val variantName = arg.substring(sep + 1)
                    val open = DialogSpiBridge.openDeleteConfirm ?: notWiredKnownTarget()
                    // TASK-1315 review F2: the handle says whether the pair exists
                    // (entry AND a variant it offers); a miss answers the
                    // error envelope, never a hollow ok (the same contract
                    // every action arm carries).
                    if (!open(entryId, variantName)) throw IllegalArgumentException(
                        "no catalog entry '$entryId' offers variant '$variantName'")
                    ack.put("action", "open").put("entryId", entryId).put("variantName", variantName)
                }
                "confirm" -> ack.act("confirm", DialogSpiBridge.confirmDelete, DialogSpiBridge.deleteConfirm)
                "cancel" -> ack.act("cancel", DialogSpiBridge.dismissDelete, DialogSpiBridge.deleteConfirm)
                else -> actionError()
            }
            "clear_history" -> when (action) {
                "read" -> ack.readArm(DialogSpiBridge.clearHistory)
                "open" -> ack.act("open", DialogSpiBridge.openClearHistory, DialogSpiBridge.clearHistory)
                "confirm" -> ack.act("confirm", DialogSpiBridge.confirmClearHistory, DialogSpiBridge.clearHistory)
                "cancel" -> ack.act("cancel", DialogSpiBridge.cancelClearHistory, DialogSpiBridge.clearHistory)
                else -> actionError()
            }
            "share_format" -> when (action) {
                "read" -> ack.readArm(DialogSpiBridge.shareFormat)
                "open" -> ack.actArg("open", arg, DialogSpiBridge.openShareFormat, "row taskId",
                    miss = { taskId ->
                        "row '$taskId' cannot host the share-format picker (unknown task id in " +
                            "History's recent window, or the advanced_share_formats setting is " +
                            "off; set it first: op=set key=advanced_share_formats value=true)" })
                "pick" -> {
                    val format = arg
                        ?: throw IllegalArgumentException(
                            "share_format pick needs the format token (entry=pick:<format>); valid formats: " + SHARE_FORMAT_TOKENS)
                    if (format !in SHARE_FORMATS) {
                        throw IllegalArgumentException(
                            "unknown share format '$format'; valid formats: " + SHARE_FORMAT_TOKENS)
                    }
                    val pick = DialogSpiBridge.pickShareFormat
                        ?: throw IllegalArgumentException(
                            "no share-format picker composed (open it first: entry=open:<row taskId>); " +
                                "the picker registers its pick dispatch while the dialog is on screen")
                    if (!pick(format)) throw IllegalArgumentException(
                        "the composed picker refused the pick")
                    ack.put("action", "pick").put("format", format)
                }
                "cancel" -> ack.act("cancel", DialogSpiBridge.cancelShareFormat, DialogSpiBridge.shareFormat)
                else -> actionError()
            }
            else -> when (action) { // voices
                "read" -> ack.readArm(DialogSpiBridge.voices)
                "open" -> ack.actArg("open", arg, DialogSpiBridge.openVoices, "row taskId",
                    miss = { taskId ->
                        "row '$taskId' cannot host the voices picker (unknown task id in " +
                            "History's recent window, or the row's cues carry no speaker labels)" })
                "pick" -> {
                    val count = arg?.toIntOrNull()
                        ?: throw IllegalArgumentException("voices pick needs a count 1..6 (entry=pick:<count>); got '$arg'")
                    if (count !in 1..6) {
                        throw IllegalArgumentException("voices pick count must be 1..6; got $count")
                    }
                    val pick = DialogSpiBridge.pickVoices
                        ?: throw IllegalArgumentException(
                            "no voices picker composed (open it first: entry=open:<row taskId>); " +
                                "the picker registers its pick dispatch while the dialog is on screen")
                    if (!pick(count)) throw IllegalArgumentException(
                        "the composed picker refused the pick")
                    ack.put("action", "pick").put("count", count)
                }
                "cancel" -> ack.act("cancel", DialogSpiBridge.cancelVoices, DialogSpiBridge.voices)
                else -> actionError()
            }
        }.toString()
    }

    /** The share-format picker's validated tokens (the static options; the
     *  dynamic filename arms stay out: their labels depend on per-row
     *  previews the composition owns). */
    private val SHARE_FORMATS = listOf("TXT", "TXT_TIMED", "SRT", "SRT_WORD", "VTT", "original_audio")
    private val SHARE_FORMAT_TOKENS = SHARE_FORMATS.joinToString("|")

    /** Runs a wired read handle; null handle means the caller answers the
     *  not-wired error (never a silent hollow read). */
    private fun wiredState(read: (() -> JSONObject?)?): JSONObject? {
        if (read == null) return null
        return read.invoke() ?: JSONObject().put("open", false)
    }

    /** The read arm, the one wording for all seven targets. */
    private fun JSONObject.readArm(read: (() -> JSONObject?)?): JSONObject =
        put("state", wiredState(read) ?: notWiredKnownTarget())

    /** The ONE not-wired wording for the tab-owned arms (read, act, arg):
     *  the remedy named once instead of a per-call variant. */
    private fun notWiredKnownTarget(): Nothing = throw IllegalArgumentException(
        "dialog surface not wired (open the owning tab once: History for the dialog surfaces, Models for delete_confirm)")

    /** The share arm's own wording: no tab composes it, the share flow does. */
    private fun notWiredShare(): Nothing = throw IllegalArgumentException(
        "share-arm duplicate surface not wired (no share activity is alive: fire op=share_open once)")

    private fun JSONObject.act(
        name: String, act: (() -> Boolean)?, read: (() -> JSONObject?)?,
    ): JSONObject {
        if (act == null) throw notWiredKnownTarget()
        // The handle says whether the arm matched anything: a miss answers
        // the error envelope (the TASK-1308 hollow-ok class gains no member).
        if (!act()) throw IllegalArgumentException(
            "nothing to act on (the expected dialog state is absent)")
        put("action", name)
        // A failing readback throws through to the error envelope, like
        // every other arm; never a silent missing-state ok.
        read?.let { put("state", it()) }
        return this
    }

    private fun JSONObject.actArg(
        name: String, arg: String?, act: ((String) -> Boolean)?, argName: String,
        notWired: (() -> Nothing)? = null,
        miss: ((arg: String) -> String)? = null,
    ): JSONObject {
        // Argument validation BEFORE the wiring check: a malformed request
        // is malformed whatever the surface state, and the error must name
        // the argument, not the tab.
        if (arg.isNullOrBlank()) {
            throw IllegalArgumentException("$name needs $argName (entry=$name:<$argName>)")
        }
        if (act == null) throw (notWired?.invoke() ?: notWiredKnownTarget())
        // TASK-1315 review: a miss whose real cause is the surface's own
        // gate (not the argument) names that cause; the default wording
        // stays for the arms whose only miss is an unmatched id.
        if (!act(arg)) throw IllegalArgumentException(
            miss?.invoke(arg) ?: "nothing to act on (no matching entry for '$arg')")
        put("action", name).put(argName, arg)
        return this
    }

    /** Dispatches a staged file through the History browse intake (the
     *  browse FAB's own path), the honest opener for the two intake-gated
     *  dialogs; the dialogs appear when the gates fire, as on a pick. */
    private fun ackDispatchIntake(path: String?, ack: JSONObject): JSONObject {
        val intake = DialogSpiBridge.browseIntake ?: notWiredKnownTarget()
        if (path.isNullOrBlank()) {
            throw IllegalArgumentException("intake needs a staged absolute path (entry=intake:<path>)")
        }
        val context = appContext
            ?: throw IllegalArgumentException("no app context (the debug receiver passes it; the JVM fakes answer this arm)")
        intake(context, path)
        return ack.put("action", "intake").put("dispatched", true).put("path", path)
    }

    /**
     * TASK-1315: the welcome tour's step. No value reads (armed, step,
     * finished); `next` advances exactly like the overlay tap, and the
     * last step's next finishes; `skip` exits. Finishing writes the SAME
     * preference the Done/Skip tap writes. DELTA, named: the production
     * first-completion also seeds model_filter_language (SettingsViewModel.
     * setOnboardingCompleted's guard); an SPI finish writes the onboarding
     * key only, so a NEVER-completed install finished over the SPI skips
     * that seed. A trial re-armed with set key=onboarding value=false is
     * never that scene (the install completed once by definition), and
     * retranscribe's named-delta convention covers the rest.
     */
    private suspend fun tourOp(value: String?): String {
        val ack = JSONObject().put("op", OP_TOUR)
        val step = TourStepState.step.value
        when (value) {
            null -> {
                ack.put("armed", step != null)
                ack.put("finished", step == null)
                step?.let { ack.put("step", it.key.removePrefix("tour_")) }
            }
            "next", "skip" -> {
                if (step == null) {
                    throw IllegalArgumentException(
                        "no tour step armed (re-arm: set key=onboarding value=false, relaunch the app); " +
                            "valid values (value=): next|skip")
                }
                val next = step.nextOrNull()
                if (value == "skip" || next == null) {
                    TourStepState.step.value = null
                    preferences.saveOnboardingCompleted(true)
                    ack.put("finished", true)
                } else {
                    TourStepState.step.value = next
                    ack.put("action", value).put("step", next.key.removePrefix("tour_"))
                }
            }
            else -> throw IllegalArgumentException(
                "unknown tour value '$value'; valid values (value=): next|skip (absent value = read)")
        }
        return ack.toString()
    }


    private fun toastRead(): String {
        val text = com.antivocale.app.util.ToastCompat.lastShownMessage()?.toString()
            ?: throw IllegalArgumentException(
                "no toast recorded in this process yet (debug builds record every " +
                    "toast; a process restart clears the recording)")
        return JSONObject()
            .put("op", OP_TOAST_READ)
            .put("message", text.take(TOAST_READ_CAP))
            .put("messageTruncated", text.length > TOAST_READ_CAP)
            .put("note",
                "app-rendered toast text (never transcription), capped at $TOAST_READ_CAP " +
                    "chars; process RAM only, a restart clears it")
            .toString()
    }

    /**
     * op=share_uri_shape, no extras: the last shared item's URI shape
     * (TASK-1316 slice 1), the instrument for the missing original date: a
     * WhatsApp share yields no originTimestampMs and what its URI offers
     * was never observed on a device, so the probe records the provider's
     * SHAPE (column names with null-ness and cursor type; date columns'
     * numeric values; the display name's length, extension and embedded
     * date), never the name, audio, transcript or sender. Process RAM,
     * written in debug builds only; a restart clears it. The
     * nothing-recorded state answers the ERROR envelope (the toast_read
     * convention: a script verifying a share arrived must see a missing
     * record loudly).
     */
    private fun shareUriShape(): String {
        val record = ShareUriShapeProbe.lastRecorded()
            ?: throw IllegalArgumentException(
                "no share recorded in this process yet (debug builds record every " +
                    "share's URI shape; a process restart clears the recording)")
        return JSONObject()
            .put("op", OP_SHARE_URI_SHAPE)
            .put("record", JSONObject(record))
            .put("note",
                "URI shape only: column names, null-ness and type, date-column " +
                    "values, display-name length/extension/date; never the name, " +
                    "audio or transcript; process RAM only, a restart clears it")
            .toString()
    }

    /**
     * op=embed_file, value=<absolute path of a 16 kHz mono 16-bit PCM wav>:
     * the runtime-divergence instrument (2026-12-01 investigation). Reads
     * the WAV samples directly (no MediaCodec: a 16k-mono PCM wav is exact),
     * runs the app's titanet extractor on them, and returns the raw
     * embedding vector as JSON numbers so the desktop twin can compute the
     * same vector through the Python wheel and read the cosine against
     * Fable's bands (<1e-3 noise, 1e-3..1e-2 quantized-kernel difference,
     * >1e-2 different input). Numbers only, no transcription, no write.
     */
    private fun embedFile(path: String?): String {
        val context = appContext
            ?: throw IllegalArgumentException("embed dispatch needs the app context")
        if (path.isNullOrBlank()) {
            throw IllegalArgumentException("missing 'value' extra (the absolute wav path)")
        }
        val file = java.io.File(path)
        if (!file.isFile) throw IllegalArgumentException("not a file: $path")
        val bytes = file.readBytes()
        // 16 kHz mono 16-bit PCM. The chunk walk lives in WavUtils (one WAV
        // parser in the codebase, TASK-370-hardened); this op reads the fmt
        // shape and the payload through it, then Int16 -> Float32.
        val format = com.antivocale.app.util.WavUtils.formatOf(bytes)
            ?: throw IllegalArgumentException("not a RIFF/WAVE file: $path")
        val sampleRate = format.sampleRate
        if (sampleRate != 16_000 || format.channels != 1 || format.bitsPerSample != 16) {
            throw IllegalArgumentException(
                "need a 16 kHz mono 16-bit PCM wav " +
                    "(rate=$sampleRate ch=${format.channels} bits=${format.bitsPerSample})")
        }
        val payload = com.antivocale.app.util.WavUtils.stripWavHeader(bytes)
        val n = payload.size / 2
        val samples = FloatArray(n)
        for (i in 0 until n) {
            val lo = payload[2 * i].toInt() and 0xFF
            val hi = payload[2 * i + 1].toByte().toInt()
            samples[i] = ((hi shl 8) or lo) / 32768.0f
        }
        val extractor = com.antivocale.app.transcription.diarization.SpeakerEmbeddings.create(
            com.antivocale.app.transcription.diarization.DiarizationModels.embeddingFile(context), 4)
            .getOrElse { throw IllegalArgumentException("extractor load failed: ${it.message}") }
        // The titanet session is a ~40MB native allocation; production
        // releases it in finally (WindowedDiarizer), and a series of probes
        // in one process must not leak one extractor per call.
        val embedding = try {
            extractor.compute(samples, sampleRate)
        } finally {
            extractor.release()
        }
        return JSONObject()
            .put("op", OP_EMBED_FILE)
            .put("samples", n)
            .put("dim", embedding.size)
            .put("vector", org.json.JSONArray(embedding.map { it.toDouble() }))
            .toString()
    }

    /**
     * op=decode_probe2, value=&lt;file path&gt;, entry=&lt;offset samples&gt;:
     * the ASYNC long-file decode probe (the 3h-truncation instrument).
     * The sync decode_probe holds the broadcast window and an am_kill at
     * ~300s would eat a multi-hour decode; this arm dispatches the same
     * decode on the async scope and answers immediately. Poll
     * decode_probe2_state: on completion it carries deliveredSamples,
     * expectedSamples (the header total) and the earlyEos verdict
     * (delivered + tolerance &lt; expected). Everything also lands on the
     * TestSpi logcat channel.
     */
    private fun decodeProbeAsync(filePath: String?, offsetRaw: String?): String {
        val context = appContext
            ?: throw IllegalArgumentException("probe dispatch needs the app context")
        val scope = asyncImportScope
            ?: throw IllegalArgumentException("probe dispatch needs the async scope (debug receiver passes it)")
        if (filePath.isNullOrBlank()) {
            throw IllegalArgumentException("missing 'value' extra (the audio file path)")
        }
        val offset = offsetRaw?.toLongOrNull()
            ?: throw IllegalArgumentException("missing 'entry' extra (the offset in 16 kHz output samples)")
        if (decodeProbeState.get().contains("\"running\":true")) {
            throw IllegalArgumentException("a decode probe is already running")
        }
        val started = ack(OP_DECODE_PROBE2) {
            put("dispatched", true); put("file", filePath); put("offsetSamples", offset)
        }
        decodeProbeState.set("""{"op":"decode_probe2_state","running":true,"everRan":true,"file":"$filePath","offsetSamples":$offset}""")
        scope.launch {
            var delivered = 0L
            var expected: Long? = null
            var failure: String? = null
            // 2026-12-01 runtime investigation: an incremental SHA-256 over
            // the delivered float32 PCM, so the async probe can cross-check
            // the device decode against a desktop decode of the same file
            // (the sync op reports it but dies in the broadcast window on
            // long files).
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            try {
                com.antivocale.app.audio.AudioPreprocessor()
                    .prepareAudioStream(filePath, startOffsetSamples = offset)
                    .collect { event ->
                        when (event) {
                            is com.antivocale.app.audio.AudioPreprocessor.StreamEvent.Header ->
                                expected = (event.header.totalDurationSeconds * 16000).toLong()
                            is com.antivocale.app.audio.AudioPreprocessor.StreamEvent.Chunk -> {
                                delivered += event.chunk.samples.size
                                digestFloat32(digest, event.chunk.samples)
                            }
                        }
                    }
            } catch (e: Exception) {
                failure = "${e.javaClass.simpleName}: ${e.message}"
            }
            // The delivered count is POST-SKIP (the discard happens inside
            // prepareAudioStream), so the honest expectation is the header
            // total MINUS the offset; comparing against the full total made
            // earlyEos fire on every offset probe (the live RMX3853 run:
            // delivered 143,582,936 vs expected-kept 143,582,914, a FULL
            // delivery that the old formula misread as truncation).
            val exp = expected?.let { it - offset }
            val earlyEos = exp != null && exp - delivered > 60L * 16000
            val body = buildString {
                append("""{"op":"decode_probe2_state","running":false,"everRan":true,"file":"$filePath","""")
                append(""""offsetSamples":$offset,"deliveredSamples":$delivered,""")
                append(""""expectedSamples":${exp ?: "null"},"earlyEos":$earlyEos,""")
                append(""""pcmSha256":"${digest.digest().joinToString("") { "%02x".format(it) }}"""")
                if (failure != null) append(""","error":"${failure.replace('"', '\'')}"""")
                append("}")
            }
            decodeProbeState.set(body)
            asyncImportOutcome(body)
        }
        return started
    }

    private fun decodeProbeStateOp(): String = decodeProbeState.get()

        /**
         * Feeds [digest] the samples serialized as little-endian float32, the
         * EXACT byte layout the desktop twin digests (one recipe in this file:
         * decodeProbe's streaming arm, decode_probe2's incremental arm, and
         * [sha16k] all route through here, so the cross-check cannot drift).
         */
        private fun digestFloat32(digest: java.security.MessageDigest, samples: FloatArray) {
            val buffer = java.nio.ByteBuffer.allocate(samples.size * 4)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
            samples.forEach { buffer.putFloat(it) }
            digest.update(buffer.array())
        }

    private suspend fun decodeProbe(filePath: String?, offsetRaw: String?): String {
        if (filePath.isNullOrBlank()) {
            throw IllegalArgumentException("missing 'value' extra (the audio file path)")
        }
        val offset = offsetRaw?.toLongOrNull()
            ?: throw IllegalArgumentException("missing 'entry' extra (the offset in 16 kHz output samples)")
        val pre = com.antivocale.app.audio.AudioPreprocessor()

        suspend fun runDecode(startOffset: Long): Triple<String, Long, FloatArray> {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            var samples = 0L
            val kept = ArrayList<FloatArray>()
            pre.prepareAudioStream(filePath, startOffsetSamples = startOffset).collect { event ->
                when (event) {
                    is com.antivocale.app.audio.AudioPreprocessor.StreamEvent.Chunk -> {
                        digestFloat32(digest, event.chunk.samples)
                        samples += event.chunk.samples.size
                        kept += event.chunk.samples
                    }
                    is com.antivocale.app.audio.AudioPreprocessor.StreamEvent.Header ->
                        check(event.header.startOffsetSamples == startOffset) {
                            "header offset ${event.header.startOffsetSamples} != requested $startOffset"
                        }
                }
            }
            val flat = FloatArray(samples.toInt())
            var cursor = 0
            kept.forEach { chunk ->
                chunk.forEachIndexed { i, v -> flat[cursor + i] = v }
                cursor += chunk.size
            }
            return Triple(digest.digest().joinToString("") { "%02x".format(it) }, samples, flat)
        }

        fun sha16k(samples: FloatArray): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            digestFloat32(digest, samples)
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        val full = runDecode(0L)
        val probe = try {
            Result.success(runDecode(offset))
        } catch (e: com.antivocale.app.audio.AudioPreprocessor.PreprocessingError.ConversionFailed) {
            Result.failure(e)
        }
        val base = org.json.JSONObject()
            .put("op", OP_DECODE_PROBE)
            .put("file", filePath)
            .put("offsetSamples", offset)
            .put("fullSamples", full.second)
        if (probe.isFailure) {
            // The designed EOS refusal, live: the offset sits at or past the
            // decoded length. Proof arm, not an error path.
            return base
                .put("offsetResult", "ConversionFailed: the offset refused past the decoded length, the designed EOS arm")
                .toString()
        }
        val (sha, probeSamples, probeSamplesArray) = probe.getOrThrow()
        val slice = full.third.copyOfRange(offset.toInt(), (offset + probeSamplesArray.size).toInt())
        return base
            .put("offsetRunSamples", probeSamples)
            .put("offsetRunSha", sha)
            .put("slicedFullSha", sha16k(slice))
            .put("match", sha == sha16k(probeSamplesArray) && probeSamplesArray.contentEquals(slice))
            .toString()
    }

    /**
     * The whatsapp|whatsapp_business selector the voice-note ops share:
     * null or blank keeps the WhatsApp default, anything else must name a
     * [com.antivocale.app.data.VoiceNoteSource] (case-insensitive; the
     * error lists the valid tokens so a script self-corrects).
     */
    private fun parseVoiceNoteSource(token: String?): com.antivocale.app.data.VoiceNoteSource {
        if (token.isNullOrBlank()) return com.antivocale.app.data.VoiceNoteSource.WHATSAPP
        return com.antivocale.app.data.VoiceNoteSource.entries
            .firstOrNull { it.name.equals(token, ignoreCase = true) }
            ?: throw IllegalArgumentException(
                "unknown source '$token' (valid: " +
                    com.antivocale.app.data.VoiceNoteSource.entries.joinToString { it.name.lowercase() } + ")")
    }

    /**
     * TASK-912: reset the voice-note watermark through the production
     * reset path. A scripted catch-up trial starts from a CLEAN watermark
     * instead of backdating one: an arbitrary setter is deliberately
     * absent (the persisted format's counter-tree invariants are subtle;
     * reset is the designed way back to a known state).
     */
    private suspend fun resetWatermark(source: String?): String {
        val src = parseVoiceNoteSource(source)
        preferences.resetVoiceNoteWatermark(src)
        return JSONObject()
            .put("op", OP_VOICE_NOTE_WATERMARK_RESET)
            .put("source", src.name)
            .toString()
    }

    /**
     * TASK-912: run the voice-note pipeline on a staged note WITHOUT a
     * real WhatsApp arrival. value = the note's path relative to the
     * granted tree ("WhatsApp Voice Notes/msg-0001.opus"), entry = source.
     * Calls the auto-transcriber's enqueue with the LIVE tree URI, exactly
     * what the coordinator does on a real CLOSE_WRITE/MOVED_TO.
     */
    private suspend fun simulateVoiceNote(path: String?, source: String?): String {
        if (path.isNullOrBlank()) throw IllegalArgumentException("missing 'value' extra (the note path inside the tree)")
        val src = parseVoiceNoteSource(source)
        val transcriber = requireNotNull(voiceNoteAutoTranscriber) {
            "voice_note_simulate requires the auto transcriber; this construction is debug-only"
        }
        val treeUri = preferences.voiceNoteTreeUri(src).first()
            ?: throw IllegalArgumentException(
                "no tree grant for ${src.name}; run voice_note_grant_open once first")
        val gate = try {
            requireNotNull(backendManager).preCopyGateForSelectedBackend(
                requireNotNull(backendRegistry), preferences)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: IllegalStateException) {
            // The debug wiring is absent (unit fakes): an explicit no-gate.
            null
        }
        val outcome = transcriber.enqueue(
            path, System.currentTimeMillis(), treeUri, src, preCopyGate = gate,
            // TASK-1187: the CURRENT stored gate for that source, exactly
            // what the coordinator would pass on a live arrival.
            incomingOnly = preferences.voiceNoteIncomingOnly(src).first())
        return JSONObject()
            .put("op", OP_VOICE_NOTE_SIMULATE)
            .put("path", path)
            .put("source", src.name)
            // The outcome tells a replayed note (DEDUPED) or an unresolvable
            // path (UNRESOLVABLE) apart from a real dispatch: without it a
            // scripted trial would wait for a history row that never comes.
            .put("outcome", outcome.name)
            .toString()
    }

    /**
     * TASK-912: post a result notification for arbitrary text through the
     * production factory (build + postIfPermitted + the reserved-band id
     * allocator), so notification-layout trials run without a transcript.
     * value = text; entry = sourcePackage (optional; selects per-app prefs).
     */
    private suspend fun notifyText(text: String?, sourcePackage: String?): String {
        if (text.isNullOrBlank()) throw IllegalArgumentException("missing 'value' extra (the notification text)")
        val context = requireContext(OP_NOTIFY_TEXT)
        val prefs = com.antivocale.app.data.PerAppPreferencesManager(context)
            .prefsOrDefault(sourcePackage)
        val factory = com.antivocale.app.service.ResultNotificationFactory(context)
        val id = com.antivocale.app.service.ResultNotificationFactory.nextNotificationId()
        val spec = com.antivocale.app.service.ResultNotificationSpec(
            transcriptionText = text,
            taskId = "spi-notify",
            sourcePackage = sourcePackage,
            confidence = null,
            detectedLanguage = null,
            notificationId = id,
        )
        // TASK-1200: the synthetic "spi-notify" task id has no History row,
        // so the sheet arm would flash and finish on tap; the layout trial
        // posts the NOTIFICATION arm (notify_row exercises the live routing
        // for a real row).
        factory.postIfPermitted(id, factory.build(spec, prefs, com.antivocale.app.ui.ReadingMode.NOTIFICATION))
        return JSONObject().put("op", OP_NOTIFY_TEXT).put("id", id).toString()
    }

    /**
     * TASK-912: op=notify_row, value=&lt;row id&gt;: re-post the RESULT
     * notification for a REAL History row through the production factory
     * (build + postIfPermitted + the reserved-band id allocator), the same
     * posting path notify_text rides but with the row's own transcript
     * instead of a synthetic text. The body derives through the TASK-598
     * pair over the TASK-1122 parts seam exactly as the History preview
     * does (annotatedOrStored(fullTextOf, fullCuesOf)), and the row's
     * status facts (partial, failed chunks, detected language, save
     * outcome) ride along; the signature resolves through
     * [com.antivocale.app.util.TranscriptSignature.effectiveSpec] like
     * postResult. Run-context facts the row does not carry (confidence,
     * refinement, repetition) stay at their defaults. The voice-note
     * sender-title arm is deliberately not derived: the row cannot say the
     * notification came from an auto-detected note, and guessing it would
     * render a title class the run never had. Layout trials re-post under a
     * FRESH reserved-band id (the reserved-range contract keeps the re-post
     * from displacing another surface's notification). TASK-1159: only
     * SUCCESS rows re-post; a queued, running, paused or failed row answers
     * the error envelope instead (a result notification for a run that
     * never completed would lie about the run).
     */
    private suspend fun notifyRow(id: String?): String {
        if (id.isNullOrBlank()) throw IllegalArgumentException("missing 'value' extra (the row id)")
        val context = requireContext(OP_NOTIFY_ROW)
        val row = dao.getById(id) ?: throw IllegalArgumentException("no row with id '$id'")
        val rowStatus = com.antivocale.app.data.local.parseLogStatus(row.status)
        if (rowStatus != com.antivocale.app.ui.viewmodel.LogEntry.Status.SUCCESS) {
            throw IllegalArgumentException(
                "row '$id' is ${rowStatus.name}, not a completed run; notify_row re-posts SUCCESS rows")
        }
        val annotated = com.antivocale.app.util.SubtitleFormatter.annotatedOrStored(
            partsStore.fullTextOf(row.taskId),
            com.antivocale.app.data.local.TimedSegmentsConverter.fromJson(
                partsStore.fullCuesOf(row.taskId)))
        val prefs = com.antivocale.app.data.PerAppPreferencesManager(context)
            .prefsOrDefault(row.sourcePackageName)
        val factory = com.antivocale.app.service.ResultNotificationFactory(context)
        val notificationId = com.antivocale.app.service.ResultNotificationFactory.nextNotificationId()
        val sig = com.antivocale.app.util.TranscriptSignature.effectiveSpec(
            preferences, context.getString(com.antivocale.app.R.string.signature_default_text))
        val spec = com.antivocale.app.service.ResultNotificationSpec(
            transcriptionText = annotated,
            signatureText = sig.text,
            signaturePosition = sig.position,
            taskId = row.taskId,
            sourcePackage = row.sourcePackageName,
            confidence = null,
            detectedLanguage = row.detectedLanguage,
            isPartial = row.isPartial,
            failedChunkCount = row.failedChunkCount,
            notificationId = notificationId,
            savedFolderName = row.savedFolderName,
            savedFileName = row.savedFileName,
            saveFailureReason = row.saveFailureReason,
            // TASK-1339 AC#3c: the sibling stamp is a row-carried fact like
            // isPartial; the trial must render what postResult renders.
            switchedToSibling = row.switchedToSibling,
        )
        factory.postIfPermitted(notificationId, factory.build(
            spec, prefs, com.antivocale.app.ui.ReadingMode.fromName(preferences.readingMode.first())))
        return JSONObject()
            .put("op", OP_NOTIFY_ROW)
            .put("id", notificationId)
            .put("taskId", row.taskId)
            .toString()
    }

    /**
     * TASK-1159: the receiver's op=nav arm calls this on a
     * history:&lt;task id&gt; destination BEFORE the activity start. The
     * highlight path it routes to is SILENT on a task id the History list
     * cannot render (HistoryTab's effect finds no index and does
     * nothing), so without this check a scripted nav to a typo'd id
     * would launch a silent no-op; the SPI answers the error contract
     * instead. The probe mirrors the list's own window (getAll's LIMIT
     * 500): a row older than that is as unaddressable as a typo here,
     * because the list cannot scroll to what it does not render. Null =
     * the destination may proceed; the returned string is the ack's
     * error body verbatim. Receiver-supporting logic lives here for the
     * same reason the TASK-984 async-import arm does: the JVM suite
     * drives it against the Room fakes. Rides the shared dao guard: an
     * ops object constructed without the dao (the shared unit fakes)
     * refuses the call exactly like every other history op, and on the
     * receiver path that refusal renders as the nav error envelope.
     */
    internal suspend fun navHistoryError(taskId: String): String? {
        if (!dao.existsInRecentHistoryWindow(taskId)) {
            return "no row with task id '$taskId' in History's recent window " +
                "(op=log_read's taskId field names the id; op=search replies carry ROW ids, " +
                "not task ids; the highlight path is silent on a missing row)"
        }
        return null
    }

    /**
     * TASK-1124 spike: post a minimal but production-shaped bubble
     * notification. The three API requirements the docs name are all here:
     * MessagingStyle with a Person, a published long-lived conversation
     * shortcut the metadata references, and BubbleMetadata whose expanded
     * activity is the manifest entry carrying resizeableActivity +
     * allowEmbedded. desiredHeight is the maintainer pick: 62% of the
     * screen's short edge in dp. autoExpandBubble is set although the
     * system ignores it for background posts (the docs restrict it to
     * user-action contexts): when the bubble IS honored expanded, it opens
     * at the pick's height, which is what the maintainer chose to see.
     */
    private fun bubbleSpike(text: String?): String {
        val context = requireContext(OP_BUBBLE_SPIKE)
        val message = text?.takeIf { it.isNotBlank() }
            ?: "Allora: partiamo sabato mattina verso le nove, passo io a prenderti."
        val sender = "Marco"
        val shortcutId = "spike-bubble-chat"

        val person = androidx.core.app.Person.Builder()
            .setName(sender)
            .setImportant(true)
            .build()

        // The conversation shortcut must be published BEFORE the notification
        // references it, or the metadata silently does not apply. Person +
        // long-lived + setIsConversation are what make it a CONVERSATION
        // shortcut on API 31+: without the conversation flag the ranking never
        // creates a conversation channel (dumpsys notification showed
        // mConversationId=null) and the bubble metadata stays inert: the record
        // carries flag BUBBLE but no head ever materializes (phone + emulator,
        // 2026-12-10).
        val shortcut = androidx.core.content.pm.ShortcutInfoCompat.Builder(context, shortcutId)
            .setShortLabel(sender)
            .setLongLived(true)
            .setPerson(person)
            .setIsConversation()
            .setIntent(android.content.Intent(android.content.Intent.ACTION_DEFAULT))
            .build()
        androidx.core.content.pm.ShortcutManagerCompat.pushDynamicShortcut(context, shortcut)

        // The formula's one owner is BubbleConversations (the debug spike
        // and the production factory must not drift).
        val desiredHeightDp = com.antivocale.app.service.BubbleConversations
            .bubbleDesiredHeightDp(context)

        // FLAG_MUTABLE is not optional here: the system attaches bubble
        // launch extras to this PendingIntent and rejects an immutable one
        // with "Not posted. PendingIntents attached to bubbles must be
        // mutable" (device evidence, RMX3853, 2026-12-10).
        // The activity lives in the DEBUG source set (a release APK ships
        // no spike), so it is addressed by class name, not a compile-time
        // reference: release builds never run this op (no receiver there)
        // and debug builds resolve the name through the merged manifest.
        val bubbleIntent = android.app.PendingIntent.getActivity(
            context, 0,
            android.content.Intent().setClassName(context, "com.antivocale.app.ui.BubbleSpikeActivity"),
            android.app.PendingIntent.FLAG_MUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val bubbleData = androidx.core.app.NotificationCompat.BubbleMetadata
            .Builder(
                bubbleIntent,
                androidx.core.graphics.drawable.IconCompat.createWithAdaptiveBitmap(
                    (android.graphics.Bitmap.createBitmap(96, 96, android.graphics.Bitmap.Config.ARGB_8888)).also { b ->
                        android.graphics.Canvas(b).drawColor(android.graphics.Color.rgb(0x2F, 0x6F, 0x4F))
                    }),
            )
            .setDesiredHeight(desiredHeightDp)
            .setAutoExpandBubble(true)
            .build()

        val style = androidx.core.app.NotificationCompat.MessagingStyle(person)
            .addMessage(message, System.currentTimeMillis(), person)

        val id = com.antivocale.app.service.ResultNotificationFactory.nextNotificationId()
        val notification = androidx.core.app.NotificationCompat.Builder(
            context,
            com.antivocale.app.util.AppNotificationChannel.TRANSCRIPTION_RESULT.id,
        )
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(sender)
            .setContentText(message)
            .setStyle(style)
            .setShortcutId(shortcutId)
            .addPerson(person)
            .setBubbleMetadata(bubbleData)
            .setCategory(androidx.core.app.NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .build()

        val factory = com.antivocale.app.service.ResultNotificationFactory(context)
        factory.postIfPermitted(id, notification)
        return JSONObject().put("op", OP_BUBBLE_SPIKE)
            .put("id", id)
            .put("desiredHeightDp", desiredHeightDp)
            .toString()
    }

    /**
     * TASK-1125 AC1 spike: run the SYSTEM TextClassifier's generateLinks on
     * an arbitrary text and answer the raw links as JSON, so the entity
     * quality question (spoken Italian on the RMX3853 vs the AOSP fallback)
     * is measured without any UI. API shape confirmed against the current
     * reference (2026-12-23): generateLinks(TextLinks.Request) and the
     * Request/EntityConfig surface are API 28, EntityConfig.Builder and its
     * setIncludedTypes are API 29, setReferenceTime is API 30 ONLY, so the
     * reference-time extra is applied and reported as referenceTimeApplied
     * per the running SDK; below API 29 the op answers an explicit error
     * naming the floor. Interface methods are blocking per the reference:
     * the receiver's goAsync lane already runs every op on Dispatchers.IO,
     * which satisfies the worker-thread requirement. includeTypesFromText
     * Classifier(false) pins the request to exactly the spike's entity set,
     * so a link in the answer is one of the requested types, never a
     * classifier-suggested extra. The classifier identity is the client-side
     * javaClass.name: the reference exposes no accessor for the implementing
     * service package (requests "may be handled in an OEM-provided process").
     *
     * TASK-1125 step 1 (the 2026-12-23 parking note): an optional locales
     * extra (comma separated BCP 47 tags) overrides the device locale list
     * in setDefaultLocales, so the it-IT-first re-measure needs no
     * system-language change. Signature re-confirmed on the current
     * reference (read 2026-12-30, pages last updated 2026-12-17):
     * setDefaultLocales(LocaleList) and Request.getDefaultLocales() are API
     * 28, both below the op's API 29 floor.
     */
    private fun textLinks(text: String?, entry: String?, localesExtra: String?): String {
        // Guard clauses throw (notifyText/notifyRow style): handle()'s catch
        // builds the same {"op","error"} envelope for every op, so the six
        // early exits below do not hand-roll it.
        if (text.isNullOrBlank()) {
            throw IllegalArgumentException(
                "usage: op=text_links value=<text> [entry=<reference time epoch millis>] " +
                    "[locales=<comma separated BCP 47 tags, e.g. it-IT or it-IT,en-US>]")
        }
        val referenceMillis = if (entry.isNullOrBlank()) {
            null
        } else {
            entry.toLongOrNull()
                ?: throw IllegalArgumentException(
                    "entry must be reference-time epoch millis, got '$entry'")
        }
        if (android.os.Build.VERSION.SDK_INT < 29) {
            throw IllegalStateException(
                "text_links requires API 29 (EntityConfig.Builder); this device runs ${android.os.Build.VERSION.SDK_INT}")
        }
        val context = requireContext(OP_TEXT_LINKS)
        val classifier = textClassifier
            ?: context.getSystemService(android.view.textclassifier.TextClassificationManager::class.java)
                ?.textClassifier
            ?: throw IllegalStateException("TextClassificationManager unavailable on this device")
        val maxTextLength = classifier.maxGenerateLinksTextLength
        // The classifier's own cap can be Integer.MAX_VALUE (the interface
        // default), which does not bound the REPLY: non-overlapping links
        // mean a reply is at most roughly 90 bytes + substring per input
        // char, so the input also carries a hard cap keeping the worst case
        // under setResultData's ~1MB binder limit (the TASK-506 channel
        // discipline; 8000 chars bounds the serialized reply near 730KB).
        val textCap = minOf(maxTextLength, TEXT_LINKS_INPUT_CAP)
        if (text.length > textCap) {
            throw IllegalArgumentException(
                "text is ${text.length} chars; text_links accepts at most $textCap " +
                    "(classifier cap $maxTextLength)")
        }
        // The locale hint: the locales extra overrides the device list, and
        // a null/blank extra keeps today's behavior exactly (the same
        // isNullOrBlank shape as the reference time). Validation is
        // syntactic per the platform's own BCP 47 parser, never registry
        // membership, and a bad tag answers the error envelope instead of
        // LocaleList.forLanguageTags' silent skip: the reply must never
        // misreport the hint actually sent.
        val localesFromExtra = !localesExtra.isNullOrBlank()
        val requestLocales = if (localesFromExtra) {
            parseLocalesExtra(localesExtra)
        } else {
            context.resources.configuration.locales
        }
        val builder = android.view.textclassifier.TextLinks.Request.Builder(text)
            .setDefaultLocales(requestLocales)
            .setEntityConfig(
                android.view.textclassifier.TextClassifier.EntityConfig.Builder()
                    .setIncludedTypes(LINK_ENTITY_TYPES)
                    .includeTypesFromTextClassifier(false)
                    .build(),
            )
        // One conversion feeds both the request and the reply; null when no
        // entry came (the builder arm below re-checks the API 30 floor).
        val referenceTime = referenceMillis?.let {
            java.time.Instant.ofEpochMilli(it).atZone(java.time.ZoneId.systemDefault())
        }
        if (referenceTime != null && android.os.Build.VERSION.SDK_INT >= 30) {
            builder.setReferenceTime(referenceTime)
        }
        val links = classifier.generateLinks(builder.build()).links
        val linksJson = JSONArray()
        for (link in links) {
            val entities = JSONArray()
            for (i in 0 until link.entityCount) {
                val type = link.getEntity(i)
                entities.put(
                    JSONObject().put("type", type)
                        .put("confidence", link.getConfidenceScore(type).toDouble()),
                )
            }
            linksJson.put(
                JSONObject().put("start", link.start)
                    .put("end", link.end)
                    .put("text", text.substring(link.start, link.end))
                    .put("entities", entities),
            )
        }
        // Reported from the list the request carries (never the raw input:
        // the LocaleList constructor drops duplicate tags), so "locales" is
        // exactly what was sent whichever arm produced it.
        val localeTags = JSONArray()
        for (i in 0 until requestLocales.size()) {
            localeTags.put(requestLocales.get(i).toLanguageTag())
        }
        return JSONObject().put("op", OP_TEXT_LINKS)
            .put("classifier", classifier.javaClass.name)
            .put("locales", localeTags)
            .put("localesSource", if (localesFromExtra) "extra" else "system")
            .put(
                "referenceTime",
                // Offset form, not ZonedDateTime.toString(): the bracketed
                // zone id breaks strict ISO parsers (fromisoformat and
                // OffsetDateTime.parse both choke on "[Europe/Rome]").
                if (referenceTime != null && android.os.Build.VERSION.SDK_INT >= 30) {
                    referenceTime.toOffsetDateTime().toString()
                } else {
                    JSONObject.NULL
                },
            )
            .put(
                "referenceTimeApplied",
                referenceTime != null && android.os.Build.VERSION.SDK_INT >= 30,
            )
            .put("maxTextLength", maxTextLength)
            .put("linkCount", links.size)
            .put("links", linksJson)
            .toString()
    }

    /**
     * Parse the text_links locales extra: comma separated BCP 47 tags into
     * the LocaleList the request carries. Locale.Builder().setLanguageTag
     * is the strict gate: it throws on ill-formed input, so empty elements,
     * truncated parses ("it_", "not a locale") and malformed separators are
     * refused by name, and, unlike a toLanguageTag round-trip, it does not
     * punish valid tags whose canonical form differs (in-ID canonicalizes
     * to id-ID, unicode-extension keywords reorder): such tags are accepted
     * and the reply reports the canonical tag actually sent. A locale with
     * no language (the und sentinel, in either casing) is refused too; this
     * is syntactic well-formedness, not registry membership
     * (unregistered-but-well-formed tags like a novel two-letter language
     * pass, matching what BCP 47 itself guarantees). Refusal beats
     * LocaleList.forLanguageTags, which silently drops ill-formed tags and
     * would send a shorter list than the script asked for.
     */
    private fun parseLocalesExtra(extra: String): android.os.LocaleList {
        // One parse per tag: the acceptance predicate reads the exact
        // Locale the request will carry, so validation and construction
        // cannot drift on the same input.
        fun parse(tag: String): java.util.Locale? = try {
            java.util.Locale.Builder().setLanguageTag(tag).build()
        } catch (_: java.util.IllformedLocaleException) {
            null
        }
        val parsed = extra.split(',').map { it.trim() }
            .map { it to parse(it) }
        val invalid = parsed.filterNot { (_, locale) ->
            locale != null && locale.language.isNotEmpty() && locale.language != "und"
        }
        if (invalid.isNotEmpty()) {
            throw IllegalArgumentException(
                "locales must be comma separated BCP 47 tags (e.g. it-IT or it-IT,en-US); " +
                    "invalid: ${invalid.joinToString { "'${it.first}'" }}")
        }
        return android.os.LocaleList(*parsed.map { it.second!! }.toTypedArray())
    }

    /**
     * The catalog entry/variant validation trio model_download and
     * clear_orphaned share (TASK-668's gate round: the two copies had
     * already drifted - one trimmed, one raw; raw wins, preserving
     * model_download's shipped behavior). Returns the error payload, or
     * null when the pair resolves.
     */
    private fun validateCatalogVariant(op: String, entry: String?, variant: String?): String? {
        if (entry.isNullOrBlank() || variant.isNullOrBlank()) {
            return JSONObject().put("op", op)
                .put("error", "usage: op=$op entry=<catalog id> value=<variant name>").toString()
        }
        val catalogEntry = com.antivocale.app.data.catalog.BundledCatalog.byId(entry)
            ?: return JSONObject().put("op", op)
                .put("error", "unknown catalog entry '$entry'").toString()
        if (catalogEntry.variant(variant) == null) {
            return JSONObject().put("op", op)
                .put("error", "entry '$entry' has no variant '$variant'").toString()
        }
        return null
    }

    /**
     * TASK-365: dispatches a catalog model download through the SAME
     * ExtractionService intent the UI confirm dialog builds (modelKey +
     * variant), so download trials are one broadcast instead of scroll-tap-
     * confirm. The service's own progress flows through its notification and
     * the Models-tab state as usual. Requires the app context (the shared
     * unit fakes answer the standard null-context error).
     */
    private fun modelDownload(entry: String?, variant: String?): String {
        val context = requireContext(OP_MODEL_DOWNLOAD)
        validateCatalogVariant(OP_MODEL_DOWNLOAD, entry, variant)?.let { return it }
        val entryId = entry ?: error("validated")
        val variantName = variant ?: error("validated")
        // TASK-1222: the scripted twin of the UI's closed download lane; a
        // deprecated variant (an anonymous-401 gated repo, the gemma-3n
        // shape before the 1.20.0 removal, TASK-1223) refuses here, before
        // any dispatch. clear_orphaned deliberately keeps working: it is
        // the scripted form of the Clear affordance.
        val resolved = com.antivocale.app.data.catalog.BundledCatalog.byId(entryId)?.variant(variantName)
        if (resolved?.deprecated == true) {
            return JSONObject().put("op", OP_MODEL_DOWNLOAD)
                .put("error", "variant '$variantName' is deprecated; downloads are closed").toString()
        }
        // TASK-1359 (AC#2): a fresh-download dispatch over a running
        // revision update answers the refusal envelope instead of
        // dispatched (the service's own refusal is the authoritative
        // guard for the pre-check/dispatch race; this is the caller-side
        // visibility). The lane read is the SAME map the service claims,
        // not a second registry.
        if (com.antivocale.app.service.ExtractionService.isRevisionUpdateInFlight(entryId, variantName)) {
            return JSONObject().put("op", OP_MODEL_DOWNLOAD)
                .put("error", "a revision update of $entryId/$variantName is in flight; " +
                    "retry after it finishes or is cancelled")
                .toString()
        }
        // API 31+ rejects a foreground-service start from a backgrounded app
        // with a typed exception; the deliberate arm names the remedy instead
        // of leaking the platform message (the op=nav dest=models step is the
        // documented foregrounding move).
        return try {
            androidx.core.content.ContextCompat.startForegroundService(
                context,
                com.antivocale.app.service.ExtractionService.downloadIntent(context, entryId, variantName))
            JSONObject().put("op", OP_MODEL_DOWNLOAD)
                .put("dispatched", "$entryId/$variantName")
                .put("note", "progress rides the service notification and the Models-tab state")
                .toString()
        } catch (e: Exception) {
            JSONObject().put("op", OP_MODEL_DOWNLOAD)
                .put("error", "foreground-service start rejected; open the app first (op=nav dest=models)")
                .toString()
        }
    }

    /**
     * TASK-870's lesson: the Orphaned/Clear path scriptable. Deletes the
     * variant's directory directly (the same filesystem effect as the UI's
     * clearOrphanedFiles; the Models tab re-derives its state on the next
     * sweep), refusing while a transfer of the variant is in flight
     * (TASK-1355: the service's own job map, the UI guard's ONE owner).
     * deleted=true is the dir-gone POSTCONDITION (also true when
     * the dir did not exist; false is near-unreachable: only a missing
     * dir-name mapping or a throwing delete). usage:
     * op=clear_orphaned entry=<catalog id> value=<variant>.
     */
    private fun clearOrphaned(entry: String?, variant: String?): String {
        val context = requireContext(OP_CLEAR_ORPHANED)
        validateCatalogVariant(OP_CLEAR_ORPHANED, entry, variant)?.let { return it }
        val entryId = entry ?: error("validated")
        val variantName = variant ?: error("validated")
        // TASK-1355 (AC#3): the scripted Clear refuses while a transfer of
        // the variant is running, reading the ONE owner TASK-1352 named
        // (the service's own job map: both lanes, process lifetime, no
        // ViewModel needed). The downloader's twin consumption already
        // defers to a live runner, but the LIVE dir of an in-flight update
        // was deletable here (the 2026-12-29 device finding's scripted
        // form): without this refusal the op deletes the install the
        // update is swapping onto.
        if (com.antivocale.app.service.ExtractionService.isTransferInFlight(entryId, variantName)) {
            return JSONObject().put("op", OP_CLEAR_ORPHANED)
                .put("error", "a download or update of $entryId/$variantName is in flight; " +
                    "retry after it finishes or is cancelled")
                .toString()
        }
        val removed = com.antivocale.app.transcription.SherpaModelDownloader.of(entryId)
            .deleteModel(context, variantName)
        return JSONObject().put("op", OP_CLEAR_ORPHANED)
            .put("deleted", removed)
            .put("variant", "$entryId/$variantName")
            .toString()
    }

    /**
     * TASK-931: exports a present variant's offline bundle to a scriptable
     * path (the app's external-files dir, pullable over adb without run-as)
     * through the SAME shared core the UI export uses (ModelBundleTransfer),
     * so a scripted bundle is byte-identical to a user-exported one. usage:
     * op=bundle_export entry=<catalog id> value=<variant name>. The reply
     * carries the absolute path and the byte size.
     */
    private fun bundleExport(entry: String?, variant: String?): String {
        val context = requireContext(OP_BUNDLE_EXPORT)
        validateCatalogVariant(OP_BUNDLE_EXPORT, entry, variant)?.let { return it }
        val entryId = entry ?: error("validated")
        val variantName = variant ?: error("validated")
        val downloader = com.antivocale.app.transcription.SherpaModelDownloader.of(entryId)
        val dir = downloader.getModelPath(context, variantName)
            ?: return JSONObject().put("op", OP_BUNDLE_EXPORT)
                .put("error", "variant '$entryId/$variantName' is not present (a validator-complete dir)")
                .toString()
        val catalogEntry = com.antivocale.app.data.catalog.BundledCatalog.byId(entryId) ?: error("validated")
        val uiVariant = com.antivocale.app.transcription.CatalogVariantUi.forEntry(entryId)
            .firstOrNull { it.variantName == variantName }
        // uiVariant is the existence guard the validator already proved;
        // the resolver re-derives the variant itself. TASK-1225: the
        // metadata title rides the shared standalone resolver, the SAME
        // form the production export writes (the SPI-mirrors-UI convention).
        val displayName = if (uiVariant != null) {
            context.standaloneVariantTitle(entryId, variantName)
        } else variantName
        val out = File(context.getExternalFilesDir(null), "bundle-$entryId-$variantName.zip")
        java.io.FileOutputStream(out).use { stream ->
            com.antivocale.app.data.ModelBundleTransfer.export(
                File(dir), catalogEntry, variantName,
                displayName = displayName,
                variantDirName = uiVariant?.dirName,
                appVersion = context.packageManager
                    .getPackageInfo(context.packageName, 0).versionName ?: "spi",
                out = stream)
        }
        return JSONObject().put("op", OP_BUNDLE_EXPORT)
            .put("entry", entryId).put("variant", variantName)
            .put("path", out.absolutePath)
            .put("bytes", out.length())
            .toString()
    }

    /**
     * TASK-931: imports a bundle from a file path (absolute, or a name
     * resolved under the app's external-files dir where bundle_export
     * writes) through the SAME shared core the UI import uses. The reply
     * names the arm that ran: outcome=restored (built-in dir, no record)
     * or outcome=imported (external record). The download-active guard is
     * a no-op here: a scripted trial controls both the download and the
     * import, so the caller sequences them.
     */
    private suspend fun bundleImport(value: String?): String {
        val context = requireContext(OP_BUNDLE_IMPORT)
        if (value.isNullOrBlank()) {
            return JSONObject().put("op", OP_BUNDLE_IMPORT)
                .put("error", "usage: op=bundle_import value=<absolute path or external-files name>")
                .toString()
        }
        val file = File(value).takeIf { it.isAbsolute }
            ?: File(context.getExternalFilesDir(null), value)
        if (!file.isFile) {
            return JSONObject().put("op", OP_BUNDLE_IMPORT)
                .put("error", "no bundle at '${file.absolutePath}'")
                .toString()
        }
        val outcome = com.antivocale.app.data.ModelBundleTransfer.importBundle(
            context, file.inputStream().buffered(), importer,
            claimRestoreVariant = { _, _ -> AutoCloseable { } },
            noFamilyError = "bundle model has no external import slot and matches no catalog variant",
        )
        return when (outcome) {
            is com.antivocale.app.data.ModelBundleTransfer.Outcome.Restored ->
                JSONObject().put("op", OP_BUNDLE_IMPORT)
                    .put("outcome", "restored").put("displayName", outcome.displayName)
                    .toString()
            is com.antivocale.app.data.ModelBundleTransfer.Outcome.Imported ->
                JSONObject().put("op", OP_BUNDLE_IMPORT)
                    .put("outcome", "imported").put("backendId", outcome.record.backendId)
                    .put("displayName", outcome.record.displayName)
                    .toString()
        }
    }

    /**
     * TASK-931: the read-side presence the Models card derives (the
     * downloader's validator-complete predicate), so a trial asserts the
     * restore landed without run-as ls. usage:
     * op=model_present entry=<catalog id> value=<variant name>.
     */
    private fun modelPresent(entry: String?, variant: String?): String {
        val context = requireContext(OP_MODEL_PRESENT)
        validateCatalogVariant(OP_MODEL_PRESENT, entry, variant)?.let { return it }
        val entryId = entry ?: error("validated")
        val variantName = variant ?: error("validated")
        val downloader = com.antivocale.app.transcription.SherpaModelDownloader.of(entryId)
        return JSONObject().put("op", OP_MODEL_PRESENT)
            .put("entry", entryId).put("variant", variantName)
            .put("present", downloader.isModelDownloaded(context, variantName))
            .put("dir", downloader.getModelPath(context, variantName) ?: JSONObject.NULL)
            .toString()
    }

    /**
     * The shared filename gate of the backup ops (TASK-1173): one path
     * segment resolved inside the app's OWN filesDir, never a traversal
     * (a "../x" or "sub/x" name would write or read outside the lane the
     * op documents). Rejects before any file is touched; the error names
     * the constraint so a script self-corrects.
     */
    private fun backupArchiveFile(op: String, value: String?): File {
        val context = requireContext(op)
        if (value.isNullOrBlank()) {
            throw IllegalArgumentException(
                "missing 'value' extra (the archive filename, one path segment)")
        }
        if (value == "." || value == ".." || value.contains('/') || value.contains('\\')) {
            throw IllegalArgumentException(
                "'$value' is not a single path segment (the op reads and writes " +
                    "only inside the app's files dir)")
        }
        return File(context.filesDir, value)
    }

    /**
     * TASK-1173: drives the Settings 'Backup and transfer' history archive
     * EXPORT through the SAME production path SettingsViewModel.exportBackup
     * runs (portable settings + BackupArchiveCodec.writeSettingsEntries +
     * BackupHistoryCodec.writeHistoryEntry over the TranscriptTextStore
     * parts seam), writing to a caller-selected file in the app's own
     * filesDir instead of the SAF document picker (the picker is the one
     * gesture this lane genuinely needs, which is what made it
     * unscriptable; the TASK-1035 probe could only verify the read paths by
     * equivalence). value = the archive filename (one path segment); the
     * reply carries the absolute path so a `run-as cat` pulls the archive
     * (filesDir is not adb-pullable directly). An EXISTING target name is
     * refused (the op never truncates a file it did not write; remove it
     * with run-as rm first), and a failed export deletes its partial file
     * so the lane never holds a truncated archive a later import would
     * trust. The reply also reports the counts the flow touches: the
     * settings keys carried, the history rows written (counted at the
     * page seam), and bytes on disk. The codec reports no spill counts of
     * its own, so none are fabricated. outcome names the string resource
     * the Settings flow reports (backup_export_done /
     * backup_export_failed), resolved from R.string so the reply cannot
     * drift from the real outcome, with the failure reason verbatim
     * beside it. TASK-1175: with the receiver's async scope set (every
     * real device) this op is FIRE-AND-ACK exactly like op=import: the
     * validation arms above answer synchronously, the export dispatches
     * on the scope (a marathon-class history, the TASK-1122 repetition
     * rows, can outrun the ~300s receiver window the asyncImportScope
     * KDoc documents, the TASK-984 am_kill class), and the SAME reply
     * JSON lands later as the outcome line on the SPI channel plus
     * op=backup_state. Null-under-fakes: requires the app context and
     * the transcript text store, exactly like the bundle lane's ops.
     */
    private suspend fun backupExport(value: String?): String {
        val op = OP_BACKUP_EXPORT
        val out = backupArchiveFile(op, value)
        // The store guard fires BEFORE the try so a null-under-fakes
        // construction answers handle()'s plain error envelope, not this
        // op's outcome envelope (the pre-extraction timing).
        val store = partsStore
        // The lane never truncates a file it did not write: an existing
        // target is refused so a script cannot clobber a files-dir file
        // that happens to share the name (a re-export runs after a
        // run-as rm; the docs row says so).
        if (out.exists()) {
            throw IllegalArgumentException(
                "'${out.name}' already exists in the files dir; remove it first " +
                    "(adb shell run-as com.antivocale.app.debug rm files/${out.name})")
        }
        // Code-review F1: the archive is BUILT at a sibling .tmp and
        // renamed only on success, so the lane filename only ever exists
        // as a complete archive. Process death (the am_kill class the
        // KDoc names) bypasses the catch: the worst it leaves is a .tmp
        // in this op's own namespace, which the next run clears.
        val tmp = File(out.parentFile, out.name + ".tmp")
        if (tmp.exists()) tmp.delete()
        return dispatchBackupAsync(op, out.name) {
            try {
                // TASK-1174: the SAME shared core SettingsViewModel.exportBackup
                // rides; this op owns only the files-dir lane and the JSON
                // envelope.
                val counts = SettingsBackupTransfer.export(
                    java.io.FileOutputStream(tmp), preferences, store)
                if (!tmp.renameTo(out)) {
                    throw java.io.IOException("rename ${tmp.name} to ${out.name} failed")
                }
                JSONObject()
                    .put("op", op)
                    .put("path", out.absolutePath)
                    .put("bytes", out.length())
                    .put("settingsKeys", counts.settingsKeys)
                    .put("rows", counts.historyRows)
                    .put("outcome", outcomeName(op, com.antivocale.app.R.string.backup_export_done))
            } catch (e: CancellationException) {
                tmp.delete()
                throw e
            } catch (e: Exception) {
                // A failed export leaves no archive behind: a partial zip in
                // the same lane backup_import reads from would half-apply or
                // count its missing tail as malformed drops on a later import.
                tmp.delete()
                JSONObject()
                    .put("op", op)
                    .put("outcome", outcomeName(op, com.antivocale.app.R.string.backup_export_failed))
                    .put("error", e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /**
     * TASK-1173: drives the Settings history archive IMPORT through the
     * SAME production path SettingsViewModel.importBackup runs (since
     * TASK-1174 both ride the [SettingsBackupTransfer] shared core, whose
     * KDoc owns the semantics: settings-first two-pass import, the
     * run-scoped taskId dedup, the three outcome arms, and the
     * cancellation discipline). This op owns only the files-dir lane and
     * the JSON envelope: value = the archive filename in the same
     * filesDir backup_export writes, the reply resolves the outcome as
     * the string resource the Settings flow reports and carries the
     * flow's counters, and the arms the Settings flow cannot reach
     * (missing filename, a non-segment name, a missing file) answer the
     * error envelope. TASK-1175: fire-and-ack on the async scope like
     * backupExport (a huge archive's import shares the broadcast-window
     * risk); poll op=backup_state. Null-under-fakes story as
     * backupExport.
     */
    private suspend fun backupImport(value: String?): String {
        val op = OP_BACKUP_IMPORT
        val file = backupArchiveFile(op, value)
        // The store guard fires BEFORE the try so a null-under-fakes
        // construction answers handle()'s plain error envelope, not this
        // op's outcome envelope (the pre-extraction timing).
        val store = partsStore
        if (!file.isFile) {
            return JSONObject()
                .put("op", op)
                .put("error", "no archive at '${file.absolutePath}'")
                .toString()
        }
        return dispatchBackupAsync(op, file.name) {
            try {
                when (val outcome = SettingsBackupTransfer.import(
                    { file.inputStream() }, preferences, store)) {
                    ImportOutcome.UnreadableArchive ->
                        JSONObject()
                            .put("op", op)
                            .put("outcome", outcomeName(op, com.antivocale.app.R.string.backup_import_failed))
                            .put(
                                "error",
                                "unreadable archive (not a zip, no manifest, or a newer format version)")
                    is ImportOutcome.HistoryFailed ->
                        JSONObject()
                            .put("op", op)
                            .put("outcome", outcomeName(op, com.antivocale.app.R.string.backup_import_history_failed))
                            .put("error", outcome.cause.message ?: outcome.cause.javaClass.simpleName)
                            .put("note", "settings applied; the retry is idempotent")
                    is ImportOutcome.Success ->
                        JSONObject()
                            .put("op", op)
                            .put("outcome", outcomeName(op, com.antivocale.app.R.string.backup_import_done))
                            .put("settingsKeys", outcome.settingsKeys)
                            .put("imported", outcome.imported)
                            .put("duplicatesDropped", outcome.duplicatesDropped)
                            .put("malformedDropped", outcome.malformedDropped)
                            .put("dropped", outcome.dropped)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                JSONObject()
                    .put("op", op)
                    .put("outcome", outcomeName(op, com.antivocale.app.R.string.backup_import_failed))
                    .put("error", e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /**
     * TASK-1175: the backup ops' shared dispatch lane, the importModel
     * fire-and-ack shape over the decode_probe2 one-slot state. [run]
     * builds TODAY's reply JSON (both arms run the SAME body, the
     * importModel rule): the null-scope arm returns it directly (the
     * JVM fakes' synchronous story, every existing backup suite), the
     * scoped arm lands it byte-identical as the outcome line on the SPI
     * channel plus the op=backup_state frame. ONE slot for BOTH
     * ops: they write the same store and preferences, so two concurrent
     * SPI backup dispatches are refused, not raced. The wired
     * Settings-screen export/import rides the same store WITHOUT this
     * slot (a residual the import lane closes through its bridge probe;
     * no backup seam exists yet), disclosed on the task.
     */
    private suspend fun dispatchBackupAsync(op: String, fileName: String, run: suspend () -> JSONObject): String {
        val scope = asyncImportScope ?: return run().toString()
        // The import lane's ATOMIC guard, not decode_probe2's string probe:
        // the receiver runs each broadcast on its own IO coroutine, and a
        // compareAndSet closes the check-then-act window a probe leaves.
        if (!backupOpInFlight.compareAndSet(false, true)) {
            throw IllegalArgumentException(
                "a backup op is already running (poll op=$OP_BACKUP_STATE for its outcome)")
        }
        backupOpState.set(backupStateFrame(op, fileName, running = true, error = null).toString())
        val job = scope.launch {
            try {
                val reply = run()
                // Outcome BEFORE the final frame: the frame flip is what a
                // poller observes, so publishing the line first gives its
                // append a happens-before edge (an IO-thread stall between
                // the two would otherwise race a poller that has already
                // seen running:false against an empty channel capture).
                asyncImportOutcome(reply.toString())
                // The final frame overlays the state fields on the reply
                // object, so a poller reads the SAME content the outcome
                // line carries.
                backupOpState.set(
                    backupStateFrame(op, fileName, running = false, error = null, base = reply)
                        .toString())
            } catch (e: CancellationException) {
                // The body already deleted its partial; the slot must not
                // stay wedged (the import lane's finally-clears rule).
                backupOpState.set(
                    backupStateFrame(op, fileName, running = false, error = "cancelled").toString())
                throw e
            } catch (t: Throwable) {
                // Only CancellationException and Error reach here (the
                // body already answered every Exception as its failed
                // reply); report instead of wedging the slot or dropping
                // the scope's handler into a loop.
                backupOpState.set(
                    backupStateFrame(op, fileName, running = false,
                        error = t.message ?: t.javaClass.simpleName).toString())
            }
        }
        // Released on the Job, not in the body: a launch that never
        // starts (the scope's parent cancelled between the CAS and the
        // dispatch, process teardown mid-broadcast) would otherwise leave
        // the slot held with no finally to clear it. The handler fires on
        // every completion path, started or not.
        job.invokeOnCompletion { backupOpInFlight.set(false) }
        backupJob = job
        return ack(op) {
            put("dispatched", true)
            put("file", fileName)
        }
    }

    /**
     * One construction site for the state frames: the five stable fields
     * over an optional reply body (the frame fields win on their own keys,
     * the reply's outcome fields survive). JSONObject composition, so a
     * quote inside a filename cannot break the frame the way
     * decode_probe2's raw-string builder could.
     */
    private fun backupStateFrame(
        op: String,
        fileName: String,
        running: Boolean,
        error: String?,
        base: JSONObject = JSONObject(),
    ): JSONObject = base
        .put("op", OP_BACKUP_STATE)
        .put("running", running)
        .put("everRan", true)
        .put("kind", op)
        .put("file", fileName)
        .apply { error?.let { put("error", it) } }

    private fun backupStateOp(): String = backupOpState.get()

    /**
     * The backup ops' outcome values are the R.string ENTRY NAMES the
     * Settings flow reports, resolved live so a renamed resource fails
     * compilation here instead of drifting into a reply literal.
     */
    private fun outcomeName(op: String, res: Int): String =
        requireContext(op).resources.getResourceEntryName(res)

    /**
     * TASK-1125 slice 5 (criterion 4's device leg): op=address_probe runs
     * the address engine with the REAL Gemma on the async dispatch lane
     * (the TASK-1175 fire-and-ack shape; a model load plus a generation
     * cannot live inside the broadcast window). value = the transcript
     * text, entry = the reference instant in epoch millis (the same
     * convention as text_links; OPTIONAL here, absent = the moment the
     * async run starts, and the reply reports the instant actually used
     * so a relative-day rerun is reproducible), locales = the existing
     * text_links extra reused as the GRAMMAR language hint (the first
     * tag; absent or blank = "it", the only shipped grammar). The run is
     * the grammar first, then the engine over the orchestrator's own
     * AddressModel adapter (loading outside the pass budget, the same
     * bracket the punctuation and summary passes ride); the reply lands
     * as the outcome line on the SPI channel and as op=address_probe_state.
     * Guards, all BEFORE the slot so a refused dispatch changes nothing:
     * usage, entry parse, the input cap, locale-tag validation, the lane
     * wired, a Context, Gemma configured (the ask_probe wording family),
     * no transcription running and no benchmark running (the
     * mutual-exclusion declaration: the adapter's backend swap would pull
     * a resident engine out from under a live decode; see the orchestrator
     * adapter's KDoc for the check-then-act residual).
     */
    private suspend fun addressProbe(text: String?, entry: String?, localesExtra: String?): String {
        if (text.isNullOrBlank()) {
            throw IllegalArgumentException(
                "usage: op=address_probe value=<text> [entry=<reference time epoch millis>] " +
                    "[locales=<comma separated BCP 47 tags, the grammar language hint; default it]")
        }
        val referenceMillis = if (entry.isNullOrBlank()) {
            null
        } else {
            entry.toLongOrNull()
                ?: throw IllegalArgumentException(
                    "entry must be reference-time epoch millis, got '$entry'")
        }
        if (text.length > TEXT_LINKS_INPUT_CAP) {
            throw IllegalArgumentException(
                "text is ${text.length} chars; address_probe accepts at most $TEXT_LINKS_INPUT_CAP")
        }
        // The same parser and the same refusal as text_links: an invalid
        // tag answers the error envelope naming it, never a silent
        // fallback, so a measurement knows which grammar ran.
        val languageTag = if (!localesExtra.isNullOrBlank()) {
            // parseLocalesExtra either throws naming the invalid tag or
            // returns a list with at least one parsed locale, so get(0)
            // needs no fallback: the ONLY default is the absent-extra arm.
            parseLocalesExtra(localesExtra).get(0).toLanguageTag()
        } else {
            "it"
        }
        val loader = addressModelLoader
            ?: throw IllegalArgumentException(
                "address model lane not wired (debug receiver passes the orchestrator's adapter)")
        val context = requireContext(OP_ADDRESS_PROBE)
        if (preferences.modelPath.first().isNullOrBlank()) {
            throw IllegalArgumentException(
                "no Gemma model configured (the address probe needs the Gemma engine; " +
                    "set key=model_path or op=get paths.llm reports the current one)")
        }
        if (com.antivocale.app.service.InferenceService.isTranscribing.value) {
            throw IllegalStateException(
                "a transcription is running; wait for it to finish " +
                    "(the probe swaps the active backend to Gemma)")
        }
        // The benchmark decodes on the SAME shared backend singletons
        // without setting isTranscribing (code review's cross-op finding):
        // the probe's swap would unload its engine mid-measurement, so a
        // running benchmark refuses the dispatch too, the backup lane's
        // cross-op slot class. Null under the shared unit fakes (the
        // benchmarkCoordinator param story).
        benchmarkCoordinator?.let { coordinator ->
            if (coordinator.state.value is com.antivocale.app.benchmark.BenchmarkState.Running) {
                throw IllegalStateException(
                    "a benchmark is running (poll op=benchmark_state; " +
                        "the probe would unload its engine mid-measurement)")
            }
        }
        return dispatchAddressProbeAsync {
            // The run-start moment only when the caller passed none (a
            // debug-tool clock read inside the async body; the pure core
            // stays clock-free).
            val reference = referenceMillis ?: System.currentTimeMillis()
            val loadStart = System.nanoTime()
            val loaded = loader(context).getOrElse { e ->
                // A failed load never enters the engine: an error reply
                // with NO outcome field (the outcome names the ENGINE's
                // typed arms; the engine has not run).
                return@dispatchAddressProbeAsync JSONObject()
                    .put("op", OP_ADDRESS_PROBE)
                    .put("error", "model load failed: ${e.message ?: e.javaClass.simpleName}")
            }
            val loadMs = (System.nanoTime() - loadStart) / 1_000_000L
            // The timing and raw-capture seam: the wrapper sits at the
            // AddressModel boundary, so generationMs measures exactly the
            // generate calls (the engine's parsing is excluded) and the
            // raw response is what the model really said, including the
            // lines the substring gate then dropped as hallucinations.
            // The engine itself, its prompt and its budget are untouched.
            var generationNanos = 0L
            val rawResponses = mutableListOf<String>()
            val timedModel = AddressModel { prompt ->
                val start = System.nanoTime()
                val result = loaded.generateText(prompt)
                generationNanos += System.nanoTime() - start
                result.onSuccess { rawResponses += it }
                result
            }
            val zone = java.time.ZoneId.systemDefault()
            val grammarEntities = TranscriptEntityExtractor.withShippedGrammars()
                .extract(text, ExtractionContext(reference, zone), languageTag)
            val result = AddressExtractionEngine(timedModel).extract(text, grammarEntities)
            val entities = JSONArray()
            for (entity in result.entities) {
                entities.put(
                    JSONObject().put("type", entity.type.name)
                        .put("start", entity.start)
                        .put("end", entity.end)
                        .put("coveredText", entity.coveredText))
            }
            val raw = rawResponses.joinToString("\n")
            JSONObject()
                .put("op", OP_ADDRESS_PROBE)
                .put("outcome", result.outcome.name)
                .put("entityCount", result.entities.size)
                .put("entities", entities)
                .put("rawModelResponse", raw.take(ADDRESS_PROBE_RAW_CAP))
                .put("rawTruncated", raw.length > ADDRESS_PROBE_RAW_CAP)
                .put("loadMs", loadMs)
                .put("generationMs", generationNanos / 1_000_000L)
                .put("language", languageTag)
                // Offset form, not ZonedDateTime.toString(): the bracketed
                // zone id breaks strict ISO parsers (text_links' rule, the
                // comment at its own referenceTime site).
                .put("referenceTime",
                    java.time.Instant.ofEpochMilli(reference).atZone(zone)
                        .toOffsetDateTime().toString())
        }
    }

    /**
     * The probe's async lane, the dispatchBackupAsync shape over its OWN
     * slot and state (a probe is not a backup: the two lanes never block
     * each other). One op, so the frame carries no kind field.
     */
    private suspend fun dispatchAddressProbeAsync(run: suspend () -> JSONObject): String {
        val scope = asyncImportScope ?: return run().toString()
        if (!addressProbeInFlight.compareAndSet(false, true)) {
            throw IllegalArgumentException(
                "an address probe is already running (poll op=$OP_ADDRESS_PROBE_STATE for its outcome)")
        }
        addressProbeState.set(addressProbeFrame(running = true).toString())
        val job = scope.launch {
            try {
                val reply = run()
                // Outcome line BEFORE the final frame flip (the backup
                // lane's happens-before rule for a poller).
                asyncImportOutcome(reply.toString())
                addressProbeState.set(
                    addressProbeFrame(running = false, base = reply).toString())
            } catch (e: CancellationException) {
                addressProbeState.set(
                    addressProbeFrame(running = false, error = "cancelled").toString())
                throw e
            } catch (t: Throwable) {
                addressProbeState.set(
                    addressProbeFrame(running = false,
                        error = t.message ?: t.javaClass.simpleName).toString())
            }
        }
        job.invokeOnCompletion { addressProbeInFlight.set(false) }
        addressProbeJob = job
        return ack(OP_ADDRESS_PROBE) { put("dispatched", true) }
    }

    /** The state frame over an optional reply body (backupStateFrame's shape). */
    private fun addressProbeFrame(
        running: Boolean,
        error: String? = null,
        base: JSONObject = JSONObject(),
    ): JSONObject = base
        .put("op", OP_ADDRESS_PROBE_STATE)
        .put("running", running)
        .put("everRan", true)
        .apply { error?.let { put("error", it) } }

    private fun addressProbeStateOp(): String = addressProbeState.get()

    /**
     * TASK-625 trial tool: posts the production memory-failure error
     * notification (the exact ResultNotificationFactory builder both error
     * surfaces use) so the Open-setting action can be exercised on device
     * without engineering a real out-of-memory failure. Debug receiver only.
     */
    private fun notifyMemoryError(): String {
        val ctx = requireContext("notify_memory_error")
        val factory = com.antivocale.app.service.ResultNotificationFactory(ctx)
        val message = ctx.getString(
            com.antivocale.app.R.string.model_load_low_memory, "1.2GB", "4.8GB")
        val id = com.antivocale.app.service.ResultNotificationFactory.nextNotificationId()
        ctx.getSystemService(android.app.NotificationManager::class.java)
            .notify(id, factory.errorNotification(message, memoryAction = true))
        return JSONObject()
            .put("op", OP_NOTIFY_MEMORY_ERROR)
            .put("posted", id)
            .toString()
    }

    /**
     * TASK-275/688 trial tool: reads the primary clip (label + text) so a
     * device trial verifies a copy EXACTLY, with no paste-into-a-field
     * proxy. Android 10+ lets only the focused app read the clipboard, so
     * the app must be foreground AND window-focused when the broadcast
     * lands (after a notification-action copy, am start the app first and
     * allow a beat); a read without focus is DENIED SILENTLY and answers
     * null clip text plus a note saying so, so a trial distinguishes
     * "retry after focusing" from an empty clipboard only by the note:
     * treat a nulled text with the note as NOT VERIFIED, never as a
     * failed copy. The text is capped (a repetition-loop clip would blow
     * the binder result channel, the TASK-506 class) with a truncated
     * flag. Debug receiver only; appContext is null under the shared unit
     * fakes.
     */
    private fun clipboard(): String {
        val ctx = requireContext("clipboard")
        val clip = ctx.getSystemService(android.content.ClipboardManager::class.java).primaryClip
        val text = clip?.getItemAt(0)?.coerceToText(ctx)?.toString()
        return JSONObject()
            .put("op", OP_CLIPBOARD)
            .put("label", clip?.description?.label?.toString() ?: JSONObject.NULL)
            .put(
                "text",
                if (text == null) JSONObject.NULL else text.take(CLIPBOARD_TEXT_CAP))
            .put("textTruncated", text != null && text.length > CLIPBOARD_TEXT_CAP)
            .put(
                "note",
                if (clip == null) "no clip visible: either the clipboard is empty or the read was denied (app not focused)" else JSONObject.NULL)
            .toString()
    }

    /**
     * TASK-684/688 trial tool: lists THIS app's active notifications (id,
     * channel, title, text, bigText, action TITLES). Reading them from
     * the shade is a UI-driving trap (DND intercepts, heads-ups reorder,
     * the tree renders inconsistently); NotificationManager
     * .getActiveNotifications returns our own package's records with no
     * permission, so trials read notification CONTENT here and reserve
     * the shade for real visual checks. The Realme 3-button cap makes
     * action COMPOSITION the load-bearing fact, hence titles not a
     * count; text and bigText are capped per item (the receiver ships
     * the JSON over binder, the TASK-506 wall) and the collapsed
     * EXTRA_TEXT of a paged result notification is only one page, so the
     * full form rides alongside from EXTRA_BIG_TEXT.
     */
    private fun notifications(): String {
        val ctx = requireContext("notifications")
        val array = JSONArray()
        ctx.getSystemService(android.app.NotificationManager::class.java)
            .activeNotifications
            .sortedBy { it.id }
            .forEach { status ->
                val extras = status.notification.extras
                fun capped(key: String, value: CharSequence?): Any {
                    val s = value?.toString() ?: return JSONObject.NULL
                    return if (s.length <= NOTIFICATION_TEXT_CAP) s
                    else JSONObject().put("truncated", true).put(key, s.take(NOTIFICATION_TEXT_CAP))
                }
                array.put(
                    JSONObject()
                        .put("id", status.id)
                        .put("channel", status.notification.channelId ?: JSONObject.NULL)
                        .put(
                            "actions",
                            JSONArray(
                                status.notification.actions.orEmpty().map { it.title?.toString() ?: "" }))
                        .put("title", extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString() ?: JSONObject.NULL)
                        .put("text", capped("text", extras.getCharSequence(android.app.Notification.EXTRA_TEXT)))
                        // TASK-798 trial 3: the auto-save verdict ("Saved
                        // <file> to <folder>") rides the subText; without
                        // this field the op cannot prove it.
                        .put("subText", capped("subText", extras.getCharSequence(android.app.Notification.EXTRA_SUB_TEXT)))
                        .put("bigText", capped("bigText", extras.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT))))
            }
        return JSONObject().put("op", OP_NOTIFICATIONS).put("count", array.length()).put("items", array).toString()
    }

    /**
     * TASK-1346 (op=revision_plant): the device-leg seeder for the TASK-1226
     * update flow. Plants, for an INSTALLED variant, the SAME Available
     * notice shape the Models-tab gesture writes when the probe finds drift
     * (byte-parity with probeVariant: the Drift carries the declared REMOTE
     * size only, and the pin fallback feeds just the offer's summed figure),
     * written into the process-lifetime holder the ModelViewModel exposes.
     * The op deliberately does NOTHING else: no acceptance records, no
     * staging twin, no service dispatch (the task's AC#2; the Aggiorna tap
     * runs the production flow untouched). Eligibility is deliberately
     * narrower than the gesture's skip set: the installed-dir guard mirrors
     * the gesture's own derivation, but the plant does not skip deprecated
     * or requiresAuth variants (none exist in today's catalog; if they
     * return, grow the model_download-style refusal). Every refusal answers
     * its own error envelope, never a hollow ok: the shared catalog guard,
     * the installed check, the file-in-variant check (the runner resolves
     * download urls per catalog file, so a name it does not know can only
     * dead-end), the sha and size forms, and a plant over an in-flight
     * update (the completion collector writes terminal states under the
     * same key). usage: op=revision_plant entry=<catalog id>
     * value=<variant name> key=<file name> sha256=<64-hex> [size=<bytes>].
     */
    private fun revisionPlant(
        entry: String?, variant: String?, file: String?, sha256: String?, size: String?,
    ): String {
        // Six refusals share one envelope shape; a local builder keeps the
        // usage text and the op tag in exactly one place.
        fun refuse(message: String): String =
            JSONObject().put("op", OP_REVISION_PLANT).put("error", message).toString()
        val holder = revisionNotices
            ?: throw IllegalArgumentException("revision notices not wired (debug receiver passes the holder)")
        validateCatalogVariant(OP_REVISION_PLANT, entry, variant)?.let { return it }
        val entryId = entry ?: error("validated")
        val variantName = variant ?: error("validated")
        if (file.isNullOrBlank() || sha256.isNullOrBlank()) {
            return refuse("usage: op=revision_plant entry=<catalog id> value=<variant name> " +
                "key=<file name> sha256=<64-hex> [size=<bytes>]")
        }
        val sha = RevisionProbe.parseContentSha256(sha256)
            ?: return refuse("malformed sha256 (expect exactly 64 hex characters, case-insensitive)")
        val explicitSize = size?.let { declared ->
            declared.toLongOrNull()?.takeIf { it > 0 }
                ?: return refuse("malformed size '$declared' (expect a positive byte count)")
        }
        val context = requireContext(OP_REVISION_PLANT)
        val catalogEntry = com.antivocale.app.data.catalog.BundledCatalog.byId(entryId) ?: error("validated")
        val resolved = catalogEntry.variant(variantName) ?: error("validated")
        val storage = File(context.filesDir, catalogEntry.storageDir ?: catalogEntry.id)
        if (resolved.dirName.isEmpty() || !File(storage, resolved.dirName).isDirectory) {
            return refuse("variant '$entryId/$variantName' is not installed (the update flow " +
                "only serves installed variants; download it first)")
        }
        val catalogFile = resolved.files.firstOrNull { it.name == file }
            ?: return refuse("variant '$variantName' has no catalog file '$file' (key must name " +
                "one of the variant's pinned files)")
        val noticeKey = RevisionNoticeUi.key(entryId, variantName)
        // Byte-parity with probeVariant: the Drift's size is the declared
        // REMOTE figure only (null when the caller passes none), while the
        // offer's byte figure falls back to the catalog pin exactly as the
        // gesture sums it; a pin with no size renders the no-size offer
        // rather than a fabricated figure.
        val offerSize = explicitSize ?: catalogFile.size
        // The in-flight refusal rides INSIDE the CAS: an Aggiorna tap landing
        // between a separate check and a plain write would clobber the
        // InProgress notice the production state machine just wrote (review
        // finding); a CAS retry re-runs the lambda, so the flag cannot go
        // stale.
        var refusedInFlight = false
        holder.notices.update { cur ->
            // Reset per attempt: a CAS retry after a lost race must not read
            // a refusal the winning attempt did not take.
            refusedInFlight = cur[noticeKey] is RevisionNoticeUi.InProgress
            if (refusedInFlight) {
                cur
            } else {
                cur + (noticeKey to RevisionNoticeUi.Available(
                    mapOf(file to RevisionNoticeUi.Drift(sha, explicitSize)), offerSize))
            }
        }
        if (refusedInFlight) {
            return refuse("an update is in flight for '$entryId/$variantName' (op=revision_state " +
                "reports it); plant again after the update terminates")
        }
        return JSONObject().put("op", OP_REVISION_PLANT)
            .put("planted", true)
            .put("entry", entryId)
            .put("variant", variantName)
            .put("file", file)
            .put("sha256", sha)
            .put("sizeBytes", offerSize ?: JSONObject.NULL)
            .put("note", "the offer is live on the Models tab; Aggiorna runs the real download, " +
                "verification and swap; a sha the branch bytes will not match fails verification " +
                "with the installed revision intact; memory-only like the gesture (a sweep or a " +
                "process restart drops the plant)")
            .toString()
    }

    /**
     * TASK-1346 (op=revision_state): the read arm beside the planter: the
     * variant's update-state readback from the same holder the plant writes
     * and the gesture rebuilds. state none | available | in_progress |
     * failed, the drifted files with their shas and sizes, the offer's byte
     * figure, and the failure's own cause on the failed state (the
     * honest-text rule). usage: op=revision_state entry=<catalog id>
     * value=<variant name>.
     */

    private fun revisionStateRead(entry: String?, variant: String?): String {
        val holder = revisionNotices
            ?: throw IllegalArgumentException("revision notices not wired (debug receiver passes the holder)")
        validateCatalogVariant(OP_REVISION_STATE, entry, variant)?.let { return it }
        val entryId = entry ?: error("validated")
        val variantName = variant ?: error("validated")
        val json = JSONObject().put("op", OP_REVISION_STATE)
            .put("variant", "$entryId/$variantName")
        when (val n = holder.notices.value[RevisionNoticeUi.key(entryId, variantName)]) {
            // The none arm keeps the response shape uniform (sizeBytes and
            // drifted always present) so a device script can index either
            // key without checking state first.
            null -> json.put("state", "none")
                .put("sizeBytes", JSONObject.NULL)
                .put("drifted", JSONArray())
            is RevisionNoticeUi.Available -> json.put("state", "available")
                .put("sizeBytes", n.sizeBytes ?: JSONObject.NULL)
                .put("drifted", driftedJson(n.drifted))
            is RevisionNoticeUi.InProgress -> json.put("state", "in_progress")
                .put("sizeBytes", n.sizeBytes ?: JSONObject.NULL)
                .put("drifted", driftedJson(n.drifted))
            is RevisionNoticeUi.Failed -> json.put("state", "failed")
                .put("sizeBytes", n.sizeBytes ?: JSONObject.NULL)
                .put("drifted", driftedJson(n.drifted))
                .put("message", n.message ?: JSONObject.NULL)
        }
        return json.toString()
    }

    /**
     * TASK-1409 B2 (criterion 3): plants the one-shot "TinyASR run
     * interrupted by a native crash" marker the NEXT cold start's
     * set-aside arm consumes (SuspendedRunRecovery): the pack named by
     * [packDir], defaulting to the SAVED tinyasr pack, is treated exactly
     * as a real REASON_CRASH_NATIVE death would treat it (quarantined for
     * this app version; the paused cause line and the resume's
     * engine-fallback conversion follow). A real native crash cannot be
     * scripted on demand (no reachable abort may exist in release), which
     * is why the marker exists; it is consumed on the next cold start, so
     * the app after that behaves normally again.
     */
    /**
     * TASK-1409 B2-fix: the [entry] argument optionally plants a LANGUAGE
     * PIN beside the crash marker (written to the transcriptionLanguage
     * preference, the same slot Settings writes): the B2-fix rule 2
     * proof's pinned case (a pin on a language ONLY a set-aside pack
     * covers must answer the honest set-aside error, never the download
     * offer and never a wrong-language success). The three emulator
     * cases the docs/testing-spi.md table now names ride this one op.
     */
    private suspend fun tinyAsrCrashSim(packDir: String?, languagePin: String?): String {
        val context = appContext
            ?: throw IllegalArgumentException("app context not wired (debug receiver passes it)")
        val dir = packDir?.takeIf { it.isNotBlank() }
            ?: preferences.sherpaModelPath(
                BuiltInBackendIds.TINYASR).first()
                ?.takeIf { it.isNotBlank() }
        requireNotNull(dir) { "no tinyasr pack selected: pass value=<pack dir>" }
        TinyAsrPackQuarantine.simulateNativeCrash(context, dir)
        val pin = languagePin?.takeIf { it.isNotBlank() }
        pin?.let { preferences.saveTranscriptionLanguage(it) }
        return JSONObject().put("op", OP_TINYASR_CRASH_SIM)
            .put("languagePin", pin ?: JSONObject.NULL)
            .put("packDir", dir)
            .put("consumedBy", "next app cold start")
            .toString()
    }

    private fun driftedJson(drifted: Map<String, RevisionNoticeUi.Drift>): JSONArray =
        JSONArray().apply {
            drifted.forEach { (name, drift) ->
                put(JSONObject()
                    .put("file", name)
                    .put("sha256", drift.sha256)
                    .put("sizeBytes", drift.remoteSize ?: JSONObject.NULL))
            }
        }

    /** One guard for the context-requiring ops (message and rationale live here once). */
    private fun requireContext(op: String): android.content.Context =
        appContext ?: error("$op requires a Context (debug receiver only)")

    /**
     * TASK-826: the voice-note detection trial's assertion surface, so a
     * scripted device trial reads the coordinator's conjunction
     * mechanically instead of logcat. Reports the four facts the arm gate
     * consumes (preference, runtime audio permission, stored URI, LIVE
     * grant) plus the armed flag itself and [willArm], the FULL arm
     * conjunction evaluated server-side, detectionAvailable included (the
     * production permission checker folds that platform term in, so on
     * Android 10 armed is correctly false; audioPermissionGranted is the
     * permission probe alone). A script asserts armed == willArm after a
     * beat. willArm deliberately re-derives the conjunction INDEPENDENTLY
     * of reconcile: calling the coordinator's own gate would make the
     * assertion tautological, and a gate term added later surfaces here
     * as a failed armed==willArm. Context-derived probes answer null
     * under the shared unit fakes (the clipboard degrade story), and
     * willArm follows: null in, null out, never a fabricated false.
     */
    private suspend fun voiceNoteState(sourceToken: String?): String {
        // WhatsApp Business support: value=whatsapp_business selects the
        // Business coordinator; no value keeps the original WhatsApp answer.
        val source = parseVoiceNoteSource(sourceToken)
        val enabled = preferences.voiceNoteDetectionEnabled(source).first()
        val uri = preferences.voiceNoteTreeUri(source).first()
        val audioGranted = appContext?.let {
            com.antivocale.app.data.VoiceNoteDetectionPermission.granted(it)
        }
        // No URI saved = no grant, honestly false; a saved URI under the
        // fakes = probe unavailable, null.
        val grantHeld = if (uri == null) {
            false
        } else {
            appContext?.let {
                com.antivocale.app.util.TreeUris
                    .holdsPersistableReadGrant(it, android.net.Uri.parse(uri))
            }
        }
        val armed = detectionArmed?.invoke(source)
        // The coordinator's REAL conjunction, detectionAvailable included:
        // the production permission checker folds it into audioReadGranted
        // (AppModule), so on Android 10 the coordinator stays disarmed no
        // matter what the three visible fields say (review F1).
        val willArm: Boolean? =
            if (audioGranted != null && grantHeld != null) {
                enabled && audioGranted && grantHeld &&
                    com.antivocale.app.data.VoiceNoteDetectionPermission.detectionAvailable()
            } else {
                null
            }
        return JSONObject()
            .put("op", OP_VOICE_NOTE_STATE)
            .put("source", source.name.lowercase())
            .put("enabled", enabled)
            .put("treeUri", uri ?: JSONObject.NULL)
            .put("audioPermissionGranted", audioGranted ?: JSONObject.NULL)
            .put("grantHeld", grantHeld ?: JSONObject.NULL)
            .put("armed", armed ?: JSONObject.NULL)
            .put("gateState", detectionGateState?.invoke(source)?.javaClass?.simpleName ?: JSONObject.NULL)
            .put("willArm", willArm ?: JSONObject.NULL)
            .toString()
    }

    /**
     * TASK-989: the external-import affordances over the bridge the Models
     * ViewModel wires (state rendering, cancel, retry, dispatch). The
     * bridge is null while the Models tab has never composed in this
     * process; every op answers the honest envelope then instead of
     * pretending (the state lives in a ViewModel, which a cold background
     * process does not have).
     */
    /** TASK-989: the wired-surface ops share this shape (the SPI's one
     *  envelope builder plus the single not-wired wording). */
    private inline fun <T> importBridgeOp(op: String, handle: T?, crossinline wired: JSONObject.(T) -> Unit): String =
        ack(op) { if (handle == null) put("error", NOT_WIRED) else wired(handle) }

    private fun importState(): String = importBridgeOp(
        OP_IMPORT_STATE, ExternalImportSpiBridge.renderState) { put("state", it()) }

    private fun importCancel(): String =
        importBridgeOp(OP_IMPORT_CANCEL, ExternalImportSpiBridge.cancel) { wired ->
            val cancelled = wired()
            if (!cancelled) {
                // The wired surface had nothing in flight; a headless import
                // the SPI itself started can still be stopped (review round:
                // the op must not claim success over a running download).
                val headless = headlessImportJob
                headless?.cancel()
                put("cancelled", headless != null)
                if (headless == null) {
                    put("note", "nothing was in flight on either lane")
                }
            } else {
                put("cancelled", true)
            }
        }

    private fun importRetry(): String = importBridgeOp(
        OP_IMPORT_RETRY, ExternalImportSpiBridge.retry) { put("retry_dispatched", it()) }

        private fun help(error: String? = null): String = JSONObject()
        .apply { error?.let { put("error", it) } }
        .put("op", OP_HELP)
        // OPS single-sources the enumeration: the array and the usage line
        // below both read it, so a new op cannot dispatch fine yet stay
        // unlisted in one of them (the drift TASK-469 deleted for set keys).
        .put("ops", JSONArray(OPS))
        .put("setKeys", JSONArray(SET_KEYS))
        .put(
            "usage",
            "am broadcast -n com.antivocale.app.debug/com.antivocale.app.receiver.TestSpiReceiver " +
                "-a com.antivocale.app.TEST_SPI --es op=<${OPS.joinToString("|")}> " +
                "[--es key=<setKey> --es value=<newValue>] [--es entry=<catalogId> (sherpa_path/model_download/clear_orphaned) or <epoch-millis> reference time (text_links, address_probe)] " +
                "[--es locales=<comma separated BCP 47 tags> (text_links locale hint; absent or blank = device locales; address_probe grammar language, default it)] " +
                "[--es url=<entry-or-repo url> (import only)] [--es family=<ModelFamily> (import only, optional override)] "
            + "[--es model_type=<subtype> (import only, CTC: nemo_ctc/zipformer_ctc/omnilingual_ctc/paraformer)]")
        .put(
            "transcription",
            "transcription is NOT triggered here: broadcast com.antivocale.app.PROCESS_REQUEST with extras " +
                "request_type=audio file_path=<appReadablePath> task_id=<id> [backend_id=<backend>] " +
                "(TaskerRequestReceiver). TASK-274: that receiver is gated by the external_automation " +
                "consent toggle (default OFF): set key=external_automation value=true first or every " +
                "request answers STATUS_ERROR")
        .toString()

    companion object {
        /** TASK-1079: the SPI playback controller slot (see
         * playbackController; one per process, released by playback_stop). */
        @Volatile private var spiPlayback: com.antivocale.app.ui.components.ResultPlaybackController? = null

        /** TASK-984: single-flight guard for the async import arm. A NEW
         *  TestSpiOps is built per broadcast, so instance state cannot see a
         *  previous dispatch; this process-wide flag is the one place both
         *  instances consult. Set before the ack, cleared in the launched
         *  coroutine's finally. */
        private val asyncImportInFlight = AtomicBoolean(false)

        /** The headless arm's live Job, so import_cancel can stop what the
         *  SPI itself started when no wired surface owns an import. */
        @Volatile private var headlessImportJob: kotlinx.coroutines.Job? = null

        /** TASK-984: the SPI logcat channel's ONE owner. The debug receiver
         *  aliases this as its TAG (debug sees main; the reverse would not
         *  compile), so the async import outcome lines and every receiver
         *  ack share one literal that cannot drift apart. */
        internal const val SPI_LOG_TAG = "TestSpi"

        /**
         * The SPI's one JSON envelope builder (TASK-826 in the receiver,
         * moved here TASK-984 so the async import arm builds its outcome
         * envelopes with the same owner): one line of JSON, quotes and
         * backslashes inside a body safe. The debug receiver and the grant
         * activity call this through one-line delegates.
         */
        internal fun ack(op: String, body: JSONObject.() -> Unit = {}): String =
            JSONObject().put("op", op).apply(body).toString()

        /** The always-works channel as a one-liner: ack + Log on the shared tag. */
        internal fun logSpi(op: String, result: String) {
            android.util.Log.i(SPI_LOG_TAG, ack(op) { put("result", result) })
        }

        const val OP_GET = "get"
        const val OP_SET = "set"
        const val OP_RECORDS = "records"
        /** TASK-974: value=<record id>, the Models-tab delete without UI (see recordDelete). */
        const val OP_RECORD_DELETE = "record_delete"
        internal const val OP_IDENTITY_CACHE = "identity_cache"
        const val OP_IMPORT = "import"
        /** TASK-989: read the import affordances' live state (no UI). */
        const val OP_IMPORT_STATE = "import_state"
        /** TASK-989: the Cancel button's own call, without the tap. */
        const val OP_IMPORT_CANCEL = "import_cancel"
        /** TASK-989: fire the Error/Cancelled retry closure, without the tap. */
        const val OP_IMPORT_RETRY = "import_retry"
        const val OP_NOTIFY_MEMORY_ERROR = "notify_memory_error"
        const val OP_CLIPBOARD = "clipboard"
        /** TASK-1220: read/write/clear the global and per-app auto-copy gates. */
        const val OP_AUTO_COPY_STATE = "auto_copy_state"
        /** TASK-1223: read the retired-model notice's state (found artifacts,
         *  recorded decision, posted flag). */
        const val OP_RETIRED_MODEL_STATE = "retired_model_state"
        /** TASK-1223: value=keep|free|reset, the notice's choice arms without
         *  the taps (reset = the scripted restore story). */
        const val OP_RETIRED_MODEL_CHOOSE = "retired_model_choose"
        const val OP_NOTIFICATIONS = "notifications"
        const val OP_UNLOAD = "unload"
        const val OP_RAM_TIER = "ram_tier"
        /** TASK-1159: the Models tab's surface readback (fit chips band +
         *  selection, recovery banner presence), read-only. */
        const val OP_MODELS_STATE = "models_state"
        /** TASK-365: dispatch a catalog model download (the UI confirm dialog's
         *  action, scriptable: entry=<catalog id> value=<variant name>). */
        const val OP_MODEL_DOWNLOAD = "model_download"
        /** TASK-1346: the revision-notice planter (debug device leg). */
        const val OP_REVISION_PLANT = "revision_plant"
        /** TASK-1346: the variant's update-state readback. */
        const val OP_REVISION_STATE = "revision_state"
        const val OP_TINYASR_CRASH_SIM = "tinyasr_crash_sim"
        /** TASK-870's lesson: the Orphaned/Clear affordance had no scriptable
         *  path, so its device trial fell back to UI taps (which synthetic
         *  input cannot reach on the Compose button). Mirrors model_download's
         *  arg shape: entry=<catalog id> value=<variant name>. */
        const val OP_CLEAR_ORPHANED = "clear_orphaned"
        /** TASK-931: the bundle round trip without SAF (see bundleExport). */
        const val OP_BUNDLE_EXPORT = "bundle_export"
        /** TASK-931: bundle import from a file path (see bundleImport). */
        const val OP_BUNDLE_IMPORT = "bundle_import"
        /** TASK-931: read-side variant presence (see modelPresent). */
        const val OP_MODEL_PRESENT = "model_present"
        /** TASK-1173: the SETTINGS history-archive export without the SAF
         *  picker (see backupExport; distinct from the model-bundle lane). */
        const val OP_BACKUP_EXPORT = "backup_export"
        /** TASK-1173: the SETTINGS history-archive import from a filesDir
         *  name (see backupImport; same lane distinction). */
        const val OP_BACKUP_IMPORT = "backup_import"
        /** TASK-1175: the backup ops' one-slot state read (both ops share
         *  the slot; see [backupOpState] and dispatchBackupAsync). */
        const val OP_BACKUP_STATE = "backup_state"
        const val OP_VOICE_NOTE_STATE = "voice_note_state"
        /** TASK-911: value=<query> mode=literal|similar, the History search
         *  without UI (similar is the TranscriptFuzzySearch arm). */
        const val OP_SEARCH = "search"
        /** TASK-911: value=<result text>, plant a SUCCESS history row. */
        const val OP_LOG = "log"
        /** TASK-912: value=<row id>, the FULL row (no run-as DB pull). */
        const val OP_LOG_READ = "log_read"
        /** TASK-912: value=<row id> or "planted" to sweep the SPI rows. */
        const val OP_LOG_DELETE = "log_delete"
        /** TASK-912: value=<whatsapp default or whatsapp_business>; resets
         *  through the detector's own production path (no raw setter, by
         *  design: the format invariants are subtle). */
        const val OP_VOICE_NOTE_WATERMARK_RESET = "voice_note_watermark_reset"
        /** TASK-912: value=<note path inside the tree>, entry=<source>; the
         *  auto-transcriber path without a real WhatsApp arrival. */
        const val OP_VOICE_NOTE_SIMULATE = "voice_note_simulate"
        /** TASK-912: value=<text>, entry=<sourcePackage optional>; a result
         *  notification through the production factory. */
        const val OP_NOTIFY_TEXT = "notify_text"
        /** TASK-1124: value=<text optional, defaults to a sample>; posts the
         *  bubble spike notification (MessagingStyle + long-lived shortcut +
         *  BubbleMetadata, expanded activity = BubbleSpikeActivity, desired
         *  height 62% of the screen per the maintainer pick). The device
         *  verdict (does ColorOS render the bubble?) lands in the task. */
        const val OP_BUBBLE_SPIKE = "bubble_spike"
        /** TASK-1079: value=<row id>, entry=<token index or "mid">; the
         * History word-tap flow without the click, driving the real seek. */
        const val OP_WORD_TAP = "word_tap"
        /** TASK-1079: value=<taskId optional>; the SPI playback state. */
        const val OP_PLAYBACK_STATE = "playback_state"
        /** TASK-1079: pause+release the SPI playback controller. */
        const val OP_PLAYBACK_STOP = "playback_stop"
        /** TASK-912: value=<row id>; the History play button's toggle on the
         * SPI playback controller (start/pause/resume per call). */
        const val OP_PLAYBACK_TOGGLE = "playback_toggle"
        /** TASK-912: value=<row id>; re-post the row's result notification
         * through the production factory (real-row notify_text). TASK-1159:
         * SUCCESS rows only; other statuses answer the error envelope. */
        const val OP_NOTIFY_ROW = "notify_row"
        /** TASK-912: value=<entry id or external:<id>>, entry=<variant
         * optional>; the benchmark button's dispatch through the shared
         * coordinator. Async: poll benchmark_state. */
        const val OP_BENCHMARK = "benchmark"
        /** TASK-912: the benchmark run state read (idle/running/complete/error). */
        const val OP_BENCHMARK_STATE = "benchmark_state"
        /** TASK-912: the benchmark Cancel button's own call. */
        const val OP_BENCHMARK_CANCEL = "benchmark_cancel"
        const val OP_HELP = "help"
        const val OP_DECODE_PROBE = "decode_probe"
        /** TASK-1037 device investigation: the async long-file probe + its state op. */
        const val OP_DECODE_PROBE2 = "decode_probe2"

        /** TASK-1037 device investigation: the async long-file decode
         *  probe's one-slot state. COMPANION, not an instance field: the
         *  receiver builds a fresh TestSpiOps per broadcast, so an
         *  instance field handed every poll a fresh initial value (the
         *  live RMX3853 lesson: dispatched:true, everRan:false). */
        private val decodeProbeState = java.util.concurrent.atomic.AtomicReference(
            """{"op":"decode_probe2_state","running":false,"everRan":false}""")
        const val OP_DECODE_PROBE2_STATE = "decode_probe2_state"

        /** TASK-1175: the backup ops' one-slot state, the decodeProbeState
         *  shape over BOTH ops (an export and an import in flight together
         *  write the same store and preferences, so the second dispatch is
         *  refused, not raced). COMPANION for the decodeProbeState reason:
         *  the receiver builds a fresh TestSpiOps per broadcast, so an
         *  instance field would hand every poll a fresh initial frame. */
        private val BACKUP_STATE_INITIAL_FRAME =
            """{"op":"backup_state","running":false,"everRan":false}"""
        private val backupOpState = java.util.concurrent.atomic.AtomicReference(BACKUP_STATE_INITIAL_FRAME)

        /** The slot's atomic acquire (the asyncImportInFlight pattern):
         *  released on the dispatched Job's completion handler, so not
         *  even a launch that never starts can wedge the lane. */
        private val backupOpInFlight = AtomicBoolean(false)

        /** The dispatched Job (the headlessImportJob pattern), so the test
         *  reset can join an orphan a failed test left mid-flight. */
        @Volatile private var backupJob: kotlinx.coroutines.Job? = null

        /** TASK-1125 slice 5: the address probe's one-slot state, the
         *  backupOpState shape over its own lane (COMPANION for the same
         *  reason: the receiver builds a fresh TestSpiOps per broadcast). */
        private val ADDRESS_PROBE_STATE_INITIAL_FRAME =
            """{"op":"address_probe_state","running":false,"everRan":false}"""
        private val addressProbeState = java.util.concurrent.atomic.AtomicReference(
            ADDRESS_PROBE_STATE_INITIAL_FRAME)

        /** The probe slot's atomic acquire (the backupOpInFlight pattern). */
        private val addressProbeInFlight = AtomicBoolean(false)

        /** The dispatched Job (the backupJob pattern), for the test reset. */
        @Volatile private var addressProbeJob: kotlinx.coroutines.Job? = null

        /** Test isolation, the resetBackupStateForTest pattern. */
        internal fun resetAddressProbeStateForTest() {
            kotlinx.coroutines.runBlocking { addressProbeJob?.cancelAndJoin() }
            addressProbeJob = null
            addressProbeState.set(ADDRESS_PROBE_STATE_INITIAL_FRAME)
            addressProbeInFlight.set(false)
        }

        /** TASK-1125 slice 5: the raw model response cap in the probe's
         *  reply (the binder discipline; a repetition-loop answer is the
         *  TASK-506 class, and the raw text exists to eyeball dropped
         *  hallucinations, not to carry the whole model stream). */
        internal const val ADDRESS_PROBE_RAW_CAP = 4096

        /** Test isolation for the JVM async-lane suites (the
         *  TourStepState.resetForTest precedent; decodeProbeState needs no
         *  reset because only device runs touch it). Cancel-and-JOIN so an
         *  orphan's terminal frame cannot land inside the next test. */
        internal fun resetBackupStateForTest() {
            kotlinx.coroutines.runBlocking { backupJob?.cancelAndJoin() }
            backupJob = null
            backupOpState.set(BACKUP_STATE_INITIAL_FRAME)
            backupOpInFlight.set(false)
        }
        /** TASK-1037 phase 3: the resumable-session ops (read / resume / pause). */
        const val OP_SESSION_STATE = "session_state"
        const val OP_SESSION_RESUME = "session_resume"
        const val OP_SESSION_PAUSE = "session_pause"
        const val OP_SESSION_CANCEL = "session_cancel"
        const val OP_TRANSCRIBE_FILE = "transcribe_file"
        /** TASK-1159 slice D: value=<row id>, entry=<backend id>; the
         *  RetranscribeDialog pick's own dispatch (the dispatchTranscription
         *  intent through InferenceEnqueue; guards answer the error
         *  envelope BEFORE any effect, the dialog's installed-backend
         *  filter included). */
        const val OP_RETRANSCRIBE = "retranscribe"
        /** TASK-1159 slice D: value=<question>; the Ask AI chip's retrieval
         *  and grounded prompt (the shared AskTranscriptsViewModel.retrieve),
         *  stopping BEFORE the Gemma load and generation the JVM cannot
         *  demonstrate; the Gemma-configured gate answers first. */
        const val OP_ASK_PROBE = "ask_probe"
        const val OP_EMBED_FILE = "embed_file"
        const val OP_TEXT_LINKS = "text_links"
        /** TASK-1125 slice 5: the address engine on a REAL Gemma (the
         *  criterion 4 device leg); async, poll op=address_probe_state. */
        const val OP_ADDRESS_PROBE = "address_probe"
        /** TASK-1125 slice 5: the address probe's one-slot state read. */
        const val OP_ADDRESS_PROBE_STATE = "address_probe_state"
        /** TASK-1159 slice E: no extras; the last user-visible toast's
         *  message, read back from the recording ToastCompat keeps in debug
         *  builds (see [toastRead] for the envelope and the snackbar
         *  exclusion). */
        const val OP_TOAST_READ = "toast_read"
        /** TASK-1315: the seven dialog surfaces slice C tagged; value=the target token, entry=the action. */
        const val OP_DIALOG = "dialog"
        /** TASK-1315: the welcome tour step; value absent=read, next|skip=advance. */
        const val OP_TOUR = "tour"
        /** TASK-1316 slice 1: no extras; the last shared item's URI shape,
         *  from the debug-gated recording ShareUriShapeProbe keeps (see
         *  [shareUriShape] for the envelope and the privacy contract). */
        const val OP_SHARE_URI_SHAPE = "share_uri_shape"

        /** TASK-1125 AC1 spike: text_links' input cap beside the classifier's
         *  own, bounding the serialized reply under the binder limit (see
         *  the op body for the arithmetic). */
        internal const val TEXT_LINKS_INPUT_CAP = 8000

        /** TASK-1125 AC1 spike: the entity types text_links requests (the
         *  spike plan's list; TYPE_FLIGHT_NUMBER is the "flight" constant). */
        internal val LINK_ENTITY_TYPES = listOf(
            android.view.textclassifier.TextClassifier.TYPE_DATE,
            android.view.textclassifier.TextClassifier.TYPE_DATE_TIME,
            android.view.textclassifier.TextClassifier.TYPE_ADDRESS,
            android.view.textclassifier.TextClassifier.TYPE_PHONE,
            android.view.textclassifier.TextClassifier.TYPE_EMAIL,
            android.view.textclassifier.TextClassifier.TYPE_URL,
            android.view.textclassifier.TextClassifier.TYPE_FLIGHT_NUMBER,
        )

        /** search op rendered-row cap (full count rides beside it). */
        const val SEARCH_ROW_CAP = 20

        /**
         * log_read per-field cap: ~30 fields at 16K keeps the whole reply
         * far under the binder limit even on repetition-loop rows
         * (CLIPBOARD_TEXT_CAP's rationale, applied per field).
         */
        const val LOG_READ_FIELD_CAP = 16 * 1024

        /**
         * Single source of the planted-row marker: the log op writes it,
         * the log_delete sweep keys on it (parameterized into the DAO, so
         * the literal lives HERE only).
         */
        const val PLANTED_MARKER = "spi-planted"

        /**
         * Every op handle() dispatches; help() renders the array and the
         * usage line from this one list. The receiver's ops nav (TASK-486)
         * and voice_note_grant_open (TASK-826) are deliberately absent:
         * both are intercepted receiver-side before handle() runs, so they
         * live in the receiver's own table.
         */
        val OPS = listOf(OP_GET, OP_SET, OP_RECORDS, OP_RECORD_DELETE, OP_IDENTITY_CACHE, OP_IMPORT, OP_IMPORT_STATE, OP_IMPORT_CANCEL, OP_IMPORT_RETRY, OP_NOTIFY_MEMORY_ERROR, OP_CLIPBOARD, OP_NOTIFICATIONS, OP_RAM_TIER, OP_MODELS_STATE, OP_UNLOAD, OP_VOICE_NOTE_STATE, OP_MODEL_DOWNLOAD, OP_CLEAR_ORPHANED, OP_BUNDLE_EXPORT, OP_BUNDLE_IMPORT, OP_MODEL_PRESENT, OP_BACKUP_EXPORT, OP_BACKUP_IMPORT, OP_BACKUP_STATE, OP_SEARCH, OP_LOG, OP_LOG_READ, OP_LOG_DELETE, OP_VOICE_NOTE_WATERMARK_RESET, OP_VOICE_NOTE_SIMULATE, OP_NOTIFY_TEXT, OP_NOTIFY_ROW, OP_BUBBLE_SPIKE, OP_TINYASR_CRASH_SIM, OP_DECODE_PROBE, OP_DECODE_PROBE2, OP_DECODE_PROBE2_STATE, OP_SESSION_STATE, OP_SESSION_RESUME, OP_SESSION_PAUSE, OP_SESSION_CANCEL, OP_TRANSCRIBE_FILE, OP_RETRANSCRIBE, OP_ASK_PROBE, OP_AUTO_COPY_STATE, OP_RETIRED_MODEL_STATE, OP_RETIRED_MODEL_CHOOSE, OP_EMBED_FILE, OP_WORD_TAP, OP_PLAYBACK_TOGGLE, OP_PLAYBACK_STATE, OP_PLAYBACK_STOP, OP_BENCHMARK, OP_BENCHMARK_STATE, OP_BENCHMARK_CANCEL, OP_TEXT_LINKS, OP_ADDRESS_PROBE, OP_ADDRESS_PROBE_STATE, OP_TOAST_READ, OP_SHARE_URI_SHAPE, OP_DIALOG, OP_TOUR, OP_REVISION_PLANT, OP_REVISION_STATE, OP_HELP)
        /** clipboard op cap: keeps the result string far under the binder limit (TASK-506 class). */
        const val CLIPBOARD_TEXT_CAP = 64 * 1024

        /** TASK-1159 slice E: toast_read's cap. A defensive bound only: no
         *  toast in the app carries transcription text and every localized
         *  toast fits far under this. */
        internal const val TOAST_READ_CAP = 200

        /** Per-row string cap for large raw-JSON rows (binder rationale). */
        const val SPI_STRING_CAP = 64 * 1024

        /** notifications op per-item cap, same binder rationale; generous for a paged transcript. */
        const val NOTIFICATION_TEXT_CAP = 64 * 1024

        /** TASK-276: the single source is PunctuationPolicy.MODE_PREFS; the SPI only adds write-time strictness. */
        val PUNCTUATION_MODES = PunctuationPolicy.MODE_PREFS

        /** Persisted as the enum names (SettingsViewModel.saveThemePreference/Mode). */
        val THEME_TYPES = ThemeType.entries.map { it.name }
        val TEXT_SCALES = TextScale.entries.map { it.name }
        val THEME_MODES = ThemeMode.entries.map { it.name }
    }
}
