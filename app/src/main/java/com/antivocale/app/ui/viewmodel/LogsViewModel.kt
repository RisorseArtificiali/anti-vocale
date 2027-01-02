package com.antivocale.app.ui.viewmodel

import android.content.Context
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import com.antivocale.app.util.SubtitleFormatter
import com.antivocale.app.util.onFailureRethrowingCancel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import android.content.Intent
import android.net.Uri
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.antivocale.app.R
import com.antivocale.app.audio.AudioDurationPolicy
import com.antivocale.app.audio.AudioPreprocessor
import com.antivocale.app.audio.MemoryReadings
import com.antivocale.app.data.local.LogDao
import com.antivocale.app.data.local.TimedSegmentsConverter
import com.antivocale.app.data.HistoryRowEntityExtractionAdapter
import com.antivocale.app.data.local.LogEntity
import com.antivocale.app.entities.ExtractedEntity
import com.antivocale.app.entities.HistoryRowEntityExtraction
import java.time.ZoneId
import com.antivocale.app.data.local.toEntity
import com.antivocale.app.data.local.toLogEntry
import com.antivocale.app.data.ActiveModelRepository
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.VoiceNoteDuplicateGuard
import com.antivocale.app.data.TranscriptionCalibrator
import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.receiver.TaskerRequestReceiver
import com.antivocale.app.service.AudioRequestIntent
import com.antivocale.app.service.BubbleConversations
import com.antivocale.app.service.InferenceEnqueue
import com.antivocale.app.service.InferenceService
import com.antivocale.app.util.LocaleManager
import com.antivocale.app.util.SharedAudioHandler
import com.antivocale.app.util.ToastCompat
import com.antivocale.app.transcription.BackendRegistry
import com.antivocale.app.transcription.BuiltInBackendIds
import com.antivocale.app.transcription.TranscriptionBackendManager
import com.antivocale.app.transcription.TranscriptionOrchestrator
import com.antivocale.app.transcription.TranscriptFuzzySearch
import com.antivocale.app.transcription.TranscriptionLanguagePolicy
import com.antivocale.app.transcription.preCopyGateForSelectedBackend
import com.antivocale.app.transcription.variantAwareDisplayName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

data class LogEntry(
    val id: String = UUID.randomUUID().toString(),
    val timestamp: Long = System.currentTimeMillis(),
    val taskId: String,
    val type: Type,
    val status: Status,
    val prompt: String = "",
    val result: String = "",
    val errorMessage: String? = null,
    val durationMs: Long = 0,
    val filePath: String? = null,
    val audioDurationSeconds: Double = 0.0,
    val sourcePackageName: String? = null,
    val isPartial: Boolean = false,
    val failedChunkCount: Int = 0,
    /** Display name of the model that produced this transcription (GH #45; null on old rows). */
    val modelName: String? = null,
    /** TASK-736: the voice note's sender (null on old rows and unmatched shares). */
    val senderName: String? = null,
    /** TASK-276 AC3: raw ASR text pre-punctuation, when the pass changed it.
     *  WRITE-PATH ONLY (TASK-1132): excluded from every list projection (a
     *  marathon row's raw is multi-MB and rides the CursorWindow), so it is
     *  structurally null on the UI side; the expanded card's original block
     *  reads exclusively through [LogsViewModel.rawTranscriptFlow] (the
     *  store's sliced point read). */
    val rawTranscript: String? = null,
    /** TASK-121.4: the AI summary of a long transcript, when the pass produced one. */
    val summary: String? = null,
    /** TASK-494: stable token from the entity; rendered localized. */
    val summarySkipReason: String? = null,
    /** TASK-1058: stable token for why a run with speaker labels on
     *  delivered unlabeled text (SpeakerTimeline's SKIP_* tokens);
     *  rendered localized at the History caption. */
    val speakerSkipReason: String? = null,
    /** GH #92: JSON-serialized timed cues (raw passthrough; see
     *  TimedSegmentsConverter). WRITE-PATH ONLY (TASK-599): both list
     *  projections deliberately exclude this column, so it is structurally
     *  null on the UI side; reads go exclusively through
     *  LogsViewModel.speakerAnnotatedFlow / segmentsFlow (the parts seam's
     *  full-cues reads since TASK-1122 increment 2). Do NOT
     *  "fix" it by adding the column back (pinned heap-churn regression,
     *  LogDaoProjectionTest). */
    val segments: String? = null,
    /** TASK-570: structured failure diagnostics JSON (raw passthrough; see
     *  FailureContextJson); present on ERROR rows written since v9. */
    val failureContext: String? = null,
    /** TASK-512: JSON processing context (raw passthrough; see
     *  ProcessingContextConverter); present on SUCCESS rows since v10. */
    val processingContext: String? = null,
    /** GH #43: the superseded fast first-pass transcript (two-pass runs).
     *  WRITE-PATH ONLY (TASK-595): excluded from both list projections
     *  (it duplicates the transcript and rides every interim re-emit), so
     *  structurally null on the UI side; reads go exclusively through
     *  LogsViewModel.firstPassFlow (the store's sliced read since
     *  TASK-1132; the whole-column DAO query is gone). Do NOT add it back
     *  to the projections (pinned, LogDaoProjectionTest); the column-scoped
     *  write family (TASK-390/TASK-1130) keeps it out of every round-trip. */
    val firstPassTranscript: String? = null,
    /** TASK-546: backend-reported language (null on old rows and text entries). */
    val detectedLanguage: String? = null,
    /** TASK-546: the policy-resolved pin in force at transcription time. */
    val languagePin: String? = null,
    /** TASK-820: the auto-save outcome, persisted for EVERY save attempt
     *  (share and non-share origins alike; the notification only exists on
     *  shares). At most one of the three is non-null; all null = no save
     *  ran (pre-v14 rows, or the folder was not configured). */
    val savedFolderName: String? = null,
    val savedFileName: String? = null,
    val saveFailureReason: String? = null,
    /** TASK-842: the intake content hash (the interactive duplicate
     *  guard's key); null on every producer that predates the guard. */
    val contentHash: String? = null,
    /** TASK-909/904: the load retried on a sibling variant and succeeded;
     *  the History row carries the localized note. */
    val switchedToSibling: Boolean = false,
    /** TASK-1409 B2 (criterion 3): the run delivered through the engine
     *  fallback after this backend could not serve the note (the id names
     *  the backend that could not); the History row carries the localized
     *  note. Null on every ordinary row. */
    val engineFallbackFrom: String? = null,
    /** TASK-1040: when the ORIGINAL voice message was sent/recorded, when
     *  the source exposed an honest moment (see LogEntity's twin); null on
     *  rows whose source has none. TASK-1316: [originDayOnly] true means
     *  the value knows the day alone (see LogEntity's twin law). */
    val originTimestampMs: Long? = null,
    val originDayOnly: Boolean = false,
    /** TASK-1122 (GH #190): true when [result] is only the inline prefix of
     *  a spilled transcript (see LogEntity's twin). Display surfaces render
     *  the prefix by design; copy/share arms that need the whole text go
     *  through [fullTextOf]. */
    val resultInParts: Boolean = false,
    /** TASK-1122 increment 2: true when [segments] (the cues JSON) is only
     *  the inline prefix of a spilled cues payload (see LogEntity's twin).
     *  List/preview surfaces read the prefix by design; the full-cues
     *  consumers (the timed-format share arms, the word-tap chain, the
     *  annotated derivation) go through the seam's fullCues read. */
    val segmentsInParts: Boolean = false,
) {
    enum class Type { TEXT, AUDIO }

    /**
     * TASK-1037 (GH #190): PAUSED is a live-session row state (a
     * resumable run parked at a chunk boundary). Appended last so the
     * existing ordinals stay stable; statuses persist by name. Every
     * dispatch site renders it like PROCESSING for now; the distinct
     * paused icon, label and actions are phase 4.
     */
    enum class Status { QUEUED, PROCESSING, SUCCESS, ERROR, PAUSED }

    /** A final transcript (the collapsed preview and Share gate on it). */
    val hasCompletedResult: Boolean
        get() = hasCompletedResult(status, result)

    /**
     * TASK-711 (GH #123): a transcript exists and Copy delivers it, final or
     * interim (PROCESSING with text: mid-ASR progressive saves, or the
     * post-ASR summary tail). Interim copy matches exactly what the row
     * displays, which may be partial; the PROCESSING icon keeps the state
     * marked. Share and the collapsed preview stay on [hasCompletedResult].
     * ERROR rows are excluded by design even when they carry salvaged
     * text (TASK-568: the expanded card gives that text its own copy
     * affordance; the menu/swipe gates key on delivery, not salvage).
     */
    val hasCopyableResult: Boolean
        get() = hasCopyableResult(status, result)
}

/**
 * The Share-gate law over (status, text): a final, non-empty transcript.
 * TASK-1207: the reading surfaces (sheet/bubble) share this with the
 * History gates instead of re-expressing it inline; the text operand is
 * whatever rendered form the caller holds (raw result or the TASK-598
 * annotated transcript; the annotation preserves non-emptiness).
 */
fun hasCompletedResult(status: LogEntry.Status, text: String): Boolean =
    status == LogEntry.Status.SUCCESS && text.isNotEmpty()

/** The TASK-711 copy law over (status, text); see [LogEntry.hasCopyableResult]. */
fun hasCopyableResult(status: LogEntry.Status, text: String): Boolean =
    text.isNotEmpty() && (status == LogEntry.Status.SUCCESS ||
        status == LogEntry.Status.PROCESSING || status == LogEntry.Status.PAUSED)

/**
 * A partial-transcription state younger than this is treated as an IN-FLIGHT transcription
 * (progressive transcription re-saves it roughly every 5s), so the "was interrupted" recovery
 * dialog is suppressed to avoid a false alarm while a transcription is actively running (issue #11).
 * State older than this means the transcription stopped progressing (process likely died
 * mid-transcription) → a genuine interruption worth offering to recover.
 */
private const val RECOVERY_STALE_THRESHOLD_MS = 15_000L

@HiltViewModel
class LogsViewModel @Inject constructor(
    private val transcriptionBackendManager: TranscriptionBackendManager,
    private val logDao: LogDao,
    private val preferencesManager: PreferencesManager,
    private val backendRegistry: BackendRegistry,
    private val audioPreprocessor: AudioPreprocessor,
    private val transcriptionCalibrator: TranscriptionCalibrator,
    /** TASK-546 AC3: the offered-language derivation's reactive source (the
     *  Settings picker's owner; collected so the two pickers cannot drift). */
    private val activeModelRepository: ActiveModelRepository,
    @dagger.hilt.android.qualifiers.ApplicationContext private val appContext: Context,
    /** TASK-842 browse arm: the model-name derivation the rows stamp. */
    private val orchestrator: TranscriptionOrchestrator,
    /** TASK-842 browse arm: the duplicate lookup (shares the guard). */
    private val duplicateGuard: VoiceNoteDuplicateGuard,
    /** TASK-934: the staged-copy reclaims survive a ViewModel clear (a tap
     *  followed by leaving History must not cancel the delete; viewModelScope
     *  would), and TASK-1114's original-audio share must outlive its row.
     *  Tests omit this parameter; production gets @ApplicationScope. */
    @com.antivocale.app.di.ApplicationScope private val appScope: CoroutineScope = CoroutineScope(Dispatchers.IO),
    /** TASK-1122 (GH #190): the transcript-parts seam (the full-text
     *  consumers' one owner; see [fullTextOf]). */
    private val transcriptTextStore: com.antivocale.app.data.local.TranscriptTextStore,
    /** TASK-1147: every IO hop in this ViewModel (intake copy/hash, staged-
     *  copy reclaims, duration probe, full-text assembly). Production rides
     *  the [com.antivocale.app.di.IoDispatcher] binding; the default keeps
     *  direct test constructions on the real pool (the appScope contract two
     *  params above), and a suite that needs deterministic hops substitutes
     *  its own dispatcher. */
    @com.antivocale.app.di.IoDispatcher
    private val ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
    /** TASK-1335: the deferred orphan sweep the deletion arms arm. The
     *  nullable-with-default seam is the TestSpiOps fitFilterOn idiom: Hilt
     *  always injects the singleton, and a construction that does not
     *  care about arming simply skips it. */
    private val orphanSweeper: com.antivocale.app.data.StagedAudioOrphanSweeper? = null,
) : ViewModel() {
    companion object {
        private const val TAG = "LogsViewModel"

        /**
         * F1 error-notification id: fixed, inside the free headroom of the
         * reserved-range contract (2501..2999; see
         * ResultNotificationFactory's band table).
         */
        internal const val HISTORY_ERROR_NOTIFICATION_ID = 2501
    }

    /**
     * Review Y6: one lock around the duplicate-hit window only (set the
     * pending slot, await the dialog gate). Copy and hash run outside, so a
     * second pick's fresh files proceed while a first pick's dialog pends; a
     * second pick's duplicate queues here (FIFO), so the single-slot
     * [pendingBrowseDuplicate] can never be overwritten mid-dialog.
     */
    private val intakeMutex = Mutex()

    /**
     * Pending long-audio warning (TASK-432): non-null while the advisory dialog
     * is showing; [onConfirm] carries the deferred dispatch. Once per request,
     * never persisted.
     */
    data class LongAudioWarning(
        val durationMinutes: Int,
        val estimateMinutes: Long,
        val isRough: Boolean,
        val modelDisplayName: String,
        /** TASK-1042: the device's retention budget cannot hold the label
         *  timeline for this duration (the TASK-597/TASK-728 gate will drop
         *  labels partway); the dialog says so upfront. False when labels
         *  are disabled, the fit is fine, or the run never collects. */
        val speakerLabelsAtRisk: Boolean = false,
        val onConfirm: () -> Unit,
        /** Decline (TASK-934): reclaims what the arming side staged. The
         *  retranscribe arm passes null (its file is the row's original). */
        val onCancel: (() -> Unit)? = null,
    )

    private val _pendingLongAudioWarning = MutableStateFlow<LongAudioWarning?>(null)
    val pendingLongAudioWarning: StateFlow<LongAudioWarning?> = _pendingLongAudioWarning.asStateFlow()

    fun confirmLongAudioWarning() {
        val warning = _pendingLongAudioWarning.value ?: return
        _pendingLongAudioWarning.value = null
        warning.onConfirm()
    }

    fun cancelLongAudioWarning() {
        val warning = _pendingLongAudioWarning.value ?: return
        _pendingLongAudioWarning.value = null
        warning.onCancel?.invoke()
    }

    val logs: StateFlow<List<LogEntry>> = logDao.getAll()
        .map { entities -> entities.map { it.toLogEntry() } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    /**
     * TASK-911: the History search has two modes. LITERAL is the SQL LIKE
     * search (exact substring, TASK-613 escaping contract). SIMILAR scores
     * the same recent window with [TranscriptFuzzySearch] so a keyword the
     * recognizer mis-heard (gemination, vowel shift, voicing) still lands:
     * both DAO queries are the same recent-first LIMIT 500 over `result`,
     * so the fuzzy arm sees exactly the rows the literal one can.
     */
    enum class SearchMode { LITERAL, SIMILAR }

    private val _searchMode = MutableStateFlow(SearchMode.LITERAL)
    val searchMode: StateFlow<SearchMode> = _searchMode.asStateFlow()

    fun toggleSearchMode() {
        _searchMode.value =
            if (_searchMode.value == SearchMode.LITERAL) SearchMode.SIMILAR else SearchMode.LITERAL
    }

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    val filteredLogs: StateFlow<List<LogEntry>> =
        combine(_searchQuery, _searchMode) { query, mode -> query to mode }
            // Before flatMapLatest, so a keystroke storm neither starts the
            // DAO query nor the scoring pass (cancellation alone would only
            // cut them mid-flight). The blank arm skips the delay: debounce
            // defers first values too, and the default list must not flash
            // the no-results state on every fresh subscription.
            .debounce { if (it.first.isBlank()) 0L else 150L }
            .flatMapLatest { (query, mode) ->
                when {
                    query.isBlank() -> logDao.getAll()
                    mode == SearchMode.LITERAL -> logDao.searchAll(query)
                    // One scoring pass per row feeds both the filter and the
                    // best-first ranking (the shared scoreRanked helper, so
                    // the SPI search op cannot diverge from this ordering);
                    // Default because scoring 500 rows is real CPU and
                    // stateIn collects on the main thread.
                    else -> logDao.getAll()
                        // TASK-1122 (GH #190): the scorer's source is the
                        // assembled full text (a spilled row's list field
                        // is the prefix; scoring it would drift from the
                        // pre-parts golden for exactly the rows that
                        // spill). The store's reassembledRows is the ONE
                        // shared shape; the SPI search oracle rides it too,
                        // so the pinned one-ranking contract holds.
                        .map { rows -> transcriptTextStore.reassembledRows(rows) }
                        .map { rows ->
                            TranscriptFuzzySearch.scoreRanked(rows, query) { it.result }.map { it.second }
                        }
                        .flowOn(Dispatchers.Default)
                }
            }.map { entities -> entities.map { it.toLogEntry() } }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * The currently active transcription entry (PROCESSING, falling back to QUEUED).
     * Prioritises entries that already have interim text from progressive transcription.
     * Used by the PiP view to efficiently observe only the relevant entry.
     */
    val activeTranscription: StateFlow<LogEntry?> = logs.map { logList ->
        logList.firstOrNull { (it.status == LogEntry.Status.PROCESSING || it.status == LogEntry.Status.PAUSED) && it.result.isNotEmpty() }
            ?: logList.firstOrNull { it.status == LogEntry.Status.PROCESSING || it.status == LogEntry.Status.QUEUED || it.status == LogEntry.Status.PAUSED }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /**
     * TASK-1037 phase 4: the task id owning the live, pausable session
     * stint (the orchestrator's tracker; the serial queue means at most
     * one). History shows the Pause action on exactly that row; null
     * while nothing long-form runs, so short transcriptions never offer
     * a dead button.
     */
    val pausableTaskId: StateFlow<String?> = orchestrator.activeSessionTaskIdFlow

    private val _interruptedTranscription = MutableStateFlow<String?>(null)
    val interruptedTranscription: StateFlow<String?> = _interruptedTranscription.asStateFlow()

    init {
        // TASK-1315: the dialog SPI bridge's LogsViewModel-side handles
        // (long-audio advisory, browse intake, browse-arm duplicate,
        // clear-history confirm). Wire here, unwire in onCleared: the
        // ExternalImportSpiBridge story. TASK-1338: the whole wiring sits
        // in one BuildConfig.DEBUG gate (the ShareReceiverActivity form),
        // so release carries no bridge reference at all and R8 strips
        // the object. The replies carry STRUCTURAL state only, never
        // transcript text.
        if (com.antivocale.app.BuildConfig.DEBUG) {
            com.antivocale.app.testing.DialogSpiBridge.wireLogs(this)
            com.antivocale.app.testing.DialogSpiBridge.longAudio = {
                pendingLongAudioWarning.value?.let { w ->
                    org.json.JSONObject()
                        .put("open", true)
                        .put("durationMinutes", w.durationMinutes)
                        .put("estimateMinutes", w.estimateMinutes)
                        .put("isRough", w.isRough)
                        .put("speakerLabelsAtRisk", w.speakerLabelsAtRisk)
                } ?: org.json.JSONObject().put("open", false)
            }
            com.antivocale.app.testing.DialogSpiBridge.confirmLongAudio = {
                if (pendingLongAudioWarning.value != null) {
                    confirmLongAudioWarning(); true
                } else false
            }
            com.antivocale.app.testing.DialogSpiBridge.cancelLongAudio = {
                if (pendingLongAudioWarning.value != null) {
                    cancelLongAudioWarning(); true
                } else false
            }
            com.antivocale.app.testing.DialogSpiBridge.browseIntake = { context, path ->
                // The browse FAB's own intake on a staged file: copy, hash and
                // the duration/duplicate gates run exactly as on a pick, so the
                // gated dialogs appear honestly.
                transcribeLocalFiles(context, listOf(android.net.Uri.fromFile(java.io.File(path))))
            }
            com.antivocale.app.testing.DialogSpiBridge.browseDuplicate = {
                pendingBrowseDuplicate.value?.let { p ->
                    org.json.JSONObject()
                        .put("open", true)
                        .put("existingTaskId", p.existingTaskId)
                        .put("modelName", p.modelName)
                } ?: org.json.JSONObject().put("open", false)
            }
            com.antivocale.app.testing.DialogSpiBridge.openBrowseDuplicate = {
                val pending = pendingBrowseDuplicate.value
                if (pending == null) false else { onBrowseDuplicateOpen(pending); true }
            }
            com.antivocale.app.testing.DialogSpiBridge.reprocessBrowseDuplicate = {
                val pending = pendingBrowseDuplicate.value
                if (pending == null) false else { reprocessPendingBrowseDuplicate(pending); true }
            }
            com.antivocale.app.testing.DialogSpiBridge.clearHistory = {
                org.json.JSONObject().put("open", _clearHistoryDialogOpen.value)
            }
            com.antivocale.app.testing.DialogSpiBridge.openClearHistory = {
                openClearHistoryDialog(); true
            }
            com.antivocale.app.testing.DialogSpiBridge.confirmClearHistory = {
                if (_clearHistoryDialogOpen.value) { confirmClearHistoryDialog(); true } else false
            }
            com.antivocale.app.testing.DialogSpiBridge.cancelClearHistory = {
                val was = _clearHistoryDialogOpen.value
                cancelClearHistoryDialog(); was
            }
            com.antivocale.app.testing.DialogSpiBridge.shareFormat = {
                _shareFormatTarget.value?.let {
                    org.json.JSONObject().put("open", true).put("taskId", it)
                } ?: org.json.JSONObject().put("open", false)
            }
            com.antivocale.app.testing.DialogSpiBridge.openShareFormat = { taskId ->
                // TASK-1315 review F1: the ellipsis-share control the picker
                // hangs off exists only with the setting on, and the row must
                // be in the list History can render. Row existence is probed
                // on the DAO (navHistoryError's own window), never on
                // `logs.value`: that snapshot is WhileSubscribed-conflated and
                // freezes when the History tab is not collected, so a wiped or
                // background-staged row would flip the answer. The expansion
                // rides nav's own highlight channel, so the dialog composes
                // now instead of arming a target that pops up later. The
                // blocking reads are the bridge contract: this handle runs
                // only on the SPI's Dispatchers.IO lane, never the main thread.
                if (runBlocking {
                        logDao.existsInRecentHistoryWindow(taskId) &&
                            preferencesManager.advancedShareFormats.first()
                    }
                ) {
                    openShareFormatPicker(taskId)
                    highlightLogEntry(taskId)
                    true
                } else false
            }
            com.antivocale.app.testing.DialogSpiBridge.cancelShareFormat = {
                val was = _shareFormatTarget.value != null
                cancelShareFormatPicker(); was
            }
            com.antivocale.app.testing.DialogSpiBridge.voices = {
                _voicesTarget.value?.let {
                    org.json.JSONObject().put("open", true).put("taskId", it)
                } ?: org.json.JSONObject().put("open", false)
            }
            com.antivocale.app.testing.DialogSpiBridge.openVoices = { taskId ->
                // TASK-1315 review F1, the voices twin: the chip gates on the
                // row's annotated rendering (speaker-labeled cues), the row
                // must be in the DAO's recent window (not the conflated
                // `logs.value` snapshot, the share-format twin's reasoning),
                // and the dialog composes only on the expanded row; the
                // expansion rides the highlight channel like the format picker
                // above, and the blocking reads stay on the SPI's IO lane.
                if (runBlocking {
                        logDao.existsInRecentHistoryWindow(taskId) && rowSpeakerAnnotated(taskId)
                    }
                ) {
                    openVoicesPicker(taskId)
                    highlightLogEntry(taskId)
                    true
                } else false
            }
            com.antivocale.app.testing.DialogSpiBridge.cancelVoices = {
                val was = _voicesTarget.value != null
                cancelVoicesPicker(); was
            }
        }
    }

    override fun onCleared() {
        if (com.antivocale.app.BuildConfig.DEBUG) {
            com.antivocale.app.testing.DialogSpiBridge.unwireLogs(this)
        }
        super.onCleared()
    }

    init {
        // TASK-650 F5: keep the signature snapshot live while the History
        // tab is subscribed so its non-suspend copy/share helpers sign with
        // the current preference state.
        viewModelScope.launch {
            combine(
                preferencesManager.signatureEnabled,
                preferencesManager.signatureText,
                preferencesManager.signaturePosition,
            ) { enabled, text, position ->
                com.antivocale.app.util.TranscriptSignature.Spec(
                    text = if (enabled) text else "",
                    position = position,
                )
            }.collect { com.antivocale.app.util.TranscriptSignature.lastResolved = it }
        }

        viewModelScope.launch {
            // TASK-1133 review: runCatching, because a sick disk makes the
            // Room read throw (CorruptionRecoveringOpenHelperFactory
            // rethrows its second failure by policy) and an uncaught
            // exception here would crash at every History open; no offer
            // beats a crash loop.
            runCatching {
                // Gate on staleness FIRST (issue #11): a fresh partial state
                // means a transcription is still in flight (the tick
                // refreshes every ~5s), and reading the timestamp alone
                // skips the multi-MB seed join the fresh case never uses.
                val timestamp = preferencesManager.partialTranscriptionTimestamp.first()
                if (timestamp == null) return@runCatching
                val ageMs = System.currentTimeMillis() - timestamp
                if (ageMs < RECOVERY_STALE_THRESHOLD_MS) {
                    // Fresh: leave the state; the orchestrator's terminal
                    // clear wipes it on completion, or a later init
                    // re-evaluates it as stale.
                    return@runCatching
                }
                // Stale, so the offer path: the seed text lives in the parts
                // store; the preferences flow stays as the LEGACY fallback
                // (a seed armed by a pre-store build still reads there).
                val text = transcriptTextStore.seedText()
                    ?: preferencesManager.partialTranscriptionText.first()
                    ?: return@runCatching
                _interruptedTranscription.value = text
                // Both surfaces, store first (the clear's torn ordering
                // rule); clearing the prefs alone would leave the store's
                // seed re-offering at every init.
                transcriptTextStore.clearSeed()
                preferencesManager.clearPartialTranscriptionState()
            }.onFailureRethrowingCancel()
        }
    }

    fun dismissInterruptedTranscription() {
        _interruptedTranscription.value = null
    }

    fun addLog(entry: LogEntry) {
        viewModelScope.launch {
            logDao.insert(entry.toEntity())
        }
    }

    /**
     * TASK-500: user-facing errors on the History snackbar (browse FAB
     * failures, and the guarded FGS starts below), as EVENTS: a StateFlow
     * would conflate an identical consecutive error into silence while the
     * first snackbar is still showing.
     */
    private val _historyError = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val historyError: kotlinx.coroutines.flow.SharedFlow<String> = _historyError

    /**
     * F1 (code review): with no History tab composed (Crossfade disposes it)
     * or the app backgrounded, a SharedFlow event reaches nobody and the
     * failure would evaporate. When nobody is listening, the message rides
     * a notification instead; the snackbar path stays for the common case.
     */
    private fun reportHistoryError(message: String) {
        if (_historyError.subscriptionCount.value > 0) {
            _historyError.tryEmit(message)
        } else {
            postHistoryErrorNotification(message)
        }
    }

    /** Review Y5: one owner of the not-added wording; every browse-intake
     *  failure arm reports through here. */
    private fun reportFailedToProcess(localizedContext: Context) {
        reportHistoryError(localizedContext.getString(R.string.failed_to_process_audio))
    }

    private fun postHistoryErrorNotification(message: String) {
        // Sibling parity (code review): the result channel like the share
        // error path, a contentIntent opening the app, NOT the Tasker
        // fallback channel (a user silencing that channel would lose these).
        val nm = appContext.getSystemService(android.app.NotificationManager::class.java)
        com.antivocale.app.util.AppNotificationChannel.TRANSCRIPTION_RESULT.create(appContext)
        val contentIntent = android.app.PendingIntent.getActivity(
            appContext, 0,
            android.content.Intent(appContext, com.antivocale.app.MainActivity::class.java),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = androidx.core.app.NotificationCompat.Builder(
            appContext, com.antivocale.app.util.AppNotificationChannel.TRANSCRIPTION_RESULT.id
        )
            .setContentTitle(appContext.getString(com.antivocale.app.R.string.app_name))
            .setContentText(message)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .build()
        nm.notify(HISTORY_ERROR_NOTIFICATION_ID, notification)
    }

    /**
     * TASK-927 review V1: the multi pick's sequential intake. File N+1's
     * intake starts only after file N resolves (answered dialog or clean
     * enqueue), so the single-slot [pendingBrowseDuplicate] state can never
     * be overwritten mid-batch: the overwritten file used to lose its dialog
     * silently and never enqueue. Review Y6: a second pick's fresh files
     * (copy, hash, clean enqueue) proceed while a first pick's dialog pends;
     * only its duplicate files queue on [transcribeLocalFile]'s intake lock,
     * so the single-slot pending state is never overwritten mid-dialog. A
     * failure in one file's intake is reported and does
     * not skip the remaining files (review W4: a Throwable here used to be
     * Log.e-only, a dropped file the user never heard about).
     */
    fun transcribeLocalFiles(context: Context, uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            // Review Y5: the in-app locale is per batch, not per file; user-
            // facing strings resolve through it because on API 26-32
            // setApplicationLocales reaches Activity contexts only, so raw
            // applicationContext.getString would ignore a pinned app language
            // (code-review finding 4 on the browse flow).
            val localizedContext = LocaleManager.updateContextLocale(
                context.applicationContext)
            for (uri in uris) {
                try {
                    transcribeLocalFile(uri, localizedContext)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.e(TAG, "Browse intake failed for $uri", t)
                    reportFailedToProcess(localizedContext)
                }
            }
        }
    }

    /**
     * TASK-500: the History browse FAB. Copies the picked file through the
     * SAME shared-audio path as the share receiver (format-agnostic copy,
     * free-space pre-copy check, app-storage copy) and enqueues it on the
     * inference service with source "browse": not a share request, so no
     * share-back affordances, exactly like a Tasker-initiated local file.
     * Suspending: on a duplicate hit it waits for the open-or-reprocess
     * dialog to resolve (review V1), holding the intake lock only across
     * that gate (review Y6). Private so [transcribeLocalFiles] stays the
     * only door: the locale-correctness contract rides on its per-batch
     * [localizedContext] resolution (review Y5).
     */
    private suspend fun transcribeLocalFile(
        uri: Uri,
        localizedContext: Context,
    ) {
        // The applicationContext, never the Activity: the copy is blocking IO
        // with no suspension points, so the coroutine can outlive the
        // Activity's teardown, and nothing here needs the Activity.
        val appContext = localizedContext.applicationContext
        withContext(ioDispatcher) {
            // copyToAppStorage never throws: every path lands in a
            // CopyResult variant (the FGS start below is the throwing step).
            // TASK-1129: the gate rides the SELECTED backend (the one the
            // orchestrator resolves for the override-less enqueue below).
            val result = SharedAudioHandler.copyToAppStorage(
                appContext, uri,
                preCopyGate = transcriptionBackendManager.preCopyGateForSelectedBackend(
                    backendRegistry, preferencesManager),
            )
            val localPath = when (result) {
                is SharedAudioHandler.CopyResult.Success -> result.path
                // Every failure variant carries its own localized message
                // (single definition next to the sealed class).
                else -> {
                    reportHistoryError(result.userMessage(localizedContext))
                    return@withContext
                }
            }

            // TASK-842 browse arm: hash once (IO, size-capped by the
            // guard), then the ONE-owner lookup. On a hit the
            // open-or-reprocess dialog owns the request; reprocess resumes
            // the normal flow. The closure captures only the hash, never
            // the hit's row (the transcript text must not linger in the
            // pending state).
            val contentHash = duplicateGuard.hashOnIo(localPath)
            // TASK-1040: the provider's last-modified, read while the URI
            // grant is held (null when the provider exposes none).
            val originTimestampMs =
                com.antivocale.app.util.SourceTimestamps.lastModifiedOrNull(appContext, uri)
            if (contentHash != null) {
                val hit = duplicateGuard.lookup(appContext, orchestrator, contentHash)
                if (hit != null) {
                    // Review Y6: only this window holds the intake lock (set
                    // the pending slot, await the gate); the copy and the hash
                    // above ran outside it, so a second batch's fresh files
                    // proceed while this dialog pends and its duplicates queue
                    // here, keeping the single slot overwrite-free.
                    intakeMutex.withLock {
                        val dialogResolved = CompletableDeferred<Unit>()
                        _pendingBrowseDuplicate.value = PendingBrowseDuplicate(
                            existingTaskId = hit.existingTaskId,
                            modelName = hit.modelName,
                            localPath = localPath,
                            continueRequest = {
                                continueBrowseIntake(
                                    appContext, localPath, localizedContext, contentHash,
                                    originTimestampMs)
                            },
                            resolved = dialogResolved,
                        )
                        // Review V1: hold this intake's slot until the dialog
                        // resolves; both arms (Open, Reprocess) reach the
                        // gate through [dismissPending], which clears the
                        // slot BEFORE completing it (the TASK-1147 ordering
                        // contract). Round-3 review: the dialog is app STATE, not a
                        // composition: it re-presents on every History
                        // recomposition (rotation included), so leaving the
                        // tab parks this batch until the user returns and
                        // answers it. No timer (it cancelled dialogs a slow
                        // reader was still using) and no disposal hook (an
                        // activity recreation for a config change MainActivity
                        // does not handle would cancel a live dialog and
                        // report a file that never failed).
                        dialogResolved.await()
                    }
                    return@withContext
                }
            }

            continueBrowseIntake(appContext, localPath, localizedContext, contentHash,
                originTimestampMs)
        }
    }

    /**
     * TASK-842 browse arm: a duplicate hit at browse intake, held for the
     * History tab's dialog. [continueRequest] resumes the intake past the
     * guard (the reprocess arm); [existingTaskId] names the row to open;
     * [localPath] is the staged copy, which the Open arm must reclaim
     * (TASK-934: it enqueues nothing, so nothing else consumes it).
     */
    data class PendingBrowseDuplicate(
        val existingTaskId: String,
        /** The matched run's model, for the dialog copy. */
        val modelName: String,
        /** The staged copy in shared_audio; deleted by the Open arm. */
        val localPath: String,
        val continueRequest: () -> Unit,
        /** Completes when either dialog arm runs; the multi-pick intake
         *  loop awaits it before starting the next file (review V1). */
        val resolved: CompletableDeferred<Unit> = CompletableDeferred(),
    )

    private val _pendingBrowseDuplicate =
        MutableStateFlow<PendingBrowseDuplicate?>(null)

    /** Non-null while the open-or-reprocess dialog should show. */
    val pendingBrowseDuplicate: StateFlow<PendingBrowseDuplicate?> =
        _pendingBrowseDuplicate.asStateFlow()

    /** The plain dismissal, no arm: the seam the batch-serialization tests
     *  drive (the product's dialog always resolves through Open or
     *  Reprocess). NOT a product cancel path: it neither enqueues nor
     *  reclaims, so a production caller would silently drop the pending
     *  pick and orphan its staged copy until the 24h sweep. */
    @androidx.annotation.VisibleForTesting
    fun clearPendingBrowseDuplicate() {
        dismissPending()
    }

    /**
     * TASK-934: the dialog's Open arm (and its dismiss-outside alias). The
     * pick enqueues nothing, so the staged copy in shared_audio has no
     * consumer; delete it now instead of parking it until the 24h sweep.
     * The reprocess arm keeps the file (its enqueue consumes it) and goes
     * through [reprocessPendingBrowseDuplicate] instead.
     */
    fun onBrowseDuplicateOpen(pending: PendingBrowseDuplicate) {
        // Highlight even when the slot was already consumed (a stale tap or
        // a recomposition racing a clear must still navigate, review F4):
        // identity-guarded so a stale tap cannot dismiss a QUEUED file's
        // dialog and reclaim its staged copy.
        dismissPending(pending)?.let { dismissed ->
            appScope.launch(ioDispatcher) {
                SharedAudioHandler.deleteStagedCopy(dismissed.localPath)
            }
        }
        highlightLogEntry(pending.existingTaskId)
    }

    /** The dialog's Reprocess arm: the request resumes only when THIS
     *  dialog still owns the slot, so a double tap enqueues once and a
     *  stale tap after a queued duplicate took the slot no-ops instead of
     *  dismissing that queued file's dialog (TASK-1147, fable review). */
    fun reprocessPendingBrowseDuplicate(pending: PendingBrowseDuplicate) {
        if (dismissPending(pending) != null) pending.continueRequest()
    }

    /**
     * The ONE dismissal transition (TASK-1147). Ordering contract: the slot
     * clears BEFORE the gate completes, which is correct under ANY
     * resumption order. The pre-1147 complete-first order let the next
     * file's intake (resumed by the completion) emit its own pending state
     * inside the complete-to-null window on a resumption that runs before
     * the null write, and the trailing null clobbered it: the queued
     * file's dialog vanished with its intake parked forever; on the real
     * pool the same window opens whenever the dismissing thread is
     * preempted between the two statements. Identity-guarded through
     * [MutableStateFlow.compareAndSet] so only the dialog that owns the
     * slot can dismiss it (and completes the gate only when the CAS wins).
     * The serialization the gate leans on is the completion itself (review
     * V1), which every dismissal path reaches through here. Returns the
     * dismissed state for the arms' side effects.
     */
    private fun dismissPending(expected: PendingBrowseDuplicate? = null): PendingBrowseDuplicate? {
        val current = _pendingBrowseDuplicate.value ?: return null
        if (expected != null && current !== expected) return null
        if (!_pendingBrowseDuplicate.compareAndSet(current, null)) return null
        current.resolved.complete(Unit)
        return current
    }

    /** The browse intake past the duplicate guard (both the no-hit path and
     *  the dialog's reprocess arm land here). */
    private fun continueBrowseIntake(
        appContext: Context,
        localPath: String,
        localizedContext: Context,
        contentHash: String?,
        originTimestampMs: Long? = null,
    ) {
        viewModelScope.launch(ioDispatcher) {
            // F5: the shared probe+offer; when a choice prompt is posted it
            // owns the request and this flow ends here.
            if (com.antivocale.app.receiver.SubtitleChoice.offerIfTracks(
                    appContext, UUID.randomUUID().toString(), localPath,
                    source = InferenceService.SOURCE_BROWSE,
                    sourcePackage = null,
                    backendOverride = null,
                    contentHash = contentHash,
                    originTimestampMs = originTimestampMs)) {
                return@launch
            }

            // F3: the long-audio advisory shared with the retranscribe
            // flow (TASK-432); above threshold the SAME dialog confirms
            // before hours of compute can start.
            // TASK-1137 review: the SELECTED preference leads (the
            // TASK-873 one-identity rule: the enqueue below with no
            // override runs the file on the selected backend, and the
            // resident id lags a just-made switch); the resident id only
            // covers a flow that never persisted a selection. The old
            // resident-first precedence judged with the PREVIOUS backend's
            // ceiling right after a switch (device-verified 2026-09-13 for
            // the null-id half: it fell to the whole-file ceiling and
            // skipped the advisory entirely).
            longAudioGate(
                preferencesManager.transcriptionBackend.first()
                    ?: transcriptionBackendManager.activeBackendId.value,
                localPath,
                localizedContext,
                proceed = {
                    enqueueBrowse(appContext, localPath, localizedContext, contentHash,
                        originTimestampMs) },
                // TASK-934: declining the advisory orphans the staged copy
                // (nothing enqueues), so the browse arm reclaims it. A
                // displaced earlier advisory chains its own reclaim (its
                // dialog never showed).
                onDecline = {
                    appScope.launch(ioDispatcher) {
                        SharedAudioHandler.deleteStagedCopy(localPath)
                    }
                },
            )
        }
    }

    /**
     * TASK-432 long-audio gate, shared by retranscribe and browse (F-batch
     * reuse finding; the two inline copies had drifted on probe-failure
     * stance). Duration probe fails OPEN (0s, no advisory): the whole-file
     * arm's ceilings inside preprocessing still protect that path, and the
     * streaming path needs none (chunked decode, no duration refusal since
     * TASK-1122 increment 4).
     */
    private suspend fun longAudioGate(
        backendId: String?,
        filePath: String,
        context: Context,
        proceed: () -> Unit,
        onDecline: (() -> Unit)? = null,
    ) {
        // Off-main ALWAYS: callers arrive on either dispatcher and the probe
        // is a container parse (code-review: the extraction had dropped the
        // retranscribe path's withContext(IO) wrapper).
        val duration = withContext(ioDispatcher) {
            runCatching { audioPreprocessor.getAudioDuration(filePath) }.getOrDefault(0.0)
        }
        val descriptor = backendId?.let { backendRegistry.byBackendId(it) }
        val modelPath = descriptor?.modelPathFlow(preferencesManager)?.first()
        // TASK-873: the llm row keys on the SELECTED model path (read above
        // for the calibrator), so the dialog predicts the run the user is
        // about to start, not the engine that happens to be resident.
        val decodePath = backendId
            ?.let { transcriptionBackendManager.gateInputsFor(it, modelPath) }
            ?.decodePath(preferencesManager.vadEnabled.first())
            ?: AudioDurationPolicy.DecodePath.WHOLE_FILE_PCM
        // TASK-681: an offload run never decodes on the phone, so the
        // RAM-derived ceilings do not apply; the honest bound is the
        // backend's wall-clock budget over the server throughput
        // (budget-seconds x rtf audio-seconds).
        val ceiling = if (backendId != null && BuiltInBackendIds.isRemoteOmnivoice(backendId)) {
            (com.antivocale.app.transcription.RemoteOmnivoiceBackend.WALL_CLOCK_BUDGET_MS / 1000L) *
                (descriptor?.rtfEstimate?.toLong() ?: 1L)
        } else {
            AudioDurationPolicy.ceilingSeconds(
                decodePath, MemoryReadings.availableRamBytes(context), MemoryReadings.maxHeapBytes())
        }
        val profile = backendId?.let { transcriptionCalibrator.getEstimate(it, modelPath ?: "") }
        val calibrated = profile?.hasEstimate == true
        val estimate = AudioDurationPolicy.resolveEstimateMsPerSec(
            profile?.msPerSecondOfAudio, calibrated, descriptor?.rtfEstimate ?: 1f)
        val decision = AudioDurationPolicy.warnDecision(
            duration.toLong(), ceiling, estimate, dialogCapable = true, calibrated = calibrated)
        if (!decision.showDialog) {
            proceed()
            return
        }
        // TASK-1042: mirror the TASK-597 pipeline gate upfront, with the
        // SAME predicate the pipeline uses: duration above
        // ceilingSeconds(WHOLE_FILE_PCM) (the retention budget divided by
        // the 3 PCM peak copies, 600s floor). A hand-rolled
        // budget-vs-timeline product would be 3x more permissive and warn
        // too late on small-heap devices (review finding 1). The
        // pipeline's own runtime guard stays the single enforcement.
        val speakerLabelsAtRisk =
            preferencesManager.speakerLabelsEnabled.first() &&
                duration > 0 &&
                duration.toLong() > AudioDurationPolicy.ceilingSeconds(
                    AudioDurationPolicy.DecodePath.WHOLE_FILE_PCM,
                    MemoryReadings.availableRamBytes(context),
                    MemoryReadings.maxHeapBytes())
        val previous = _pendingLongAudioWarning.value
        val declineChain: (() -> Unit)? = onDecline?.let { decline ->
            {
                previous?.onCancel?.invoke()
                decline()
            }
        }
        _pendingLongAudioWarning.value = LongAudioWarning(
            durationMinutes = decision.durationMinutes.toInt(),
            estimateMinutes = decision.estimateMinutes,
            speakerLabelsAtRisk = speakerLabelsAtRisk,
            isRough = decision.isRough,
            modelDisplayName = backendId?.let { displayNameFor(it, context) } ?: "",
            onConfirm = {
                previous?.onConfirm?.invoke()
                proceed()
            },
            onCancel = declineChain,
        )
    }

    /** The browse enqueue, shared by the direct and the warn-confirmed paths. */
    private fun enqueueBrowse(
        appContext: Context,
        localPath: String,
        localizedContext: Context,
        contentHash: String? = null,
        originTimestampMs: Long? = null,
    ) {
        val intent = AudioRequestIntent.make(
            appContext, InferenceService.SOURCE_BROWSE,
            UUID.randomUUID().toString(), localPath,
            contentHash = contentHash,
            originTimestampMs = originTimestampMs)
        // F2: the unified enqueue owns the API 31+ restriction handling;
        // a restricted start posts the trampoline notification that
        // preserves the request instead of dropping it.
        when (InferenceEnqueue.start(appContext, intent)) {
            InferenceEnqueue.Outcome.Started,
            InferenceEnqueue.Outcome.FallbackNotificationPosted -> Unit
            is InferenceEnqueue.Outcome.Failed ->
                reportFailedToProcess(localizedContext)
        }
    }

    /** TASK-1114 (GH #194): share a row's original audio. Rides the app
     *  scope, not viewModelScope: the chooser dispatch must outlive the row
     *  that launched it (leaving History mid-share must not cancel it). */
    fun shareOriginalAudio(path: String?) =
        SharedAudioHandler.shareOriginalAudio(appScope, appContext, path)

    fun deleteLog(id: String) {
        evictRow(id)
        viewModelScope.launch {
            val entity = logDao.getById(id)
            val deleted = logDao.deleteByIdWithParts(id)
            entity?.let {
                // TASK-1037 phase 4 review: a PAUSED row's session must not
                // outlive its row (the paused notification would stay posted
                // with nothing behind it). TASK-1204 cleanup: one row means
                // one shortcut; no live-set rebuild (the error containment
                // lives in the removal itself).
                orchestrator.discardSession(it.taskId, appContext)
                BubbleConversations.removeForTask(appContext, it.taskId)
            }
            // TASK-1335: NO unlink at deletion time (the premortem's Undo,
            // in-flight-work and owners-without-a-row stories); the arm
            // fires only when a row actually went, so a double tap on an
            // already-deleted row parks nothing. The deferred sweep decides
            // after the grace, with the full ownership checks. The arm
            // lands on the application scope (the shareOriginalAudio
            // pattern above): leaving History must not cancel an arm for a
            // row that is already gone.
            if (deleted > 0) {
                appScope.launch(ioDispatcher) {
                    orphanSweeper?.scheduleAfterRowDeletion()
                }
            }
        }
    }

    /**
     * TASK-1315: the History clear-all confirm's open state, hoisted here
     * from the tab's composable-local `remember` so the debug SPI can
     * open, confirm and cancel the dialog (the maintainer decision that
     * reopened TASK-1159's slice C reduction). The rendering reads this
     * flow instead of a local boolean: identical dialog, identical user
     * experience, release included.
     */
    private val _clearHistoryDialogOpen = MutableStateFlow(false)
    val clearHistoryDialogOpen: StateFlow<Boolean> = _clearHistoryDialogOpen.asStateFlow()

    /** Raises the clear-all confirm (the header sweep button's own write). */
    fun openClearHistoryDialog() {
        _clearHistoryDialogOpen.value = true
    }

    /** The Cancel and outside-tap arm. */
    fun cancelClearHistoryDialog() {
        _clearHistoryDialogOpen.value = false
    }

    /** The Confirm button's own call: the SAME clearLogs the button runs. */
    fun confirmClearHistoryDialog() {
        _clearHistoryDialogOpen.value = false
        clearLogs()
    }

    /**
     * TASK-1315: which expanded History row's advanced share-format picker
     * is open: the row's taskId, null = closed. Hoisted from the row's
     * composable-local remember (one row open at a time, exactly what the
     * per-row boolean could express) so the debug SPI can open and cancel
     * the picker; the pick dispatch itself registers from the dialog
     * composition while open (its closure carries the row context).
     */
    private val _shareFormatTarget = MutableStateFlow<String?>(null)
    val shareFormatTarget: StateFlow<String?> = _shareFormatTarget.asStateFlow()

    fun openShareFormatPicker(taskId: String) {
        _shareFormatTarget.value = taskId
    }

    fun cancelShareFormatPicker() {
        _shareFormatTarget.value = null
    }

    /** The voices count picker's twin, same shape. */
    private val _voicesTarget = MutableStateFlow<String?>(null)
    val voicesTarget: StateFlow<String?> = _voicesTarget.asStateFlow()

    fun openVoicesPicker(taskId: String) {
        _voicesTarget.value = taskId
    }

    fun cancelVoicesPicker() {
        _voicesTarget.value = null
    }

    /**
     * TASK-1315 review F1: the VoicesChip's own gate signal, read through
     * the shared [annotatedRendering] derivation; a row without labels
     * cannot host the dialog, so the open refuses instead of arming a
     * dead target. Suspend because the parts-seam reads are: the caller
     * wraps it on the SPI's Dispatchers.IO lane, never the main thread.
     */
    private suspend fun rowSpeakerAnnotated(taskId: String): Boolean =
        annotatedRendering(
            transcriptTextStore.fullCuesOf(taskId),
            transcriptTextStore.fullTextOf(taskId)) != null

    fun clearLogs() {
        // TASK-662 review: the query must not survive the history it searched;
        // a forgotten active query on an empty list would hand the next
        // arrival a no-results view with a stale query in the field. The
        // mode reset rides in applySearchQuery (TASK-911).
        applySearchQuery("")
        clearRowFlows()
        viewModelScope.launch {
            logDao.deleteAllWithParts()
            // TASK-1037 phase 4 review: the wipe takes the sessions too.
            orchestrator.discardAllSessions(appContext)
            // TASK-1204 cleanup: the wipe's own arm (the removal's
            // runCatching owns the containment).
            BubbleConversations.removeAllOurs(appContext)
        }
        // TASK-1335: the wipe arms the same deferred sweep; a queued
        // batch's files stay held by the service's own exemption (c). The
        // arm rides the application scope like deleteLog's: a mid-wipe
        // cancellation must not leave the wiped rows' files unaccounted.
        appScope.launch(ioDispatcher) {
            orphanSweeper?.scheduleAfterRowDeletion()
        }
    }

    fun logRequest(
        taskId: String,
        type: LogEntry.Type,
        prompt: String,
        filePath: String? = null,
        audioDurationSeconds: Double = 0.0,
        sourcePackageName: String? = null
    ) {
        addLog(
            LogEntry(
                taskId = taskId,
                type = type,
                status = LogEntry.Status.PROCESSING,
                prompt = prompt,
                filePath = filePath,
                audioDurationSeconds = audioDurationSeconds,
                sourcePackageName = sourcePackageName
            )
        )
    }

    /**
     * Marks a log entry as ERROR only if it is still in a non-terminal state
     * (QUEUED or PROCESSING). Used in finally/cancellation paths to avoid
     * overwriting a completed result.
     */
    suspend fun cancelIfPending(taskId: String, errorMessage: String, durationMs: Long) {
        logDao.failNonTerminal(taskId, errorMessage, durationMs)
    }

    /**
     * TASK-911: the ONE writer of the search query. The chip is the mode's
     * only affordance and it hides when the field empties, so blanking the
     * query in ANY way (typed, backspaced, cleared) resets the mode here;
     * paths writing _searchQuery directly re-open the stale-mode bug.
     */
    private fun applySearchQuery(query: String) {
        _searchQuery.value = query
        if (query.isBlank()) _searchMode.value = SearchMode.LITERAL
    }

    fun onSearchQueryChanged(query: String) {
        applySearchQuery(query)
    }

    fun clearSearch() {
        applySearchQuery("")
    }

    val swipeActionMode: StateFlow<String> = preferencesManager.swipeActionMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PreferencesManager.DEFAULT_SWIPE_ACTION_MODE)

    val groupLogsByConversation: StateFlow<Boolean> = preferencesManager.groupLogsByConversation
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PreferencesManager.DEFAULT_GROUP_LOGS_BY_CONVERSATION)

    /** TASK-616: the technical processing-context line renders only when
     *  this is on (off by default); the data stays persisted either way. */
    val showTechnicalDetails: StateFlow<Boolean> = preferencesManager.showTechnicalDetails
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PreferencesManager.DEFAULT_SHOW_TECHNICAL_DETAILS)

    val showRetranscribeButton: StateFlow<Boolean> = preferencesManager.showRetranscribeButton
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PreferencesManager.DEFAULT_SHOW_RETRANSCRIBE_BUTTON)

    /** TASK-939: the word-tap seek read-along gate; default off. */
    val wordTapSeek: StateFlow<Boolean> = preferencesManager.wordTapSeek
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PreferencesManager.DEFAULT_WORD_TAP_SEEK)

    val compactResultActions: StateFlow<Boolean> = preferencesManager.compactResultActions
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PreferencesManager.DEFAULT_COMPACT_RESULT_ACTIONS)

    /** TASK-800: the Share… format picker button; default OFF. */
    val advancedShareFormats: StateFlow<Boolean> = preferencesManager.advancedShareFormats
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PreferencesManager.DEFAULT_ADVANCED_SHARE_FORMATS)

    /** TASK-546: the detected-language chip toggle (maintainer directive:
     *  the chip is conditional on a Settings flag). */
    val languageChipEnabled: StateFlow<Boolean> = preferencesManager.languageChipEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PreferencesManager.DEFAULT_LANGUAGE_CHIP_ENABLED)

    /** TASK-1417 #1: the user's CURRENT decode-language preference, read by
     *  the History language advisory ([showsLanguageAdvisory]): an advisory
     *  that tells the user to pick a language in Settings must not fire
     *  when a pin is already set there (the row's own "auto" only says
     *  THIS run's model could not apply one, TASK-1409 B1-fix4). */
    val userLanguagePin: StateFlow<String> = preferencesManager.transcriptionLanguage
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PreferencesManager.DEFAULT_TRANSCRIPTION_LANGUAGE)

    /** TASK-1125 tranche 6: the entity-chips master switch; OFF means the
     *  History tab never enters the extraction branch at all. */
    val entityChipsEnabled: StateFlow<Boolean> = preferencesManager.entityChipsEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PreferencesManager.DEFAULT_ENTITY_CHIPS_ENABLED)

    /**
     * TASK-546 AC3: the language codes the ACTIVE backend conditions on, for
     * the chip's re-run picker. The repository owns the derivation
     * ([ActiveModelRepository.offeredLanguageCodes]), the same single source
     * the Settings picker collects; empty = no language conditioning, the
     * chip dialog stays facts-only.
     */
    val offeredLanguageCodes: StateFlow<Set<String>> = activeModelRepository.offeredLanguageCodes
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    fun saveLanguageChip(enabled: Boolean) {
        viewModelScope.launch { preferencesManager.saveLanguageChipEnabled(enabled) }
    }

    fun saveGroupLogsByConversation(enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.saveGroupLogsByConversation(enabled)
        }
    }

    val showVadAdvisory: StateFlow<Boolean> = combine(
        transcriptionBackendManager.activeBackendId,
        preferencesManager.vadEnabled,
        preferencesManager.vadAdvisoryDismissed
    ) { backendId, vadEnabled, dismissed ->
        backendId == BuiltInBackendIds.PARAKEET && vadEnabled && !dismissed
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    /**
     * GH #83 / TASK-599: the row's speaker-annotated transcript (the
     * expanded detail since TASK-599, the collapsed one-line preview too
     * since TASK-598 F15, so the wrapper collects it for every composed
     * row, not only the expanded one). ONE StateFlow per row id, cached
     * for the session: the cold Room flow is built once (not per
     * recomposition), deduped (any logs-table write re-runs the DAO query;
     * an unchanged pair costs one equals), and parsed + annotated OFF the
     * composition thread. WhileSubscribed stops the query when the row
     * leaves composition; the cached value survives only the stop-timeout
     * + replay-expiration window of [rowSharingStarted] (TASK-612): beyond
     * it a re-display shows the stored text for a frame before the
     * annotated one lands, exactly like the first display.
     * Null while loading or when the row carries no cues; the caller falls
     * back to the stored text.
     */
    private val annotatedByRow = ConcurrentHashMap<String, StateFlow<String?>>()
    private val firstPassByRow = ConcurrentHashMap<String, StateFlow<String?>>()
    private val segmentsByRow = ConcurrentHashMap<String, StateFlow<String?>>()
    private val rawTranscriptByRow = ConcurrentHashMap<String, StateFlow<String?>>()

    /** TASK-599 F3: one row's cached flows must not outlive the row (long
     *  transcripts pin real memory); the delete path's single eviction
     *  point. */
    private fun evictRow(id: String) {
        annotatedByRow.remove(id)
        firstPassByRow.remove(id)
        segmentsByRow.remove(id)
        rawTranscriptByRow.remove(id)
    }

    /** The wipe path's counterpart of [evictRow]: every row at once. */
    private fun clearRowFlows() {
        annotatedByRow.clear()
        firstPassByRow.clear()
        segmentsByRow.clear()
        rawTranscriptByRow.clear()
    }

    /**
     * TASK-612: the three per-row reads below MUST build their flows with
     * [SharingStarted.WhileSubscribed] carrying a finite
     * replayExpirationMillis. stateIn launches its sharing coroutine into
     * viewModelScope eagerly, and an idle WhileSubscribed coroutine never
     * completes, so the scope's job tree pins the flow (and its replayed
     * value: the full transcript string) until onCleared no matter what the
     * maps drop. The expiration resets the value to the null initial after
     * the stop timeout, which is what actually returns the transcript to
     * GC; a collapse-then-re-expand inside the window keeps the instant
     * cached text, beyond it the row falls back to the stored text for a
     * frame (the documented TASK-595 behavior).
     */
    private val rowSharingStarted = SharingStarted.WhileSubscribed(5_000, replayExpirationMillis = 5_000)

    /** One cached per-row StateFlow per id: the flow is built once, late
     *  collectors share the running upstream, and eviction happens on
     *  delete/clear (TASK-599 F3). Shared by the three lean per-row reads
     *  (TASK-595, TASK-800). The value payload is bounded by [rowSharingStarted]'s
     *  replay expiration (TASK-612); the map ENTRY count is unbounded (one
     *  small skeleton + one idle stateIn job per id ever displayed, the
     *  widened set TASK-598 F15 brought in when the collapsed preview
     *  started deriving from the annotated form; evicted only by
     *  delete/clear), which is the accepted residue now that the
     *  transcript strings themselves expire. */
    private fun <T> rowFlow(
        cache: ConcurrentHashMap<String, StateFlow<T?>>,
        id: String,
        build: () -> StateFlow<T?>,
    ): StateFlow<T?> = cache.getOrPut(id, build)

    /**
     * TASK-595 F5: the first-pass transcript of the expanded row, same lean
     * lifecycle as [speakerAnnotatedFlow] (the column left the list
     * projections: it duplicates the transcript and rides every re-emit).
     * TASK-1132: the column ALSO left every point-read shape that names it
     * whole (a marathon two-pass row's multi-MB first pass dies on the
     * CursorWindow), so the flow rides the store's sliced read.
     */
    fun firstPassFlow(id: String): StateFlow<String?> = rowFlow(firstPassByRow, id) {
        transcriptTextStore.fullFirstPassFlow(id)
            .stateIn(viewModelScope, rowSharingStarted, null)
    }

    /**
     * TASK-1132: the expanded row's raw pre-punctuation original (the
     * "original" block, TASK-276 AC3). The column left the list
     * projections with the other heavy payloads; same lean per-row
     * lifecycle as [firstPassFlow], same sliced read (a marathon row's raw
     * is multi-MB and walls a whole-column read).
     */
    fun rawTranscriptFlow(id: String): StateFlow<String?> = rowFlow(rawTranscriptByRow, id) {
        transcriptTextStore.fullRawTranscriptFlow(id)
            .stateIn(viewModelScope, rowSharingStarted, null)
    }

    /**
     * TASK-800: the expanded row's RAW segments JSON (the cue source the
     * Share-as formats derive from). Same lean lifecycle as
     * [speakerAnnotatedFlow]; the list projection keeps the column
     * structurally null, so this is the one UI-side read of the raw cue
     * JSON (the annotated flow below reads the cues for its own combine).
     * TASK-1122 increment 2: the cues ride the parts seam (a spilled
     * diarized row's raw column is only the prefix).
     */
    fun segmentsFlow(id: String): StateFlow<String?> = rowFlow(segmentsByRow, id) {
        transcriptTextStore.fullCuesFlow(id)
            .distinctUntilChanged()
            .stateIn(viewModelScope, rowSharingStarted, null)
    }

    /**
     * TASK-1315 review F1: the ONE speaker-annotated derivation, shared by
     * [speakerAnnotatedFlow] (what the VoicesChip gates on) and the debug
     * SPI's synchronous open gate so the two cannot drift (the
     * TranscriptFuzzySearch single-owner precedent). Null when the cues
     * JSON is absent or no cue carries a speaker label.
     */
    private fun annotatedRendering(cuesJson: String?, text: String?): String? =
        cuesJson?.let { SubtitleFormatter.nullableAnnotated(text, TimedSegmentsConverter.fromJson(it)) }

    fun speakerAnnotatedFlow(id: String): StateFlow<String?> = rowFlow(annotatedByRow, id) {
        // TASK-598 F2: the derivation needs the stored transcript too (the
        // punctuation pass rewrote it while the cues keep the pre-polish
        // texts); the lean per-row read rides the same lifecycle.
        // TASK-1122 (GH #190): the text arm is the parts seam's observed
        // read (the old getResult flow would hand the derivation a spilled
        // row's prefix alone).
        // TASK-1122 increment 2: the cues arm rides the seam's observed
        // read too (same prefix hazard on a cues-spilled row).
        combine(transcriptTextStore.fullCuesFlow(id), transcriptTextStore.fullTextFlow(id)) { json, text -> json to text }
            .distinctUntilChanged()
            .map { (json, text) ->
                withContext(Dispatchers.Default) { annotatedRendering(json, text) }
            }
            .stateIn(viewModelScope, rowSharingStarted, null)
    }

    /**
     * TASK-1122 (GH #190): the row's FULL transcript. [annotated] (the
     * collected speaker-annotated derivation) wins when present; otherwise
     * an inline row's [LogEntry.result] is already whole, and only a
     * spilled row pays the seam's reassembly. The copy/share exits ride
     * this, never the bare list field (which is the prefix by design).
     */
    suspend fun fullTextOf(entry: LogEntry, annotated: String?): String = when {
        !annotated.isNullOrEmpty() -> annotated
        !entry.resultInParts -> entry.result
        else -> transcriptTextStore.fullTextOf(entry.taskId)
    }

    /** [fullTextOf] for non-suspend onClick sites. TASK-1122 review: the
     *  app scope, not viewModelScope and not the row's: a spilled row's
     *  reassembly can outrun the row's composition (a scroll away must not
     *  cancel a copy the user asked for), the [shareOriginalAudio]
     *  convention. Resolution runs on IO ([ApplicationScope] carries no
     *  dispatcher); the callback hops back to Main, where the clipboard
     *  write, the toast and the chooser live. */
    fun launchFullText(entry: LogEntry, annotated: String?, onReady: (String) -> Unit) {
        appScope.launch(ioDispatcher) {
            val text = fullTextOf(entry, annotated)
            withContext(Dispatchers.Main) { onReady(text) }
        }
    }

    /**
     * TASK-1125 tranche 6: the entity chips of one History row, extracted
     * AT VIEWMODEL LEVEL (never inside composition), off the main thread,
     * with the cache keyed on the ROW'S IDENTITY: id, shown text, the
     * instants and the language fields the extraction consumes, and the
     * device zone. A recomposition, a tab switch or a re-expand of the same
     * row re-runs no grammar; a change to any identity component (the text
     * the punctuation pass rewrote, an interim write) is a new key and
     * re-extracts. The device zone rides the key because a zone change
     * (travel, a roaming device) changes every resolved day, and every
     * chip label renders in the same zone the resolution ran in, so a
     * label can never disagree with the instant its calendar intent fires.
     *
     * The reference-instant, day-only and language decisions are the pure
     * core's ([HistoryRowEntityExtraction]); this lane only feeds it the
     * row's fields through [HistoryRowEntityExtractionAdapter] and the
     * shown text through [fullTextOf], the ONE derivation the History row
     * renders. The store reads ride fullTextOf, so a table emission adds
     * NO per-row read (the TASK-1264 rule); the bounded cache keeps the
     * grammar from re-running on every re-expand of a scrolled-back row.
     */
    suspend fun entityChipsOf(entry: LogEntry, annotated: String?): List<ExtractedEntity> =
        withContext(ioDispatcher) {
            val zone = ZoneId.systemDefault()
            // Inside the hop: fullTextOf too, not only the grammar. The
            // spilled-row reassembly inside it is plain string work (the
            // launchFullText precedent wraps the identical call on IO);
            // only the Room reads self-dispatch.
            val text = fullTextOf(entry, annotated)
            val key = EntityChipKey(
                rowId = entry.id,
                text = text,
                timestampMs = entry.timestamp,
                originTimestampMs = entry.originTimestampMs,
                originDayOnly = entry.originDayOnly,
                languagePin = entry.languagePin,
                detectedLanguage = entry.detectedLanguage,
                zone = zone,
            )
            withContext(Dispatchers.Default) {
                entityChipCache.getOrPut(key) {
                    HistoryRowEntityExtraction.extract(
                        HistoryRowEntityExtractionAdapter.fromRow(entry.toEntity(), text),
                        zone,
                    )
                }
            }
        }

    /** The extraction cache's identity key, the components the result depends on. */
    private data class EntityChipKey(
        val rowId: String,
        val text: String,
        val timestampMs: Long,
        val originTimestampMs: Long?,
        val originDayOnly: Boolean,
        val languagePin: String?,
        val detectedLanguage: String?,
        val zone: ZoneId,
    )

    /**
     * Bounded LRU cache (accessOrder=true): every key holds the row's FULL
     * text, so the bound is a memory ceiling, and the live expanded working
     * set is a handful of rows; 16 is far past it and a re-expand after an
     * eviction simply re-extracts. All access runs inside [entityChipsOf]'s
     * dispatcher hops; the monitor guards the map's structure alone.
     */
    private val entityChipCache = EntityChipCache()

    private class EntityChipCache {
        private val map = object : LinkedHashMap<EntityChipKey, List<ExtractedEntity>>(
            16, 0.75f, /* accessOrder = */ true,
        ) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<EntityChipKey, List<ExtractedEntity>>): Boolean =
                size > CACHE_MAX_ENTRIES
        }

        /**
         * The only entry point. The compute runs OUTSIDE the monitor (the
         * grammar pass is tens of ms on a long transcript; several rows can
         * be expanded at once and a concurrent cache-HIT probe must not wait
         * out another row's running pass); only the structural insert is
         * synchronized. Two concurrent misses of the same key both compute;
         * the second insert wins and both callers see identical lists.
         */
        fun getOrPut(key: EntityChipKey, compute: () -> List<ExtractedEntity>): List<ExtractedEntity> =
            synchronized(this) { map[key] } ?: compute().also { computed ->
                synchronized(this) { map[key] = computed }
            }

        companion object {
            private const val CACHE_MAX_ENTRIES = 16
        }
    }

    /** TASK-601: the fast model's DISPLAY name for the first-pass header
     *  (the registry's contract for user surfaces; the observability
     *  metadata line still renders raw ids by design). Variant-blind: the
     *  fast side is the streaming entry; if a multi-variant streaming entry
     *  ever ships, resolve the saved path here too (review residue). Falls
     *  back to the id itself for unknown/external ids rather than blank. */
    fun fastBackendDisplayName(backendId: String?): String? = backendId?.let { id ->
        backendRegistry.byBackendId(id)
            ?.let { variantAwareDisplayName(appContext, it, null) }
            ?: id
    }

    fun dismissVadAdvisory() {
        viewModelScope.launch {
            preferencesManager.saveVadAdvisoryDismissed(true)
        }
    }

    // One-shot highlight signal: set a taskId to scroll-to + expand, then cleared by the UI
    private val _highlightTaskId = MutableStateFlow<String?>(null)
    val highlightTaskId: StateFlow<String?> = _highlightTaskId.asStateFlow()

    fun highlightLogEntry(taskId: String) {
        _highlightTaskId.value = taskId
    }

    fun clearHighlight() {
        _highlightTaskId.value = null
    }

    data class BackendOption(
        val backendId: String,
        val displayName: String,
        val isCurrentBackend: Boolean
    )

    suspend fun getAvailableAudioBackendsWithModels(context: Context): List<BackendOption> {
        val currentBackendId = transcriptionBackendManager.activeBackendId.first()
        val backends = transcriptionBackendManager.getAvailableBackends()
            .filter { it.supportsAudio }

        return backends
            .filter { backend ->
                backendRegistry.byBackendId(backend.id)
                    ?.modelPathFlow(preferencesManager)?.first()
                    ?.isNotBlank() == true
            }
            .map { backend ->
                BackendOption(
                    backendId = backend.id,
                    displayName = displayNameFor(backend.id, context),
                    isCurrentBackend = backend.id == currentBackendId
                )
            }
    }

    /**
     * Derives a user-visible backend label through the registry descriptor display-name
     * contract (fixed localized resource, else path-derived variant title), falling back
     * to the backend's own [com.antivocale.app.transcription.TranscriptionBackend.displayName]
     * for ids the registry does not know. Raw backend ids ("sherpa-onnx",
     * "nemotron-streaming") must never reach the picker (the "missed one dispatch site"
     * bug class): every display label routes through the registry.
     */
    private suspend fun displayNameFor(backendId: String, context: Context): String =
        // TASK-442: the SAME variant-aware derivation the log row and the
        // Settings show (the old family-only form labeled the retranscribe
        // picker "Whisper" while both siblings said "Whisper Small").
        backendRegistry.resolveDisplayName(context, preferencesManager, backendId)
            .ifBlank { backendId }

    fun reTranscribeWithBackend(
        originalEntry: LogEntry,
        backendId: String,
        context: android.content.Context
    ) {
        viewModelScope.launch { reTranscribe(originalEntry, backendId, context) }
    }

    /**
     * TASK-1084: the voices dialog's re-run. Re-runs the same audio with a
     * declared speaker count (EXTRA_SPEAKER_COUNT_HINT) for the diarization
     * pass: exactly k clusters, the dendrogram cut. Like the language
     * override, TRANSIENT per-request; the automatic pass stays the default.
     */
    fun reTranscribeWithSpeakerCount(
        originalEntry: LogEntry,
        speakerCount: Int,
        context: android.content.Context
    ) {
        viewModelScope.launch {
            reTranscribe(originalEntry, null, context, speakerCountHint = speakerCount)
        }
    }

    /**
     * TASK-1060.6: the History row's "Identify speakers" action. Gains
     * speaker labels on an EXISTING row by re-running its audio through the
     * ordinary retranscribe enqueue with the speaker pass FORCED on for
     * that one request (the row this action targets is usually one whose
     * global speakerLabelsEnabled toggle is off) and the row's own language
     * pin as the transient override when the row recorded a CONCRETE pin,
     * so the re-run reproduces that conditioning.
     *
     * TASK-1417 #2: a CONCRETE pin replays as the override. On the
     * external and bundled-catalog arms the row carries it only when the
     * fold APPLIED the user's pin (TASK-1409 B1-fix4), a fact about the
     * audio; the TinyASR and unresolvable-id arms keep the raw resolved
     * pin with no applied claim, and rows written before TASK-1230 can
     * carry a pin no decode conditioned on; replaying those stays safe
     * (the load path coerces a pin the destination refuses onto
     * detection). An auto sentinel is NOT replayable: the stored
     * "auto" means either "the user had no pin" or "the row's model could
     * not apply the one they had", and the row cannot tell the two apart.
     * The decoding backend IS recoverable on modern rows
     * (processingContext.backendId), but its CAPABILITY cannot split the
     * pair: a capable model whose declared languages refused the pin is
     * the not-applicable case, so the missing fact is the user's pin AT
     * RUN TIME, which nothing stores. Replaying the sentinel as an
     * EXPLICIT auto forced detection on a different active engine even
     * when the user's current pin would apply. An auto row replays with
     * NO override, so the live preference answers on whatever engine is
     * active; when the preference is still auto the replay is exactly
     * the original conditioning.
     *
     * Design trade (the task-shaped decision): the orchestrator exposes no
     * re-diarize-only entry point, and a no-ASR arm would be new engine
     * work. The windowed speaker arm already re-decodes the file on its own
     * contiguous timeline, so this action pays the same decode ON TOP of a
     * full re-ASR; no new decode path is added and the result lands as a
     * fresh row, the same re-run model the language and voices chips use.
     * The re-run's resplit rides the words-based tier (the resplit tokens
     * are transient, TASK-678) and degrades to its documented lower tiers
     * where no words timeline exists; the tiers themselves are unchanged.
     * Gating mirrors reTranscribe: the file-existence probe with its toast
     * (24h shared_audio cleanup; recorded files have no expiry) and the
     * long-audio advisory gate.
     */
    fun identifySpeakers(
        originalEntry: LogEntry,
        context: android.content.Context
    ) {
        viewModelScope.launch {
            // 1060.6 UX (maintainer, 2026-12-07): the tap gives immediate
            // feedback. The re-run lands as a NEW row at the top of
            // History, and without a cue the tap reads as a no-op.
            ToastCompat.show(context, R.string.identify_speakers_started)
            reTranscribe(
                originalEntry,
                null,
                context,
                languageOverride = originalEntry.languagePin
                    ?.takeIf { !TranscriptionLanguagePolicy.isAutoDetect(it) },
                speakerLabelsOverride = true)
        }
    }

    /**
     * TASK-546 AC3: the chip's one-tap recovery. Re-runs the same audio with
     * a chosen language as a TRANSIENT per-request override
     * ([InferenceService.EXTRA_LANGUAGE_OVERRIDE]): the persisted preference
     * stays untouched, unlike the Settings pin. Rides the ACTIVE backend
     * (LogEntity has no backend id to pin the row's original one).
     */
    fun reTranscribeWithLanguage(
        originalEntry: LogEntry,
        languageCode: String,
        context: android.content.Context
    ) {
        viewModelScope.launch {
            reTranscribe(originalEntry, null, context, languageOverride = languageCode)
        }
    }

    /** The shared retranscribe scaffold: file guard (off the caller's main
     *  thread), the TASK-432 long-audio gate (retranscribe and browse run the
     *  identical decision), dispatch. */
    private suspend fun reTranscribe(
        originalEntry: LogEntry,
        /** The ACTIVE backend unless a caller names one (the in-memory id can
         *  be null while the model is idle-unloaded, so the persisted
         *  preference decides; the gate must estimate with the same id). */
        backendId: String?,
        context: android.content.Context,
        /** TASK-546 AC3: request-scoped language; absent on the backend retranscribe. */
        languageOverride: String? = null,
        /** TASK-1084: declared speaker count; 0 = the automatic pass. */
        speakerCountHint: Int = 0,
        /** TASK-1060.6: the identify-speakers action's one-request pass
         *  force; null (every other caller) reads the preference. */
        speakerLabelsOverride: Boolean? = null
    ) {
        val resolvedBackendId = backendId ?: preferencesManager.transcriptionBackend.first()
        val filePath = originalEntry.filePath ?: return
        if (!File(filePath).exists()) {
            ToastCompat.show(context, R.string.retranscribe_file_not_found)
            return
        }
        val appContext = context.applicationContext
        longAudioGate(resolvedBackendId, filePath, appContext, proceed = {
            dispatchTranscription(
                originalEntry, resolvedBackendId, filePath, appContext, languageOverride,
                speakerCountHint, speakerLabelsOverride)
        })
    }

    private fun dispatchTranscription(
        originalEntry: LogEntry,
        backendId: String,
        filePath: String,
        context: android.content.Context,
        /** TASK-546 AC3: request-scoped language; absent on the backend retranscribe. */
        languageOverride: String? = null,
        /** TASK-1084: declared speaker count; 0 = the automatic pass. */
        speakerCountHint: Int = 0,
        /** TASK-1060.6: the identify-speakers action's one-request pass
         *  force; null (every other caller) reads the preference. */
        speakerLabelsOverride: Boolean? = null
    ) {
        val newTaskId = UUID.randomUUID().toString()

        val intent = Intent(context, InferenceService::class.java).apply {
            putExtra(TaskerRequestReceiver.EXTRA_TASK_ID, newTaskId)
            putExtra(TaskerRequestReceiver.EXTRA_REQUEST_TYPE, TaskerRequestReceiver.REQUEST_TYPE_AUDIO)
            putExtra(TaskerRequestReceiver.EXTRA_PROMPT, originalEntry.prompt)
            putExtra(TaskerRequestReceiver.EXTRA_FILE_PATH, filePath)
            putExtra(InferenceService.EXTRA_SOURCE, InferenceService.SOURCE_RETRANSCRIBE)
            putExtra(InferenceService.EXTRA_BACKEND_OVERRIDE, backendId)
            languageOverride?.let {
                putExtra(InferenceService.EXTRA_LANGUAGE_OVERRIDE, it)
            }
            originalEntry.sourcePackageName?.let {
                putExtra(InferenceService.EXTRA_SOURCE_PACKAGE, it)
            }
            // TASK-736: the sender label must survive a re-run (the fresh
            // row is a new task; without this the label is one-shot).
            originalEntry.senderName?.let {
                putExtra(InferenceService.EXTRA_SENDER_NAME, it)
            }
            // TASK-1040: the original-message moment is user-visible
            // lineage like the sender label; a re-run must not lose it.
            // TASK-1316: the day-only flag rides beside it (a re-run of a
            // day-only origin must not render midnight).
            originalEntry.originTimestampMs?.let {
                putExtra(InferenceService.EXTRA_ORIGIN_TIMESTAMP_MS, it)
            }
            if (originalEntry.originDayOnly) {
                putExtra(InferenceService.EXTRA_ORIGIN_DAY_ONLY, true)
            }
            // TASK-1084: the declared count reaches the diarization pass as
            // the dendrogram cut; 0 (or absent) keeps the automatic pass.
            if (speakerCountHint > 0) {
                putExtra(InferenceService.EXTRA_SPEAKER_COUNT_HINT, speakerCountHint)
            }
            // TASK-1060.6: the identify-speakers action forces the pass for
            // this one request; absent/false keeps the preference read.
            if (speakerLabelsOverride == true) {
                putExtra(InferenceService.EXTRA_SPEAKER_LABELS, true)
            }
        }
        // F2: unified enqueue; a restricted start rides the fallback
        // notification (the request survives), a real failure surfaces on
        // the History error channel.
        when (InferenceEnqueue.start(context, intent)) {
            InferenceEnqueue.Outcome.Started,
            InferenceEnqueue.Outcome.FallbackNotificationPosted -> Unit
            is InferenceEnqueue.Outcome.Failed ->
                reportHistoryError(context.getString(R.string.failed_to_process_audio))
        }
    }
}
