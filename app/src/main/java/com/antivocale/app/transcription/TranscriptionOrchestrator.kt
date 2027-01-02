package com.antivocale.app.transcription

import android.app.NotificationManager
import android.content.Context
import android.util.Log
import com.antivocale.app.R
import com.antivocale.app.data.ModelAccuracy
import com.antivocale.app.ui.AppNavigation
import com.antivocale.app.ui.DeviceFitSuggestion
import com.antivocale.app.manager.EngineWedgeTimeoutException
import com.antivocale.app.util.DecodedOfTotalFormat
import com.antivocale.app.util.LanguageNames
import com.antivocale.app.util.concatFloatArrays
import com.antivocale.app.util.SubtitleParser
import com.antivocale.app.util.onFailureRethrowingCancel
import com.antivocale.app.audio.AudioDurationPolicy
import com.antivocale.app.audio.AudioPreprocessor
import com.antivocale.app.service.ResultNotificationFactory
import com.antivocale.app.service.StartupSweepGate
import com.antivocale.app.audio.AudioPreprocessor.PreprocessingError
import com.antivocale.app.audio.AudioPreprocessor.StreamEvent
import com.antivocale.app.transcription.diarization.DiarizationModels
import com.antivocale.app.transcription.diarization.SpeakerDiarizer
import com.antivocale.app.transcription.diarization.SpeakerEmbeddings
import com.antivocale.app.transcription.diarization.SpeakerResplit
import com.antivocale.app.transcription.diarization.SpeakerIdentityStore
import com.antivocale.app.transcription.diarization.SpeakerLabelTail
import com.antivocale.app.transcription.diarization.SpeakerTimeline
import com.antivocale.app.transcription.diarization.TimeSpan
import com.antivocale.app.transcription.diarization.DiarizedSegment
import com.antivocale.app.transcription.diarization.SpeakerIdentity
import com.antivocale.app.transcription.diarization.WindowedDiarization
import com.antivocale.app.transcription.diarization.WindowedDiarizer
import com.antivocale.app.transcription.diarization.SpeakerSensitivity
import com.antivocale.app.transcription.diarization.WindowedDiarizationParams
import com.antivocale.app.transcription.diarization.SpeakerNamer
import com.antivocale.app.audio.MemoryReadings
import com.antivocale.app.audio.PreprocessingErrorMessages
import com.antivocale.app.data.ExternalModelRecord
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.TranscriptionCalibrator
import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.data.catalog.CatalogDisplay
import com.antivocale.app.data.catalog.CatalogEntry
import com.antivocale.app.data.catalog.CatalogStringKeys
import com.antivocale.app.data.catalog.CatalogVariant
import com.antivocale.app.data.local.FailureContext
import com.antivocale.app.data.local.FailureContextJson
import com.antivocale.app.data.local.LogDao
import com.antivocale.app.data.local.ProcessingContextConverter
import com.antivocale.app.data.local.SessionChunkEntity
import com.antivocale.app.data.local.SessionDao
import com.antivocale.app.data.local.TimedSegmentsConverter
import com.antivocale.app.data.local.TranscriptionSessionEntity
import com.antivocale.app.data.local.toEntity
import com.antivocale.app.data.local.toLogEntry
import com.antivocale.app.service.ExtractionService
import com.antivocale.app.service.InferenceService
import com.antivocale.app.service.OpenTranscribeProviderService
import com.antivocale.app.service.RunHeartbeat
import com.antivocale.app.service.PausedSessionNotifier
import com.antivocale.app.service.TranscriptionListener
import com.antivocale.app.ui.viewmodel.LogEntry
import com.antivocale.app.transcription.placeholderAwareString
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Pure business logic for transcription orchestration.
 *
 * Owns queue processing, backend loading, audio preprocessing,
 * transcription, calibration, and DB logging. Communicates results
 * and progress back to the Android service layer via [TranscriptionListener].
 */
@Singleton
class TranscriptionOrchestrator @Inject constructor(
    private val preferencesManager: PreferencesManager,
    private val logDao: LogDao,
    private val transcriptionCalibrator: TranscriptionCalibrator,
    private val backendManager: TranscriptionBackendManager,
    private val audioPreprocessor: AudioPreprocessor,
    private val backendRegistry: BackendRegistry,
    // TASK-1176 review F2: the lane-equivalent seam must compare the warm
    // engine's LOADED path against the preference, so the orchestrator needs
    // the same LlmManager singleton the backend reports through.
    private val llmManager: com.antivocale.app.manager.LlmManager,
    // TASK-660 review F2: the corruption heal must retire the entry's share
    // surfaces exactly like the Models-tab delete does.
    private val shareTargetManager: com.antivocale.app.data.ShareTargetManager,
    private val shareShortcutManager: com.antivocale.app.data.ShareShortcutManager,
    private val externalModelStore: ExternalModelStore,
    // TASK-675: the silent-model demotion hook (two-signal discipline).
    private val silentModelDemoter: SilentModelDemoter,
    // TASK-679: the post-OOM breadcrumb (residents + the tipping request).
    private val oomBreadcrumbRecorder: OomBreadcrumbRecorder,
    // TASK-670 (GH #83): the enrolled-voiceprint store read at diarization
    // time, only when the speakerIdEnabled privacy gate is on.
    private val speakerIdentityStore: SpeakerIdentityStore,
    // TASK-1037 (GH #190) phase 3: the resumable-session store the pipeline
    // checkpoints into and the resume path rehydrates from.
    private val sessionDao: SessionDao,
    // TASK-1122 (GH #190): the transcript-parts seam the terminal landing
    // rides (inline below threshold, prefix + parts above; the reader law's
    // one owner).
    private val transcriptTextStore: com.antivocale.app.data.local.TranscriptTextStore,
) {
    companion object {
        private const val TAG = "TranscriptionOrchestrator"

        /**
         * TASK-1409 B2-fix2 (rule C): the task-id prefix of an
         * engine-fallback rerun's fresh row (named because the suite's
         * structure test pins it; the per-site generation convention is
         * the share-targets' ms+uuid form).
         */
        internal const val FALLBACK_RERUN_ID_PREFIX = "fallback_"

        /**
         * TASK-1409 B2-fix2 (rule A): the declared-language count from
         * which an engine counts as genuinely multilingual for an
         * UNKNOWN-language fallback walk (GigaAM's ru+en entry claim is
         * the named exclusion; a bilingual engine handed an unknown
         * note is a coin flip, not a hearing).
         */
        private const val MIN_DECLARED_LANGUAGES_FOR_UNKNOWN_NOTE = 3

        /** Row states a user cancel may give the chunks' text: in flight, or
         *  already closed by the service's own "Cancelled" write. Never a
         *  PAUSED or SUCCESS row. */
        private val CANCEL_TEXT_STATUSES = setOf("QUEUED", "PROCESSING", "PENDING", "ERROR")
        /**
         * TASK-631 part 2: fixed id (reserved-range table, below the result
         * allocator's 3000 base) for the default path's dismissable
         * tight-margin warning.
         */
        internal const val MEMORY_MARGIN_WARNING_ID = 1006
        // TASK-406: each in-flight chunk carries its own attention activations, so peak
        // memory multiplies by the permit count. Measured (desktop, 6-min file, 60s
        // chunks): 2 permits cut wall-clock ~14% (28.6s vs 33.1s) for +23% peak
        // (2337 vs 1894 MiB); serial is the safe ceiling on low-RAM phones, which is
        // the trade we take (d6a49e0 had measured the 2-permit wall-clock win).
        private const val MAX_CONCURRENT_CHUNKS = 1
        private const val PARTIAL_SAVE_INTERVAL_MS = 5000L
        /**
         * TASK-1037: the crash-loop guard's threshold. The counter counts
         * consecutive native-crash deaths without a landing checkpoint; the
         * SECOND one at the same offset proves the chunk is engine-poisoned
         * and the resume skips it (a tombstone row records the failed range).
         */
        private const val CRASH_LOOP_SKIP_THRESHOLD = 2
        /**
         * 16 kHz, the pipeline's canonical output-sample rate (the
         * AudioPreprocessor target's seam; the simplify round made it the
         * ONE literal the new session sites use, PausedSessionNotifier
         * included).
         */
        internal const val SESSION_SAMPLE_RATE = 16000

        /**
         * TASK-1409 A3: the per-file language decision hears the file's
         * speech head up to this ceiling. The detector clamps its own input
         * (TinyAsrBackend.LID_SAMPLES, 16000 * 60) inside its companion, so
         * a probe longer than that bound costs memory, never detection.
         */
        private const val DECISION_PROBE_SECONDS = 60

        /** TASK-520: map -> reduce recursion budget; partials shrink hard per level. */
        private const val MAX_SUMMARY_LEVELS = 3

        /** TASK-659: below this a re-split piece drops instead of halving
         *  again (the bounded-halving floor; ~2k chars keeps every piece a
         *  plausible summary input while capping depth at ~3 levels). */
        private const val RE_SPLIT_FLOOR_CHARS = 2000
        private const val MB = 1024L * 1024L
        // Headroom over the on-disk model size: absorbs sherpa inference buffers and reclaimable-cache
        // noise in availMem. Tunable; see TASK-314 spec. ~300MB derived from the SmoothQuant incident.
        private const val MEMORY_HEADROOM_BYTES = 300L * MB


        internal fun isNoModelConfiguredError(error: Throwable): Boolean {
            return error is TranscriptionException.NotInitialized ||
                // A dangling external id is the same UX class: no usable model configured.
                error is TranscriptionException.ExternalModelUnavailable
        }

        /**
         * TASK-1409 close (review point 4): the ONE set-aside surfacing
         * mapping BOTH error funnels apply (the load-phase
         * [handleLoadFailure] and the final decode fold).
         * [TranscriptionException.PackQuarantined] is tinyasr-only by
         * construction; the verdict becomes
         * [TranscriptionException.TinyAsrCrashUnrecoverable] so the same
         * honest surface serves both arrival paths: the notification
         * carries the Models-tab action (isSetAsideError) and the row the
         * localized copy, never the raw English path-bearing message the
         * ModelLoadError prefix would otherwise write.
         */
        internal fun mapTinyAsrSetAsideVerdict(raw: Throwable, languageHint: String?): Throwable =
            when (raw) {
                is TranscriptionException.PackQuarantined ->
                    TranscriptionException.TinyAsrCrashUnrecoverable(
                        raw.packDir, raw.language ?: languageHint)
                else -> raw
            }

        /**
         * TASK-1409 close (review point 4): the row-copy rule both error
         * funnels apply beside [mapTinyAsrSetAsideVerdict]: the set-aside
         * verdict writes the LOCALIZED copy on the row (no raw English
         * path-bearing message); the technical detail stays in logcat.
         */
        internal fun carriesLocalizedRowCopy(error: Throwable): Boolean =
            error is TranscriptionException.TinyAsrCrashUnrecoverable

        internal fun blankDecodeErrorMessageRes(error: TranscriptionException.NoTranscriptionProduced): Int =
            if (error.noSpeech) R.string.no_speech_detected_message else R.string.transcription_failed

        /**
         * Maps a [TranscriptionException] to a user-facing localized message via the given [context].
         * Non-TranscriptionException errors fall back to the generic [R.string.transcription_failed].
         */
        internal fun userFacingErrorMessage(context: Context, error: Throwable): String {
            return when (error) {
                is WedgeAbortException ->
                    // TASK-606 F8: the abort's own message is English diagnostics;
                    // the notification and the Tasker reply carry the localized
                    // generic failure (the technical detail stays in logcat).
                    context.getString(R.string.transcription_failed)
                is TranscriptionException.CorruptModelFiles ->
                    // TASK-660: the typed corruption verdict carries the
                    // actionable "removed, re-download" instruction; it
                    // replaces a message-prefix match that could never fire
                    // (ModelLoadError prepends "Model load failed: " to every
                    // detail). TASK-887: a heal that landed on a sibling
                    // variant switched the entry to it; the honest copy is
                    // the switch, not a re-download that is not needed.
                    context.getString(
                        if (error.switchedToSibling) R.string.error_model_corrupt_sibling
                        else R.string.error_model_corrupt_healed)
                is TranscriptionException.MissingModelFiles ->
                    // TASK-885: the vanished-files twin of the corruption
                    // verdict; same heal outcome, distinct History-row copy
                    // so the row tells the user what actually happened.
                    // TASK-887: sibling twin of the corrupt arm above.
                    context.getString(
                        if (error.switchedToSibling) R.string.error_model_missing_sibling
                        else R.string.error_model_missing_healed)
                is TranscriptionException.ExternalModelCorruptFiles ->
                    // TASK-482: an import's corruption has no re-download to
                    // offer; the generic model-load advice would point at a
                    // download that does not exist for this model.
                    context.getString(R.string.error_model_external_corrupt)
                // TASK-1409 B2-fix (rule 2/3): the set-aside pack is
                // INSTALLED: the copy says TinyASR closed unexpectedly on
                // it and points at the Models tab (retry there or pick
                // another model), never the corrupt/re-download advice.
                is TranscriptionException.PackQuarantined,
                is TranscriptionException.TinyAsrCrashUnrecoverable ->
                    context.getString(R.string.tinyasr_pack_set_aside)
                is TranscriptionException.ModelLoadError ->
                    context.getString(R.string.error_model_load)
                is TranscriptionException.InsufficientMemory ->
                    // The exception already carries the localized low-memory message with the
                    // measured numbers; surface it directly instead of the generic model-load string.
                    error.message ?: context.getString(R.string.error_model_load)
                is TranscriptionException.NativeError ->
                    context.getString(R.string.error_native)
                is TranscriptionException.NotInitialized ->
                    context.getString(R.string.error_not_initialized)
                is TranscriptionException.ExternalModelUnavailable ->
                    // A dangling external: id must not read as the generic corrupt-model
                    // message; the user just needs to pick another model (TASK-342).
                    context.getString(R.string.error_model_unavailable)
                is TranscriptionException.NoTranscriptionProduced ->
                    context.getString(blankDecodeErrorMessageRes(error))
                // TASK-1409: the two TinyASR language-verdict messages. The
                // wrong-language class must never read as silence (the
                // 1408 spike: Italian audio under language=en returned no
                // text and no error).
                is TranscriptionException.LanguageNotAvailable -> {
                    // TASK-1409 A2 (review): the payload codes render as the
                    // language names in the app's language, through the ONE
                    // display-name owner the picker and the chips use.
                    // TASK-1409 B1 (review): the payload is now the union of
                    // EVERY installed pack (the multi-pack shape); with no
                    // pack installed at all the honest sentence names no
                    // languages, it points at the download.
                    val uiLocale = context.resources.configuration.locales[0]
                    if (error.packLanguages.isEmpty()) {
                        context.getString(
                            R.string.tinyasr_language_not_available_no_pack,
                            LanguageNames.displayNameIn(error.language, uiLocale))
                    } else {
                        context.getString(
                            R.string.tinyasr_language_not_available,
                            LanguageNames.displayNameIn(error.language, uiLocale),
                            error.packLanguages.joinToString(", ") {
                                LanguageNames.displayNameIn(it, uiLocale)
                            })
                    }
                }
                is TranscriptionException.EmptyTranscriptLanguageSuspect ->
                    context.getString(R.string.tinyasr_no_text_check_language)
                // TASK-1409 B1: the download offer. The language IS covered
                // by the catalog, only not by an installed pack; the message
                // names the language and the pack's size, and the
                // notification's action (isDownloadOfferError) opens the
                // Models screen. No download is ever automatic.
                is TranscriptionException.LanguagePackNotInstalled ->
                    context.getString(
                        R.string.tinyasr_pack_not_installed,
                        LanguageNames.displayNameIn(
                            error.language, context.resources.configuration.locales[0]),
                        error.sizeMB)
                // TASK-681: the LAN-offload failure classes; each carries its
                // own advice (budget tripped, box unreachable, server said no)
                // instead of the generic failure string.
                is TranscriptionException.RemoteTimeoutException ->
                    context.getString(
                        R.string.error_remote_timeout,
                        (RemoteOmnivoiceBackend.WALL_CLOCK_BUDGET_MS / 60000L).toInt())
                is TranscriptionException.RemoteUnreachableException ->
                    context.getString(R.string.error_remote_unreachable)
                is TranscriptionException.RemoteServerError ->
                    context.getString(R.string.error_remote_server, error.statusCode)
                // TASK-432: the pre-read duration refusal and every other
                // preprocessing failure reach users through the notification and
                // the Tasker reply; this branch routes them to localized advice.
                is PreprocessingError -> PreprocessingErrorMessages.localize(context, error)
                // TASK-568: the streaming failure wrapper keeps the original
                // exception as its cause; route through it so typed advice
                // still reaches the notification (the wrapper itself only
                // adds the decoded-of-total suffix at the caller).
                is PipelineFailure -> userFacingErrorMessage(context, error.cause ?: error)
                else -> context.getString(R.string.transcription_failed)
            }
        }
    }

    @Volatile
    private var lastPartialSaveMs: Long = 0L

    /**
     * TASK-785: ONE engine, ONE run at a time, across every execution
     * site. InferenceService serialized its own queue but nothing
     * serialized the SITES against each other; the Open Transcribe
     * provider (a bound service an external client can drive at any
     * moment) is the first site that can genuinely overlap an in-app run,
     * and two concurrent runs would interleave native decodes on one
     * recognizer, double-count the memory ceilings and fight over the
     * single partial-transcription seed. Existing callers never contend
     * (each already serializes its own requests), so the lock is invisible
     * to them; a request that arrives while another runs waits here,
     * BEFORE its heartbeat span arms, so an idle wait never reads as a
     * live run to the freezer classifier.
     */
    private val runMutex = Mutex()

    /**
     * TASK-699 stage 2 (code-review F1/F2): whether THIS run has written a
     * seed. The run-level heartbeat ticks only when this is set, so a run
     * that never seeds (subtitle import/extract, text LLM) costs no ticks,
     * and - the correctness half - a STALE seed left by an earlier crashed
     * run is NOT refreshed by an unrelated later run: the tick's timestamp
     * refresh would keep the dead run's recovery offer past the staleness
     * gate forever. Reset at [processRequest] entry; set by the two seed-write
     * sites ([updateInterimResult]'s throttled save and the first-pass
     * outcome save). TASK-1142: the flag became the seed's OWNING taskId,
     * so the clear is ownership-checked (a settling taskId that does not
     * own the armed seed leaves another live run's offer alone, the race
     * the [settleUserCancel] clearSeed boolean used to police by caller
     * discipline) and a second live run's arm cannot silently overwrite
     * the first owner's offer. Racy-by-design-adjacent: the serial service
     * queue owns runs, and the SubtitleChoiceTimeoutWorker concurrency is
     * the pre-existing single-seed-key assumption (see the stage-1 note).
     */
    @Volatile
    private var seedOwnerTaskId: String? = null

    /**
     * TASK-1037: THIS run carries a transcription session (a fresh run that
     * engaged one mid-pipeline, or any resumed stint). Set at the engage and
     * resume sites, reset at [processRequest] entry beside [seedOwnerTaskId],
     * and read by [updateInterimResult] to keep the run's hands off the
     * DataStore partial-transcription seed: the seed feeds the
     * interrupted-run dialog, a parked session has its own resume surface,
     * and a session text riding that slot would surface a false
     * "was interrupted" recovery offer for work that is merely paused (the
     * TASK-602 class the plan's correction 1 names).
     */
    @Volatile
    private var runIsSessionRun: Boolean = false

    /**
     * TASK-1084: the retranscribe flow's speaker-count hint (0 = auto),
     * assigned from the request inside [runMutex] and restored from the
     * session row for a resumed stint (TASK-1088; the resume intent carries
     * no hint). It reaches BOTH arms (the whole-file arm rides sherpa's
     * num_clusters, the windowed arm's Kotlin cut takes it in its params)
     * and is frozen into the session row at the engage.
     */
    @Volatile
    private var runSpeakerCountHint: Int = 0

    /**
     * TASK-1037 phase 4 review: THIS run was a session CANDIDATE at
     * dispatch (a probe-eligible long-audio request or any resume), known
     * before the two-pass fast pass could ever run. The fast pass's
     * fail-open arm (unreadable container metadata) is exactly a candidate
     * whose header later engages the session, so its first-pass seed write
     * must be suppressed by candidacy, not by engagement (which happens
     * one phase later): a parked session with an armed seed would raise
     * the interrupted-run dialog beside the paused notification (the
     * TASK-602 class). Reset beside [runIsSessionRun].
     */
    @Volatile
    private var runIsSessionCandidate: Boolean = false

    /**
     * TASK-1037: the cooperative-pause requests (task ids), honored at the
     * next chunk boundary of the named session's stint. The service's
     * ACTION_PAUSE_TASK handler writes here via requestSessionPause. The
     * boundary check CONSUMES the flag, so a stale request can never park
     * a later stint of the same task id. Concurrent map because the
     * service's delivery thread and the pipeline's IO collector run on
     * different threads.
     */
    private val sessionPauseRequested: MutableSet<String> =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())

    /** Phase 4 review: see the probe gate (the AMR arithmetic is there). */
    private val SESSION_PROBE_MIN_BYTES = 1_000_000L

    /**
     * TASK-1132: the in-flight run's accumulated-text source (lazy: the
     * multi-MB copy is made only if a user cancel actually asks for it),
     * keyed by the owning task id: the read discards a publication from
     * another run, because the extendsRow provenance guard at the read is
     * vacuous on an empty row and a stale publication consumed by a later
     * cancel would land the WRONG run's text. The pipelines publish their
     * in-scope accumulator here; the run is reset at [processRequest]
     * entry under the run mutex (serialized runs, so the field is always
     * THIS run's) and cleared in its finally so a finished marathon does
     * not pin its text (skipped on a cancel exit: the cancelled coroutine's context is inactive there, and the finally clears only when active).
     * Read ONLY from the caller's post-join settle ([settleUserCancel],
     * TASK-1074): by then the run's mutations have stopped for good, and
     * the id
     * key is the belt over the serialization assumption (a direct
     * concurrent processRequest, an Open Transcribe arrival, can have
     * re-published under its own id).
     * @Volatile: publish sites run on pipeline coroutines while the
     * cancel-side invoke() needs the latest publication visible without a
     * lock (a stale null would silently drop the full-text fallback).
     *
     * TASK-1074: the read moved OUT of the cancelled run's unwind into the
     * CALLER's settle ([settleUserCancel], after its cancelAndJoin). The
     * mutation-stop guarantee is the same and stronger (join waits for the
     * run's whole finally, not just the pipeline's emissions), and the
     * finally must NOT clear on a cancel exit or the settle would read
     * null: the finally skips the clear on a cancel exit (the cancelled
     * coroutine's context is inactive), the entry reset (the next run
     * under the lock) and the settle's own keyed clear are the two
     * consumers. A cancel whose caller never settles keeps the source
     * pinned until the next run's entry reset: rare (the settle is
     * NonCancellable), and bounded by the id-keyed discard guard.
     */
    private class RunAccumulatedText(val taskId: String, val source: () -> String?)

    @Volatile
    private var runAccumulatedTextSource: RunAccumulatedText? = null

    /** TASK-1132: the pipelines' publication of [runAccumulatedTextSource]. */
    internal fun publishRunAccumulatedText(taskId: String, source: () -> String?) {
        runAccumulatedTextSource = RunAccumulatedText(taskId, source)
    }

    /**
     * TASK-1037 phase 4: the task id owning a pausable session span right
     * now (null when none). Set at resume entry and at fresh engage, cleared
     * at stint end by the pipeline's finally: the boundary checks that
     * honor a pause exist only while a stint runs, so this is the gate that
     * keeps a stale Pause tap (between stints, after completion, on a
     * non-session task) from arming a flag the NEXT stint would park on.
     * TASK-1068: the windowed speaker pass re-arms it for the pass's span
     * (the pass has its own window-boundary check, and the long arm runs
     * 13-40 minutes on the device, so a Pause tap there is honored instead
     * of silently dropped); its finally applies the same residue
     * discipline. The serial queue means at most one span. ONE carrier, the
     * MutableStateFlow: [activeSessionTaskId] is its synchronous read (a
     * plain nullable String property getter, so any test double sees and
     * stubs a String, never a flow), [activeSessionTaskIdFlow] the
     * reactive one.
     */
    private val _activeSessionTaskIdFlow = MutableStateFlow<String?>(null)
    val activeSessionTaskIdFlow: kotlinx.coroutines.flow.StateFlow<String?> =
        _activeSessionTaskIdFlow.asStateFlow()
    val activeSessionTaskId: String? get() = _activeSessionTaskIdFlow.value

    /** Phase 6: 50 MB of headroom over the ~0.95 MB worst-row projection. */
    private val SESSION_ENGAGE_FREE_FLOOR_BYTES = 50L * 1024 * 1024

    /** Phase 6 device-leg: 60 s of tolerated decode shortfall (tag drift
     *  plus resampler fuzz) before the early-EOS guard parks the session. */
    private val DECODE_SHORTFALL_TOLERANCE_SAMPLES = 60L * SESSION_SAMPLE_RATE

    /** TASK-1043: a stint parks when its failed chunks are a STRICT
     *  majority (failed * NUMERATOR > processed); the doubled-comparison
     *  form keeps the arithmetic exact without integer division. */
    private val SESSION_MAJORITY_PARK_NUMERATOR = 2

    /**
     * TASK-1037 phase 6: the engage's free-space floor. A session run
     * writes its chunk rows and a final history row that measured around
     * 1.2 MB at the then-4h ceiling (TASK-1122 lifted the ceiling; the
     * floor still guards the same write class, now at marathon lengths);
     * on a nearly-full disk the honest degradation is NO session (the
     * transcription still runs; resume is simply not offered) rather than
     * a refusal or a mid-run disk failure losing the whole batch.
     * Unreadable stats fail OPEN (engage), the policy's standing
     * convention.
     */
    private fun sessionStoreHasFreeSpace(context: Context): Boolean {
        val free = runCatching {
            // The name twin of AppDatabase's builder literal; any name
            // resolves to the same databases/ parent, so a drift cannot
            // change the measured directory.
            val dbDir = context.getDatabasePath("anti_vocale_database").parentFile
                ?: return true
            android.os.StatFs(dbDir.absolutePath).availableBytes
        }.getOrNull() ?: return true
        // A non-positive answer is an unreadable stat, not an empty disk
        // (the JVM unit doubles return 0 for unstubbed framework reads):
        // fail open, the standing convention.
        if (free <= 0L) return true
        return free >= SESSION_ENGAGE_FREE_FLOOR_BYTES
    }

    private fun setActiveSessionTaskId(taskId: String?) {
        _activeSessionTaskIdFlow.value = taskId
    }

    /** Per-task timestamp of the last interim Room write (throttle, TASK-340 Fix 2b). */
    /**
     * TASK-1409 B2-fix (rule 3): task ids whose error close must KEEP the
     * session (the set-aside no-fallback resume arms: the session stays
     * restorable while the row carries the typed honest error). Consumed
     * by the next [logError] close for that id; a task id that never
     * errors is removed when the run succeeds (logSuccess deletes the
     * session anyway; a stale entry would only skip a no-op delete).
     */
    private val sessionsKeptOnError = mutableSetOf<String>()

    private val lastInterimRoomWriteMs = mutableMapOf<String, Long>()

    /**
     * Clock read ONLY by the interim-write throttle. Injectable so the throttle is
     * unit-testable; mocking System.currentTimeMillis statically is not viable (mockk
     * intercepts JVM-internal calls and recurses forever).
     */
    internal var throttleClock: () -> Long = System::currentTimeMillis

    /**
     * In-flight chunk limit. Production keeps the serial TASK-406 default; the
     * lazy semaphore reads this so the out-of-order join test can exercise
     * permits > 1 without a Dagger-provided constructor parameter.
     */
    internal var maxConcurrentChunks: Int = MAX_CONCURRENT_CHUNKS
    private val chunkSemaphore by lazy { Semaphore(maxConcurrentChunks) }

    /**
     * TASK-664 (GH #119): whether a chunk that decodes EMPTY gets the bounded
     * recovery ladder before it lands in the blank accounting. Always on in
     * production; the test seam pins the ladder-off contract (a blank stays a
     * blank at zero extra decodes) the same way maxConcurrentChunks does.
     */
    internal var emptyChunkRecoveryEnabled: Boolean = true

    /**
     * TASK-1409 close: the automatic engine fallback is OFF in production
     * until TASK-1418. A language-less [TranscriptionException.PackQuarantined],
     * a failed pack switch, and a below-threshold estimate each qualify an
     * engine that would deliver wrong-language text as success. The funnel
     * tests flip this seam on, the same contract as
     * [emptyChunkRecoveryEnabled].
     */
    internal var engineFallbackEnabled: Boolean = false

    /**
     * Processes a single transcription request.
     * All Android-specific side effects are delegated to [listener].
     *
     * @param context Android context needed for backend initialization (not stored)
     * @param cacheDir Cache directory for audio preprocessing (not stored)
     * @param coroutineScope Scope for launching background work (progress timer, calibration)
     */
    suspend fun processRequest(
        taskId: String,
        requestType: String,
        filePath: String?,
        /** The per-request overrides and frozen identity; see
         *  [RequestOverrides] for the boundary and the resume precedence. */
        overrides: RequestOverrides,
        queuePosition: Int,
        queueTotal: Int,
        context: Context,
        cacheDir: File,
        listener: TranscriptionListener,
        coroutineScope: CoroutineScope
    ): Result<String> {
        // TASK-699 stage 2: ONE heartbeat span for the whole run, the only
        // one left (the ten former per-stretch spans are stripped; see the
        // LadderRoutingContractTest count). seedOwnerTaskId resets inside the
        // lock so the tick judges THIS run's seeding, never a stale foreign
        // seed. It covers the pre-decode
        // stretches (accurate-model load, whole-file preprocessing) and
        // everything between, which the per-stretch chase kept missing. The
        // subtitle arms never seed (verified: no seed arming in their
        // scopes) so their stay inside the span is a no-op.
        return runMutex.withLock {
            // Run-scoped resets INSIDE the lock (Fable advisor review
            // 2026-12-01): a concurrent direct processRequest (Open
            // Transcribe, subtitle timeout) must not zero a running pass's
            // fields. Serialized here, each field is always THIS run's when
            // read. The hint coerces at the boundary: the extra is
            // externally suppliable and the whole-file arm already coerces.
            seedOwnerTaskId = null
            runIsSessionRun = false
            runIsSessionCandidate = false
            runSpeakerCountHint = overrides.speakerCountHint.coerceAtLeast(0)
            runAccumulatedTextSource = null
            try {
                withSeedHeartbeat(taskId) {
                    processRequestInner(
                        taskId, requestType, filePath, overrides,
                        queuePosition, queueTotal, context, cacheDir, listener, coroutineScope)
                }
            } finally {
                // TASK-1132: a finished run must not pin its multi-MB text.
                // TASK-1074: EXCEPT a cancel exit: the caller's settle reads
                // the accumulator after its cancelAndJoin, i.e. after this
                // finally. The cancelled coroutine's context is inactive
                // exactly then, so isActive is the gate (no flag needed).
                if (currentCoroutineContext().isActive) runAccumulatedTextSource = null
            }
        }
    }

    private suspend fun processRequestInner(
        taskId: String,
        requestType: String,
        filePath: String?,
        overrides: RequestOverrides,
        queuePosition: Int,
        queueTotal: Int,
        context: Context,
        cacheDir: File,
        listener: TranscriptionListener,
        coroutineScope: CoroutineScope
    ): Result<String> {
        // TASK-1089: the bundle's fields, unpacked once so the pipeline
        // below reads them as the plain names it always had. All of them
        // are consumed in this body (trackIndex by the subtitle arm,
        // senderName by the row write, speakerLabelsOverride by the
        // collectSpeakers gate); speakerCountHint is consumed at
        // processRequest entry above.
        val prompt = overrides.prompt
        val source = overrides.source
        val sourcePackage = overrides.sourcePackage
        val backendOverride = overrides.backendOverride
        val languageOverride = overrides.languageOverride
        val trackIndex = overrides.trackIndex
        val senderName = overrides.senderName
        val speakerLabelsOverride = overrides.speakerLabelsOverride
        val isShareRequest = source == InferenceService.SOURCE_SHARE

        // Log request start
        markProcessing(taskId)

        // TASK-1075: this method is deliberately a SMALL dispatcher. Its
        // former body compiled to 90,446 DEX code units with 578 catch
        // handlers; the windowed speaker pass's cancel unwind rides this
        // method's catch/finally (TASK-1172: SEGV at ExecuteSwitchImplCpp,
        // throw_dex_pc=155874 vs the 90,446-unit method), so the body now
        // lives in [runRequestMain] phases that return outcomes, and this
        // frame maps the outcome, rethrows cancellation (after the phase
        // cleanup) and owns the backendOverride unload.
        //
        // TASK-1409 B2 (criterion 3): the frame also owns the ENGINE
        // FALLBACK rerun. A Restart outcome rebuilds the state with the
        // fallback as the backendOverride (a request-scoped engine the
        // rerun owns and unloads like any override; the user's preference
        // is untouched) plus the fallbackFrom marker the success row
        // stamps. The arms fire only on marker-null runs, so the loop is
        // structurally one rerun deep (the rerun's own load failure fails
        // the note honestly instead of chaining engines).
        var state = RequestRunState(
            taskId = taskId,
            requestType = requestType,
            filePath = filePath,
            prompt = prompt,
            source = source,
            sourcePackage = sourcePackage,
            backendOverride = backendOverride,
            languageOverride = languageOverride,
            trackIndex = trackIndex,
            senderName = senderName,
            speakerLabelsOverride = speakerLabelsOverride,
            isShareRequest = isShareRequest,
            queuePosition = queuePosition,
            queueTotal = queueTotal,
            context = context,
            cacheDir = cacheDir,
            listener = listener,
            coroutineScope = coroutineScope,
            startTime = System.currentTimeMillis(),
            tinyasrPackDir = overrides.tinyasrPackDir,
        )
        var engineFallbackReruns = 0
        // TASK-1409 B2-fix (/simplify round): the bound is the INITIAL
        // queue size (each Restart shrinks its own remaining list, so
        // comparing against the shrinking value would refuse the last
        // candidate's rerun).
        var engineFallbackRerunBound = -1
        suspend fun consumeRestart(restart: RequestMainOutcome.Restart) {
            if (engineFallbackRerunBound < 0) {
                engineFallbackRerunBound = 1 + restart.remainingFallbacks.size
            }
            check(++engineFallbackReruns <= engineFallbackRerunBound) {
                "engine-fallback rerun loop (backend=${restart.backendOverride})"
            }
            state = state.forEngineFallbackRerun(
                restart.backendOverride, restart.fallbackFrom, restart.remainingFallbacks,
                restart.rerunTaskId)
        }
        while (true) {
            val outcome = runRequestMain(state)
            // TASK-1409 B2-fix2 (rule A): the funnel is the ONE fallback
            // owner. The phases NEVER decide a rerun themselves: the decode
            // fold asks [decideEngineFallback] before it surfaces anything
            // (inside [runFinalFunnel]), and the two outcomes that reach
            // this frame un-surfaced (a refused load, a thrown decode
            // error) ask it HERE, before [finishRequestOutcome] can report
            // them. Zero triggers outside this decision chain.
            val failure = when (outcome) {
                is RequestMainOutcome.LoadFailed -> outcome.error
                is RequestMainOutcome.Errored -> outcome.error
                is RequestMainOutcome.Restart -> null // already a rerun ask
                else -> null
            }
            if (failure != null) {
                decideEngineFallback(
                    state, failure,
                    fromLoadFailure = outcome is RequestMainOutcome.LoadFailed)
                    ?.let { restart ->
                        consumeRestart(restart)
                        continue
                    }
            }
            if (outcome is RequestMainOutcome.Restart) {
                consumeRestart(outcome)
                continue
            }
            return finishRequestOutcome(state, outcome)
        }
    }

    /**
     * TASK-1075: what [runRequestMain] hands the small caller
     * ([processRequestInner]). Cancellation is CARRIED here, never
     * rethrown from inside the extracted body and never converted to a
     * success: the small caller rethrows it after its own cleanup, so a
     * cancelled job never unwinds a giant catch-handler chain (the ART
     * switch-interpreter corruption this class of abort rides).
     */
    private sealed interface RequestMainOutcome {
        /** The body completed (or parked/short-circuited) with its final Result. */
        class Done(val result: Result<String>) : RequestMainOutcome

        /**
         * TASK-1409 B2-fix2 (rule A): the LOAD phase's failure, carried
         * UN-surfaced. The old load arm logged the error and notified the
         * listener itself; that reporting now lives in
         * [finishRequestOutcome] so the funnel's rerun decision (the loop
         * above) can see the failure BEFORE the user is told anything.
         */
        class LoadFailed(val error: Throwable) : RequestMainOutcome

        /**
         * TASK-1409 B2 (criterion 3): rerun the request on a FALLBACK
         * engine. Produced ONLY by [decideEngineFallback] (the funnel's
         * single decision: a TinyASR failure the engine cannot serve,
         * with an installed engine that covers the note's language). The
         * small caller rebuilds the state with the fallback as the
         * backendOverride plus the [fallbackFrom] marker the success row
         * stamps. The decision fires only on a run whose marker is null,
         * so the rerun is terminal as a chain of ONE, except the queue
         * walk (a rerun whose own load fails pops the next candidate).
         */
        class Restart(
            val backendOverride: String,
            val fallbackFrom: String,
            /** TASK-1409 B2-fix (rule 2): the candidates still untried;
             * the fallback owner's ordered walk. A rerun whose own load
             * fails pops the next candidate instead of failing the note
             * while the queue lasts (the rule's "if the first does not
             * load, the next is tried"). */
            val remainingFallbacks: List<String> = emptyList(),
            /** TASK-1409 B2-fix2 (rule C): the row the rerun writes when
             * it must NOT reuse the landed partial's row (null = rerun in
             * place, the no-session shape). */
            val rerunTaskId: String? = null,
        ) : RequestMainOutcome

        /** The caller's own cancellation: the job was already inactive when
         *  the CE reached the main frame (a live-job inner CE maps to
         *  [Errored] instead, TASK-1337). Rethrown by the small caller. */
        class Cancelled(val exception: CancellationException) : RequestMainOutcome

        /** OutOfMemoryError arm (an Error, not an Exception, so it needs its own channel). */
        class Oom(val error: OutOfMemoryError) : RequestMainOutcome

        /** Any other exception. */
        class Errored(val error: Exception) : RequestMainOutcome

        /** TASK-1075 code review: a non-OOM Error (StackOverflowError,
         *  LinkageError...). Never mapped to an error surface, exactly as
         *  before; [finishRequestOutcome] rethrows it after the
         *  backendOverride unload's finally has run. */
        class Unhandled(val error: Error) : RequestMainOutcome
    }

    /**
     * TASK-1075: [processRequestInner]'s run state, ONE object shared by
     * the extracted phases below (the same discipline as
     * [PipelineRunState]): the phases wrap their bodies in `with(state)`,
     * so the moved code reads exactly as it did when these were locals,
     * and each phase's suspend state machine keeps one live reference
     * instead of the whole request's spilled register set (the former
     * single method's 90,446-unit / 578-catch shape).
     */
    private class RequestRunState(
        val taskId: String,
        val requestType: String,
        val filePath: String?,
        val prompt: String,
        val source: String?,
        val sourcePackage: String?,
        val backendOverride: String?,
        val languageOverride: String?,
        val trackIndex: Int,
        val senderName: String?,
        val speakerLabelsOverride: Boolean?,
        val isShareRequest: Boolean,
        val queuePosition: Int,
        val queueTotal: Int,
        val context: Context,
        val cacheDir: File,
        val listener: TranscriptionListener,
        val coroutineScope: CoroutineScope,
        val startTime: Long,
        /** TASK-1409 B1-fix3 (review rule 6): the resumed session's FROZEN
         * tinyasr pack dir (null for every ordinary request). */
        val tinyasrPackDir: String? = null,
        /** TASK-1409 B2 (criterion 3): non-null on a FALLBACK rerun (the
         *  id names the backend that could not serve the note); the
         *  success write stamps it on the row. Also the one-rerun guard:
         *  the fallback arms only fire while this is null. */
        val engineFallbackFrom: String? = null,
        /** TASK-1409 B2-fix (rule 2): the fallback candidates still
         *  untried on THIS rerun; the owner's ordered walk. Empty on a
         *  fresh run. */
        val fallbackQueue: List<String> = emptyList(),
    ) {
        /**
         * TASK-1409 B2: the Restart outcome's rebuild. A fresh state (the
         * phase machine re-reads everything from the row and the DAOs),
         * with the fallback as the backendOverride, the marker set, and
         * the frozen tinyasr pack dropped: a fallback rerun is never a
         * frozen-pack resume (the quarantined-resume arm deletes the
         * session before it restarts). DELIBERATELY an explicit field list
         * over copy(): the class's mutable phase state (fastFirstPass,
         * resumeSession, the prefix-row caches...) must reset to its
         * defaults on the rerun, and copy() would carry the failed run's
         * values over. A future field added here decides consciously
         * whether the rerun starts fresh on it.
         */
        fun forEngineFallbackRerun(
            fallbackBackendId: String,
            failedBackendId: String,
            fallbackQueue: List<String> = emptyList(),
            rerunTaskId: String? = null,
        ) =
            RequestRunState(
                taskId = rerunTaskId ?: taskId,
                requestType = requestType,
                filePath = filePath,
                prompt = prompt,
                source = source,
                sourcePackage = sourcePackage,
                backendOverride = fallbackBackendId,
                languageOverride = languageOverride,
                trackIndex = trackIndex,
                senderName = senderName,
                speakerLabelsOverride = speakerLabelsOverride,
                isShareRequest = isShareRequest,
                queuePosition = queuePosition,
                queueTotal = queueTotal,
                context = context,
                cacheDir = cacheDir,
                listener = listener,
                coroutineScope = coroutineScope,
                startTime = startTime,
                engineFallbackFrom = failedBackendId,
                fallbackQueue = fallbackQueue,
            )

        /** TASK-1037: the resume arm's session row, read once at the gate. */
        var resumeSession: TranscriptionSessionEntity? = null
        /** The session-eligibility probe's duration when it ran. */
        var probedDurationSeconds: Double? = null
        /** TASK-1128: the would-be session identities (header and measured arms). */
        var sessionRun: SessionRunContext? = null
        var measuredSessionRun: SessionRunContext? = null
        /** TASK-584: the first pass's recorded skip verdict. */
        var dualSkip: DualRefinementPolicy.SkipOutcome? = null
        /** GH #43: the fast first pass's result (null = none ran). */
        var fastFirstPass: FirstPassOutcome? = null
        var phase2BackendId: String = ""
        var phase2Name: String? = null
        /** The request's elapsed ms at the post-pass boundary (the funnel logs it). */
        var duration = 0L
        /** Design F4: the accurate load failure when a first pass exists. */
        var f4LoadFailure: Throwable? = null
        /** TASK-1108: the backend the entry load actually resolved. */
        var runBackendId: String? = null
        /** TASK-546 AC3: the language pin snapshot taken at load time. */
        var runLanguagePin: String = "auto"
        var collectSpeakers = false
        var resumePrefixRows: List<SessionChunkEntity> = emptyList()
        var resumeBankRows: List<SessionChunkEntity> = emptyList()
        var completingResume = false
        var postPassCrashed = false
        /** The decode dispatch's result (the fold and post-passes consume it). */
        var result: Result<TranscriptionResult> = Result.failure(IllegalStateException("unreachable"))
        /** GH #83: the decode's speaker timeline, set by the dispatch's collector. */
        var speakerTimeline: SpeakerTimeline? = null
        /** TASK-1058: the timeline-absent skip token. */
        var speakerSkipToken: String? = null
        /** True when the delivered text came from the fast first pass. */
        var deliveredFromFirstPass = false
        /** The post-pass chain's output. */
        var delivered: Result<TranscriptionResult> = Result.failure(IllegalStateException("unreachable"))
        /** The speaker-labeling block's output (the final funnel folds it). */
        var speakerLabeled: Result<TranscriptionResult> = Result.failure(IllegalStateException("unreachable"))
    }

    /**
     * TASK-1075: the extracted body of the former [processRequestInner],
     * phase by phase. Each phase returns null to continue or a terminal
     * [RequestMainOutcome]; the three catches convert throws (including
     * cancellation) into outcomes instead of unwinding out of here.
     */
    private suspend fun runRequestMain(state: RequestRunState): RequestMainOutcome =
        try {
            runSubtitleArms(state)?.let { return it }
            runEngagementGate(state)?.let { return it }
            runFirstPassAndLoad(state)?.let { return it }
            runDecodeDispatch(state)?.let { return it }
            runPostPassChain(state)?.let { return it }
            runSpeakerLabeling(state)?.let { return it }
            runFinalFunnel(state)
        } catch (e: CancellationException) {
            // TASK-1337: the same isActive gate the pipeline phase's CE arm
            // in [runPipelinedDecode] uses decides here (the gate is the
            // shared piece; this arm adds the failure-close policy). A CE
            // while THIS request's job is still live is an inner
            // cancellation (a child scope or timeout aborting at a
            // suspension point, the second CE class [decodeResultCatching]'s
            // KDoc enumerates): nobody cancels the job, so nobody ever runs
            // the settle the Cancelled arm assumes, and the rethrow would
            // self-cancel the service's task job with no listener terminal,
            // parking the row in PROCESSING until the cold-start sweep.
            // Close it through the failure arms instead. A CE with the job
            // no longer active is the caller's own cancel (user tap, batch,
            // scope teardown; isActive is already false in Cancelling, so a
            // user cancel can never be mistaken for this error path): keep
            // the rethrow, the cancelling caller settles.
            if (currentCoroutineContext().isActive) {
                RequestMainOutcome.Errored(e)
            } else {
                RequestMainOutcome.Cancelled(e)
            }
        } catch (e: OutOfMemoryError) {
            RequestMainOutcome.Oom(e)
        } catch (e: Exception) {
            // TASK-1409 B2-fix2 (rule A): NO fallback decision here. A
            // NativeError thrown out of a TinyASR decode (a begin/push/
            // finish refusal the engine answered without aborting) rides
            // this arm to the SMALL CALLER, whose loop asks the ONE funnel
            // decision ([decideEngineFallback]) before anything is
            // surfaced; every other exception keeps its surface there.
            RequestMainOutcome.Errored(e)
        } catch (e: Error) {
            // TASK-1075 code review: the other Errors (StackOverflowError,
            // LinkageError, UnsatisfiedLinkError...) were never surfaced by
            // the former single method either, but its finally DID run the
            // backendOverride unload on them. Carrying them as an outcome
            // routes them through [finishRequestOutcome], whose finally
            // unloads exactly as before; the arm rethrows, never mapping
            // an Error to an error surface.
            RequestMainOutcome.Unhandled(e)
        }

    /**
     * TASK-1075 phase: the two subtitle arms (import and embedded-text
     * extraction), the body's former head. Body moved verbatim; the early
     * returns carry [RequestMainOutcome.Done] now.
     */
    private suspend fun runSubtitleArms(state: RequestRunState): RequestMainOutcome? {
        with(state) {
                // TASK-677 (GH #92 import half): a handed subtitle FILE imports as
                // the transcript: the lenient parser turns cues into TimedSegments,
                // no model loads, and the row is honestly labeled subtitle-sourced.
                // A file that yields no cues is a hard error; the ASR fallback
                // below cannot help a text file.
                if (requestType == "subtitle_import") {
                    return RequestMainOutcome.Done(processSubtitleImportRequest(
                        taskId = taskId,
                        filePath = filePath,
                        sourcePackage = sourcePackage,
                        isShareRequest = isShareRequest,
                        startTime = startTime,
                        context = context,
                        listener = listener,
                    ))
                }

                // Subtitle mode: extract embedded text subtitles WITHOUT loading any model. On
                // extraction failure (null/blank), fall back to the normal audio/ASR path below
                // rather than reporting an error. This branch must run BEFORE ensureBackendLoaded
                // so a missing model never blocks a subtitle hit.
                if (requestType == "subtitles") {
                    val subtitleResult = processSubtitleRequest(
                        taskId = taskId,
                        filePath = filePath,
                        trackIndex = trackIndex,
                        source = source,
                        sourcePackage = sourcePackage,
                        isShareRequest = isShareRequest,
                        startTime = startTime,
                        context = context,
                        cacheDir = cacheDir,
                        listener = listener,
                        coroutineScope = coroutineScope,
                        queuePosition = queuePosition,
                        queueTotal = queueTotal,
                        prompt = prompt,
                        backendOverride = backendOverride
                    )
                    // Non-null result = the subtitle path resolved the request (success OR a
                    // fallback-driven error already reported to the listener). Null = extraction
                    // yielded nothing and the caller should run ASR — handled below.
                    if (subtitleResult != null) return RequestMainOutcome.Done(subtitleResult)
                }
                return null
        }
    }

    /**
     * TASK-1075 phase: the resume gate and the session-eligibility probe.
     * The former body's engagement bookkeeping up to the measured-engage
     * context; returns terminal only on the no-progress-resume stop.
     */
    private suspend fun runEngagementGate(state: RequestRunState): RequestMainOutcome? {
        with(state) {
                // GH #43 (design D6): the two-pass first pass. Runs the fast
                // streaming backend as phase 1 for instant visible text; phase 2
                // below (the unmodified single-model path) refines it. Phase 1
                // never touches the result funnel: no logSuccess, no onSuccess,
                // no Tasker reply. Its text rides the row as interim, exactly
                // like today's streaming partials.
                // F0 guard: any unexpected exception in the phase-1 machinery
                // (eligibility, load, streaming pass) degrades to the normal
                // single-model run; phase 1 may never break a request.
                // F1/F3 tokens land here when phase 1 attempted but degraded.
                //
                // TASK-1037 (GH #190): RESUMED stints take NO first pass (the
                // simplify F1 rule; a fresh-engage candidate KEEPS it: the
                // VAD path relies on it for speaker labels). The first pass
                // would park its own whole-file text on the row (phase-2
                // partials are suppressed under it, so the parked row could
                // no longer show the session's checkpointed text), and a
                // resumed stint's
                // backendOverride disqualifies it anyway, which would silently
                // drop the refinement relationship at the second stint. The
                // duration probe pays one metadata open only for candidates
                // (audio, file-backed, session-eligible origin); its result
                // also decides the engage, so the skip and the engage cannot
                // disagree. A probe that fails open (null duration) runs the
                // first pass as today and NEVER engages a session: the header
                // arm requires the dispatch candidacy this block builds, so
                // unreadable metadata means no resumable session (the engage
                // gate and this comment now agree).
                resumeSession = runCatching { sessionDao.getSession(taskId) }.getOrNull()
                // TASK-1409 B2-fix2 (rule A): the quarantined-resume gate
                // keeps ONLY the completeness check. A session frozen on a
                // pack the engine closed the app on cannot resume (the
                // identity freeze refuses a cross-model stitch), so its
                // frozen-pack LOAD will fail with the typed set-aside
                // verdict and the FUNNEL decides what happens next (the
                // rerun on a covering engine, landing the saved text on a
                // NEW row, or the honest kept-session error). A session
                // whose decode already reached the file's true end (the
                // same equality the completing-resume arm derives at the
                // decode dispatch) still delivers from the chunk store:
                // the refused load serves only a decode, and a complete
                // decode has nothing left to decode.
                if (this.resumeSession != null &&
                    this.resumeSession!!.backendId == BuiltInBackendIds.TINYASR &&
                    TinyAsrPackQuarantine.isQuarantined(context, this.resumeSession!!.modelPath) &&
                    sessionDecodeIsComplete(taskId, this.resumeSession!!)
                ) {
                    Log.w(TAG, "Session $taskId is frozen on the set-aside pack " +
                        "${this.resumeSession!!.modelPath} but its decode is complete; " +
                        "delivering from the chunk store")
                    return null
                }
                // TASK-1075: a local capture of the once-read row, so the moved
                // body's null-checked member reads keep their smart casts.
                val resumeSession = this.resumeSession
                // TASK-1046: a zero-progress park on record means the previous
                // stint decoded to the real end and STILL fell short of the
                // recorded total (the duration tag overstates the content).
                // Another resume cannot make progress; close as kept-text
                // partial instead of looping the user through a park/resume
                // cycle that only a Cancel could end. Lives HERE (the resume
                // arm both the direct path and the service drain hydrate
                // through), beside the completing check below.
                if (resumeSession != null && resumeSession.noProgressParkCount >= 1) {
                    return stopResumeKeepingText(taskId,
                        "Resume stopped: the previous resume made no progress " +
                            "(the file's duration tag overstates its content); the recovered text is kept",
                        context, ::IllegalStateException)
                }
                if (resumeSession != null) {
                    runIsSessionRun = true
                    // TASK-1088: the resume intent holds only the task id; the
                    // stint's hint is the row's frozen count (entity KDoc).
                    // Coerced like the entry path: a corrupt row must not feed
                    // a negative count into sherpa's num_clusters.
                    runSpeakerCountHint = resumeSession.speakerCountHint.coerceAtLeast(0)
                    // Phase 4 review: candidacy is dispatch knowledge (resume or a
                    // probe-eligible request), set before any pass can write.
                    runIsSessionCandidate = true
                }
                // The probe's duration value rides down to the TASK-450 gate
                // (efficiency round): a session-candidate request with VAD on
                // would otherwise pay the same container-metadata open twice.
                var probedSessionIdentity: SessionRunContext? = null
                sessionRun =
                    if (resumeSession == null && requestType == "audio" && !filePath.isNullOrEmpty() &&
                        source != null && source != OpenTranscribeProviderService.SOURCE_OPENTRANSCRIBE
                    ) {
                        // TASK-1075: the guard above established non-null; the
                        // capture restores the former smart cast on the field.
                        val filePath = this.filePath!!
                        // Phase 4 review (efficiency): the container-metadata
                        // probe costs one retriever open, and the short-file
                        // majority can never engage a session; the size floor
                        // skips it for them. 1 MB sits below the smallest
                        // possible SESSION_MIN_SECONDS file (AMR-NB 4.75 kbit/s
                        // packs 30 minutes into ~1.05 MB), so nothing eligible
                        // is misclassified short by the floor.
                        val probeWorth = java.io.File(filePath).length() >= SESSION_PROBE_MIN_BYTES
                        if (probeWorth) {
                            probedDurationSeconds = runCatching {
                                audioPreprocessor.getAudioDuration(filePath)
                            }.getOrNull()
                        }
                        val longEnough = probedDurationSeconds
                            ?.let { it >= AudioDurationPolicy.SESSION_MIN_SECONDS } == true
                        // Built once for both consumers: the header engage (when
                        // longEnough) and the measured engage below. A separate
                        // reference, not a separate identity: the measured arm
                        // stays a distinct context slot regardless.
                        if (probedDurationSeconds != null) probedSessionIdentity = SessionRunContext(
                            // TASK-1230 (review round 2): the pin is NOT resolved
                            // here. The phase-2 backend is unknown at probe time
                            // (a refinement pin can still swap it), so resolving
                            // against the requested backend could both misrecord
                            // and change a resumed run's decode; the identity's
                            // pin is stamped at load time below, from the same
                            // snapshot the History row records.
                            languagePin = runLanguagePin,
                            source = source,
                            sourcePackage = sourcePackage,
                            senderName = senderName)
                        if (longEnough) probedSessionIdentity else null
                    } else null
                if (sessionRun != null) runIsSessionCandidate = true
                // TASK-1128 (GH #91 class): the measured engage. Built whenever
                // the probe READ a duration: the probe and the header read the
                // container through different code paths and can disagree on
                // the same lying tag, so the header arm may decline even when
                // sessionRun exists (probe over the floor, header under it).
                // The pipeline's measured arm is the FALLBACK for every case
                // where the header engage did not fire, engaging on the DECODED
                // seconds once they cross the threshold (the one authority the
                // lie cannot reach). This context is deliberately separate from
                // sessionRun: candidacy that engages later must not flip
                // runIsSessionCandidate now, or every probe-readable run would
                // lose the first-pass seed below the engage point. A null probe
                // (unreadable metadata) builds nothing: unreadable metadata
                // keeps the documented no-session behavior above.
                measuredSessionRun = probedSessionIdentity
                return null
        }
    }

    /**
     * TASK-1409 B2 (/simplify round): the gate's ONE stop-resume-keeping-
     * text close, shared by the no-progress guard and the quarantined
     * resume's no-fallback arm. ORDER IS LOAD-BEARING (the 2026-11-25
     * zombie-row review finding): the row is PROCESSING here (markProcessing
     * promoted it out of PAUSED) and the close-as-partial arm closes PAUSED
     * rows only, so without the park-back the guarded UPDATE matches
     * nothing and the row is left a zombie in-flight entry while the
     * session rows are deleted.
     */
    private suspend fun stopResumeKeepingText(
        taskId: String,
        reason: String,
        context: Context,
        failure: (String) -> Exception,
    ): RequestMainOutcome.Done {
        Log.w(TAG, reason)
        runCatching { logDao.parkProcessingAsPaused(taskId, null) }
            .onFailure { Log.w(TAG, "Gate park write failed for $taskId", it) }
        closeSessionAsPartial(taskId, reason, context)
        return RequestMainOutcome.Done(Result.failure(failure(reason)))
    }

    /**
     * TASK-1075 phase: the two-pass first pass, the accurate backend's
     * load, the pre-decode model credit and the load-failure return.
     */
    private suspend fun runFirstPassAndLoad(state: RequestRunState): RequestMainOutcome? {
        with(state) {
                // Simplify review F1: the two-pass skip applies ONLY to resumed
                // stints (definitively pipelined). A fresh-engage candidate that
                // ends up on the VAD path (Gemma, Canary, VAD toggle on) keeps
                // its first pass and speaker labels: no session is engaged there
                // and the skips' rationale (parked text, partial timeline)
                // does not apply.
                fastFirstPass = if (resumeSession != null) {
                    Log.i(TAG, "Resumed session stint (TASK-1037): two-pass first pass skipped")
                    null
                } else runCatching {
                    runRefinementFirstPass(
                        taskId = taskId, requestType = requestType, backendOverride = backendOverride,
                        languageOverride = languageOverride,
                        filePath = filePath, prompt = prompt, queuePosition = queuePosition,
                        queueTotal = queueTotal, context = context, cacheDir = cacheDir,
                        listener = listener, coroutineScope = coroutineScope,
                        onSkipped = { outcome -> dualSkip = outcome },
                    )
                }.onFailureRethrowingCancel {
                    // TASK-584 review: an unexpected failure AFTER a skip was
                    // recorded left the degradation unreported on the row (the
                    // run degraded but carried no skip verdict); keep whatever
                    // skip the machinery had already recorded.
                    if (dualSkip == null) {
                        dualSkip = DualRefinementPolicy.SkipOutcome.plain(
                            DualRefinementPolicy.SKIP_FAST_MACHINERY_FAILED)
                    }
                    Log.w(TAG, "First pass machinery failed; single-model run", it)
                }.getOrNull()
                val requestedBackendId = backendOverride ?: preferencesManager.transcriptionBackend.first()
                // TASK-740 (GH #127): the pin the first pass carried out (read
                // only when the two-pass was a candidate); applied as the
                // phase-2 backend, never diverting a single-model run.
                val refineBackendOverride = fastFirstPass?.refinePin
                phase2BackendId = refineBackendOverride ?: requestedBackendId
                // Derived lazily (only when the two-pass ran) and defensively:
                // the derivation reads backend state that an early-failing run
                // (no file, load refusal) never reached, and a failure here must
                // degrade to a skipped status line, never fail the run.
                phase2Name = fastFirstPass?.let {
                    runCatching { displayNameForBackend(context, phase2BackendId) }.getOrNull()
                }
                if (phase2Name != null) {
                    // Phase transition: the row keeps the first-pass text; the
                    // notification says what is happening now (the design's
                    // "Refining with <model>..." line).
                    runCatching {
                        listener.onStatusUpdate(context.getString(R.string.refining_status, phase2Name))
                    }
                }

                // Ensure the correct backend is loaded. TASK-740: the pin replaces
                // the active preference here; WITHOUT a pin the null flows on so
                // the loader re-reads the preference itself (passing the resolved
                // phase2BackendId would freeze this line's earlier read and change
                // mid-run semantics after a Settings flip during phase 1).
                // TASK-909/904: a successful sibling switch is stamped on the
                // request's row (the History note renders from this flag).
                // TASK-1358: the drift snapshot is read BEFORE the load so a
                // flag armed by THIS request's own load must not stamp the
                // current row; it stays armed for the next one. TASK-1381 made
                // every remaining arm site callback-gated, so none can fire
                // between the snapshot and the consumer on this lane; the
                // ordering stays as a defensive pin (the callback-less arms
                // fire on other lanes or before this read, where the
                // consumer's entry-id keying keeps them off this row).
                val driftFlaggedBeforeLoad =
                    preferencesManager.healedPathDrift.first().contains(phase2BackendId)
                val loadResult = ensureBackendLoaded(
                    context, refineBackendOverride ?: backendOverride, languageOverride,
                    onSiblingSwitch = { runCatching { logDao.setSwitchedToSibling(taskId) } },
                    tinyasrPackDir = tinyasrPackDir)
                // GH #45 / TASK-734/TASK-463: the credit writes AFTER the load's
                // path resolution (which persists the corrected variant path) and
                // BEFORE the decode: the failure row and the F4 arm keep the
                // name, and the name is the variant that actually loaded, not the
                // stale saved one. Metadata only: rethrow cancellation (the
                // contract above), never break the run for the credit.
                runCatching {
                    // TASK-1409 B1-fix2 (review rule 2b): on a SUCCESSFUL
                    // load the name DERIVES from the load's own outcome: a
                    // TinyASR run's pack can move inside
                    // ensureBackendLoaded, so the RESIDENT engine's model
                    // path names the pack. B1-fix3 (review rule 3): the
                    // resident contributes ONLY that path; the IDENTITY is
                    // phase2BackendId (Cohere loads through the "llm"
                    // instance, and crediting the resident id named the
                    // Gemma lane, breaking the TASK-842 duplicate guard's
                    // hash+name key). A FAILED load keeps the pre-load name
                    // (the F4/failure arms' rule: the resident may still be
                    // the fast engine, never the name of what did not
                    // decode). Inside the runCatching: the name derivation
                    // is metadata-only, so an unreadable preference
                    // degrades to a missing name, never a failed run.
                    val creditName = if (loadResult.isSuccess) {
                        // Only the TinyASR pack reads the resident's path
                        // (the one backend whose pack moves mid-run); a
                        // blank resident path is no claim at all.
                        val residentPackPath = if (phase2BackendId == BuiltInBackendIds.TINYASR) {
                            backendManager.getActiveBackend()?.getModelPath()
                                ?.takeIf { it.isNotBlank() }
                        } else {
                            null
                        }
                        displayNameForBackend(context, phase2BackendId, residentPath = residentPackPath)
                    } else {
                        phase2Name ?: displayNameForBackend(context, phase2BackendId)
                    }
                    logDao.setModelName(taskId, creditName)
                }.onFailureRethrowingCancel()
                // TASK-1358: the one-shot healed-path drift flag. A text-pass
                // heal or an auto-resolution over a non-blank saved path may
                // have left this entry's saved path on a variant the user
                // never chose; the FIRST transcription of the flagged entry
                // tells its row and consumes the flag (the pre-load snapshot:
                // only a PRE-EXISTING flag spends here). Transcript-row types
                // only (the LogEntity type mapping at the success write is
                // the same audio-or-subtitles pair): a text request produces
                // no transcript row, and a subtitles request reaches the load
                // only through its ASR fallback (the happy path extracts
                // embedded text before any backend). Gated on a successful
                // load so neither a failed request nor an F4 fast-pass
                // degradation consumes the flag on a row the flagged entry
                // never produced. Runs whether the load reloaded or served
                // warm: the flag can predate the warm engine.
                if ((requestType == "audio" || requestType == "subtitles") &&
                    loadResult.isSuccess && driftFlaggedBeforeLoad) {
                    consumeHealedPathDrift(phase2BackendId, taskId)
                }
                // TASK-1108 review: snapshot the resolved backend id at LOAD time
                // for the mid-stint NotInitialized self-heal's closure (the same
                // load-time-snapshot discipline as the language pin below): a
                // heal must reload THIS run's backend, never re-read a preference
                // that a mid-run Settings flip may have moved (the TASK-545
                // misattribution class).
                runBackendId = backendManager.getActiveBackend()?.id ?: backendOverride

                // TASK-546 AC3 review F2: snapshot the pin at LOAD time, when the
                // engine's language is decided. Reading the preference at success
                // time (a minute later on a long run) would pin the row with a
                // Settings change made mid-run that the decode never used (the
                // TASK-545 misattribution class).
                // TASK-1230: the snapshot conditions on the phase-2 backend (the
                // one about to decode), so a backend that ignores language
                // records "auto" instead of the pin it never read.
                runLanguagePin = resolvedLanguagePin(context, phase2BackendId, languageOverride)
                // Design F4: the accurate model failed to load but a complete
                // first pass exists. recoverFirstPass below routes it through the
                // SAME funnel as F5 (punctuation and summary included), so both
                // degradation arms deliver identically.
                f4LoadFailure = if (loadResult.isFailure && fastFirstPass != null)
                    loadResult.exceptionOrNull() else null
                if (f4LoadFailure != null) {
                    // TASK-1230 (review round 2): F4 ships the FIRST pass's text,
                    // so the recorded pin follows the backend that actually
                    // decoded it (the fast pass's id rides its processing
                    // context), not the phase-2 load that failed.
                    fastFirstPass?.processing?.backendId?.let { fastId ->
                        runLanguagePin = resolvedLanguagePin(context, fastId, languageOverride)
                    }
                }
                // TASK-1230 (review round 2): the session identity's pin is this
                // SAME snapshot, stamped here because the probe could not know
                // the phase-2 backend; the engaged session and the History row
                // can never disagree, and a resume replays a pin the frozen
                // backend actually consumed.
                sessionRun = sessionRun?.copy(languagePin = runLanguagePin)
                measuredSessionRun = measuredSessionRun?.copy(languagePin = runLanguagePin)
                if (loadResult.isFailure && f4LoadFailure == null) {
                    val error = loadResult.exceptionOrNull()!!
                    // TASK-1409 B2-fix2 (rule A): the load phase decides
                    // NOTHING about a rerun and surfaces NOTHING here. The
                    // two non-fallback concerns the arm still owns:
                    //
                    // completeness FIRST. A session whose decode already
                    // reached the file's true end has nothing left to
                    // decode: the run continues, the completing-resume arm
                    // delivers from the chunk store, the failed tinyasr
                    // load costs nothing. (The engagement gate checks the
                    // same equality before the frozen pack can even be
                    // handed down; this is the belt for the load-time
                    // refusal paths.)
                    val resumableSession = resumeSession
                    if (resumableSession != null &&
                        resumableSession.backendId == BuiltInBackendIds.TINYASR &&
                        sessionDecodeIsComplete(taskId, resumableSession)
                    ) {
                        Log.w(TAG, "TinyASR load refused but " +
                            "$taskId's decode is complete; delivering from the chunk store")
                        return null
                    }
                    // A TRANSIENT load error (the shared readability
                    // verdict: a dir the engine could not read right now)
                    // deletes NOTHING: the note fails honestly, the session
                    // (if any) stays restorable, and a later note or Resume
                    // retries. The funnel's predicate refuses a maybe.
                    if (error is TranscriptionException.UnreadableModelLoad) {
                        Log.w(TAG, "TinyASR load failed transiently; nothing deleted", error)
                    }
                    // The failure rides UN-surfaced to the funnel
                    // ([finishRequestOutcome] reports it; the small
                    // caller's loop offers the rerun first).
                    return RequestMainOutcome.LoadFailed(error)
                }
                return null
        }
    }

    /**
     * TASK-1075 phase: the decode dispatch. The speaker-timeline collector
     * seam, the resume chunk-store read, the completing-resume derivation,
     * the audio/text backend dispatch (the former `when` block) and the
     * parked-stint (SessionPaused) interception.
     */
    private suspend fun runDecodeDispatch(state: RequestRunState): RequestMainOutcome? {
        with(state) {
                // TASK-1075: local captures (smart casts, see the gate phase);
                // all three are stable since their writing phase returned.
                val resumeSession = this.resumeSession
                val fastFirstPass = this.fastFirstPass
                val f4LoadFailure = this.f4LoadFailure
                // GH #45/TASK-734: the credit is written pre-decode above (the
                // success-site rewrite was a duplicate of the same derivation).

                // GH #83: the decode's speaker timeline for the optional
                // speaker-labeling pass (retained chunks are references only;
                // the concatenated copy is built lazily inside the pass, after
                // ASR releases its own working set). The fast first pass passes
                // no collector.
                speakerTimeline = null
                // TASK-1060.6: the request-scoped override wins (the History
                // row's identify-speakers action forces the pass on a run whose
                // global toggle is off; null keeps the preference read, the
                // languageOverride idiom).
                collectSpeakers = speakerLabelsOverride
                    ?: runCatching {
                        preferencesManager.speakerLabelsEnabled.first()
                    }.getOrDefault(false)

                // TASK-1037: the resume arm's ONE chunk-store read, shared by the
                // completeness decision below and the pipeline's prefill (the
                // run owns this task id and the runMutex serializes writers, so
                // a dispatch-time read is exactly what the pipeline would read
                // moments later; the checkpoint sink only writes after it).
                // TASK-1077: the read is the WHOLE table for the task now, so the
                // already-decoded tail past a failed (rowless) chunk can bank
                // instead of re-decoding; the prefix walk rides
                // [SessionDao.contiguousPrefixFrom] over the same list and the
                // bank rows are everything anchored at or past the prefix end.
                if (resumeSession != null) {
                    val allRows = runCatching { sessionDao.getChunks(taskId) }.getOrDefault(emptyList())
                    resumePrefixRows = sessionDao.contiguousPrefixFrom(allRows)
                    val prefixEnd = resumePrefixRows.lastOrNull()?.endSample ?: 0L
                    resumeBankRows = allRows.filter { it.startSample >= prefixEnd }
                } else {
                    resumePrefixRows = emptyList()
                    resumeBankRows = emptyList()
                }


                // TASK-1037: a resumed session whose chunk store already covers
                // the whole file is a stint that died during the post-passes
                // (the COMPLETING state). Completeness is derived from the DATA
                // (prefix end vs the actual total recorded at the COMPLETING
                // transition), never from the state string the cold-start
                // recovery already rewrote to PAUSED_SYSTEM. Equality, not
                // reach: before that transition the total is the engage-time
                // container claim, and an under-reporting tag (GH #91 class,
                // TASK-1128) puts that claim BELOW the real content, so a
                // prefix merely REACHING it proves nothing about the audio
                // remaining (the killed stint would deliver as a silently
                // truncated transcript). Both values come from the same decoded
                // sample counter at the transition, so a rewritten total equals
                // the prefix end exactly.
                completingResume = resumeSession != null && resumeSession.totalOutputSamples
                    ?.let { total -> (resumePrefixRows.lastOrNull()?.endSample ?: 0L) == total } == true
                // The last checkpoint zeroes crashAtOffsetCount, so a count on a
                // completing resume means a native crash or low-memory kill AFTER
                // the decode finished, inside the post-passes: rerunning the
                // speaker pass (the heaviest of them) would die the same way on
                // every Resume, so that resume delivers unlabeled.
                postPassCrashed = completingResume && (resumeSession?.crashAtOffsetCount ?: 0) > 0

                result = when {
                    // A completing resume skips the decode entirely, rebuilds
                    // the result from the chunk rows and lets the post-pass
                    // chain below rerun exactly once at this true end (the
                    // plan's "resume skips decode and reruns post-passes" state
                    // row).
                    completingResume && resumeSession != null ->
                        completedSessionFromStore(taskId, resumeSession, resumePrefixRows, context).also {
                            // TASK-1060.4: no decode runs here, so the pass re-decodes the file.
                            // The session row is the resume's source of truth for the path
                            // (non-null by schema), so a delivery hydrated without one
                            // cannot fail an already-complete transcript.
                            if (collectSpeakers && !postPassCrashed) speakerTimeline = SpeakerTimeline.Windowed(
                                SpeakerTimeline.Reason.RESUMED_SESSION,
                                resumeSession.totalOutputSamples, resumeSession.filePath)
                        }
                    requestType == "audio" -> if (f4LoadFailure != null) {
                        recoverFirstPass(fastFirstPass!!, f4LoadFailure,
                            DualRefinementPolicy.SKIP_REFINE_LOAD_FAILED)
                    } else {
                        val phase2 = processAudioRequest(
                            taskId = taskId,
                            filePath = filePath,
                            prompt = prompt,
                            queuePosition = queuePosition,
                            queueTotal = queueTotal,
                            context = context,
                            cacheDir = cacheDir,
                            listener = listener,
                            coroutineScope = coroutineScope,
                            // The first-pass text stays on the row; phase 2's
                            // growing partials must not overwrite it (design D6).
                            emitInterim = fastFirstPass == null,
                            // TASK-681: the override must reach the LAN-offload
                            // arm too (its language is a request field).
                            languageOverride = languageOverride,
                            // TASK-1108 review: pin the heal to the backend the
                            // entry load actually resolved (captured after it, not
                            // re-read from the preference at heal time: a mid-run
                            // Settings flip must not silently switch models
                            // mid-transcript, the TASK-545 misattribution class
                            // completedSessionFromStore freezes against).
                            reEnsureBackend = {
                                // B1-fix4 (review rule 5): the heal reloads
                                // the pack the SESSION runs on NOW. The
                                // frozen val captured at dispatch names the
                                // pack the stint STARTED on; a mid-stint
                                // language switch has since moved the run
                                // onto another pack, and rewinding to the
                                // frozen one killed every later chunk. B2
                                // (review residual 1): the resident engine
                                // answers a path ONLY while it is still
                                // ready (the real backend's getModelPath
                                // returns null exactly in the NotInitialized
                                // state this heal fires in), so the
                                // authoritative source is the pack-switch
                                // callback's own write: the session row the
                                // switch re-freezes through
                                // SessionDao.updateModelPath. The resident
                                // path stays the first probe (correct and
                                // free while the engine holds its pack); the
                                // frozen pack is the last fallback when no
                                // session row answers either (a non-session
                                // run never switched).
                                val resident = backendManager.getActiveBackend()
                                val currentPack = resident
                                    ?.takeIf { it.id == runBackendId }
                                    ?.getModelPath()?.takeIf { it.isNotBlank() }
                                    ?: runCatching { sessionDao.getSession(taskId)?.modelPath }
                                        .getOrNull()?.takeIf { it.isNotBlank() }
                                ensureBackendLoaded(context, runBackendId, languageOverride,
                                    onSiblingSwitch = { runCatching { logDao.setSwitchedToSibling(taskId) } },
                                    tinyasrPackDir = currentPack ?: tinyasrPackDir)
                            },
                            // TASK-1037: the session identity (fresh or resumed)
                            // rides to the pipeline with the dispatch-time prefix
                            // rows (the one chunk-store read).
                            resumeSession = resumeSession,
                            resumePrefixRows = resumePrefixRows,
                            resumeBankRows = resumeBankRows,
                            sessionRun = sessionRun,
                            measuredSessionRun = measuredSessionRun,
                            probedDurationSeconds = probedDurationSeconds,
                            // TASK-1060.4: a resumed stint holds only its tail,
                            // so the pipeline hands it the windowed arm, which
                            // re-decodes the whole file.
                            collectSamples = if (collectSpeakers) {
                                { timeline -> speakerTimeline = timeline }
                            } else null,
                        )
                        if (fastFirstPass == null) {
                            phase2
                        } else {
                            phase2.fold(
                                onSuccess = { refined ->
                                    refinementFoldSuccess(fastFirstPass, refined)
                                },
                                onFailure = { failure ->
                                    if (failure is SessionPaused) {
                                        // Code review: the sentinel must pass
                                        // THROUGH the fold unrecovered; letting
                                        // recoverFirstPass convert it to a
                                        // first-pass SUCCESS would delete the
                                        // session and lose the pause.
                                        Result.failure(failure)
                                    } else {
                                        // Design F5: deliver through the same funnel.
                                        recoverFirstPass(fastFirstPass, failure,
                                            DualRefinementPolicy.SKIP_REFINE_INFERENCE_FAILED)
                                    }
                                },
                            )
                        }
                    }
                    else -> processTextRequest(prompt)
                }

                // TASK-1037: the parked-stint sentinel exits HERE, at one site
                // ahead of every error surface (the fold below is the
                // false-error path the plan's risk table pins by test: no
                // logError row, no error notification, no Tasker reply, no
                // silent-model demotion). The parking writes land inside
                // [parkSessionAtBoundary].
                (result.exceptionOrNull() as? SessionPaused)?.let { paused ->
                    parkSessionAtBoundary(taskId, paused.accumulatedText, context)
                    return RequestMainOutcome.Done(Result.failure(paused))
                }
                return null
        }
    }

    /**
     * TASK-1075 phase: the post-pass chain. The duration snapshot, the
     * repetition collapse, paragraph breaks, the punctuation and summary
     * passes (the chain that maps the decode RESULT before the fold).
     */
    private suspend fun runPostPassChain(state: RequestRunState): RequestMainOutcome? {
        with(state) {
                duration = System.currentTimeMillis() - startTime

                // TASK-276: the punctuation pass maps the RESULT before the fold, so
                // the returned value, the log row and the notification all carry the
                // same final text. It runs exactly once at this single funnel for
                // every decode path (pipeline, parallel, VAD-progressive); text
                // requests are the LLM's own output and take no pass.
                // TASK-121.4: the summary pass chains AFTER it and only attaches
                // metadata; the delivered text is whatever the punctuation pass
                // left (or the raw transcript when it skipped).
                // TASK-672: the repetition-loop collapse sits between the two, so
                // the summary judges the collapsed text, not the loop.
                // TASK-698: the post-pass chain (collapse, punctuation, summary) is
                // one silent stretch (SUMMARY_BUDGET_MS alone is 8x the staleness
                // gate). TASK-699 stage 2: the run-level span covers the chain;
                // the former per-chain span is gone.
                delivered =
                    if (requestType == "audio" && result.isSuccess) {
                        // Captured once here (not re-read inside the pass): the
                        // backend that produced this result. The queue is serial,
                        // so nothing else has swapped it since the ASR finished.
                        // Guard-review finding (pre-existing on the F5 arm): when
                        // the delivered text came from the FAST first pass, the
                        // producer is the fast model, not the still-active
                        // accurate one; with the LLM selected the polish would
                        // otherwise be skipped on non-LLM text.
                        deliveredFromFirstPass =
                            result.getOrNull()?.firstPass?.skipOutcome != null
                        val asrBackendId = when {
                            deliveredFromFirstPass ->
                                result.getOrNull()?.firstPass?.processing?.backendId
                                    ?: backendManager.getActiveBackend()?.id
                            else -> backendManager.getActiveBackend()?.id
                        }
                        if (asrBackendId == null) result
                        else result
                            .map { applyRepetitionCollapse(it) }
                            // TASK-910: BEFORE the punctuation pass (review:
                            // the pass rewords the text without updating the
                            // cues, so a post-pass alignment gate would fail on
                            // the mainstream polished path and the feature would
                            // silently no-op). Here text and cues still agree;
                            // the punctuation pass then chunks at the breaks and
                            // rejoins with its own \n\n (fenced), preserving
                            // them, and its per-chunk word-acceptance guards the
                            // words on either side.
                            .map { applyParagraphBreaks(it) }
                            .map { applyPunctuationPass(context, asrBackendId, it, listener) }
                            .map { applySummaryPass(context, it, listener) }
                    } else result
                return null
        }
    }

    /**
     * TASK-1075 phase: the speaker-labeling block. The skip tokens, the
     * native-labels gate and the retained/windowed pass with its
     * SpeakerPassPaused park (the TASK-1068 post-stint pause boundary).
     */
    private suspend fun runSpeakerLabeling(state: RequestRunState): RequestMainOutcome? {
        with(state) {
                // GH #83: the optional speaker-labeling pass. Runs on the same
                // timeline the cues were assembled on (the concatenated
                // preprocessed chunks), labels each cue by speech-time voting,
                // and can only ADD metadata: any failure logs and delivers the
                // unlabeled result, never breaking the run.
                // TASK-600 F13: an honest skip reason. The log names the decode
                // path ONLY when a decode actually delivered and the pass had
                // something to skip; a failed run (memory refusal, decode error,
                // pipeline exception) never decoded, so nothing was skipped and
                // the old blanket line misattributed those failures to the path.
                // TASK-1060.4: over-budget streaming runs, TASK-728 abandonments
                // and resumed sessions no longer land here; they hand the
                // windowed arm. TASK-1091: VAD-segmented whole-file runs hand it
                // too, which leaves the TASK-681 offload arm (nothing decodes on
                // the phone) as the one local-success shape without a timeline.
                deliveredFromFirstPass =
                    result.getOrNull()?.firstPass?.skipOutcome != null
                // TASK-1058: the skip token a timeline-absent run stamps on its
                // delivered result (the row's localized caption). A crash after
                // the post-passes is a resumed-session class; the other causes
                // (dual-refinement fallback, remote offload) share the honest
                // no-timeline caption.
                speakerSkipToken = null
                if (collectSpeakers && speakerTimeline == null && requestType == "audio" &&
                    delivered.isSuccess && delivered.getOrNull()?.text?.isNotBlank() == true
                ) {
                    val cause = when {
                        postPassCrashed ->
                            "the previous stint died in the post-passes by native crash or low-memory kill " +
                                "(${resumeSession?.crashAtOffsetCount} since the last checkpoint)"
                        deliveredFromFirstPass ->
                            "dual-refinement fallback to the first pass, whose decode collects none"
                        else -> "TASK-681 remote-offloaded"
                    }
                    Log.i(TAG, "Speaker labels skipped: no sample timeline reached this pass ($cause)")
                    speakerSkipToken = if (postPassCrashed)
                        SpeakerTimeline.SKIP_RESUMED_STINT
                    else SpeakerTimeline.SKIP_NO_TIMELINE
                }
                // TASK-872 gate round: a backend whose output carries its own
                // speaker attribution (VibeVoice's literal "Speaker N:" lines)
                // must not get the app's labels ON TOP of them (double labeling
                // on every cue). Placed AFTER the no-timeline skip above so this
                // skip carries its own honest reason line instead of being
                // misattributed to the timeline-absent causes (the TASK-600 F13
                // family); the flag is a live getter over the loaded path, so
                // either placement reads the same post-re-init engine.
                // Round 2: the PRODUCER decides, not the ACTIVE backend (the
                // same class the punctuation pass guards against above): on the
                // dual-refinement degradation arms the delivered text comes from
                // the FAST first-pass model while the active backend is the
                // phase-2 one; keying on the active backend would skip the pass
                // on text with NO native labels of its own. The fast producer
                // never emits native labels, so first-pass delivery never skips.
                val producerEmitsNativeLabels = !deliveredFromFirstPass &&
                    backendManager.getActiveBackend()?.emitsNativeSpeakerLabels == true
                // delivered.isSuccess: a failed run never decoded, so nothing
                // was skipped (the TASK-600 F13 rule).
                if (producerEmitsNativeLabels && speakerTimeline != null && delivered.isSuccess) {
                    Log.i(TAG, "Speaker labels skipped: the delivered text carries native speaker labels (TASK-872)")
                    speakerTimeline = null
                    speakerSkipToken = SpeakerTimeline.SKIP_NATIVE_LABELS
                }
                // TASK-698: diarization (plus the first-use model download) is a
                // silent stretch. TASK-699 stage 2: the run-level span covers it.
                // TASK-1068: a pause honored INSIDE the windowed pass unwinds
                // here as [SpeakerPassPaused] (CancellationException-shaped, so
                // [degradeTo] rethrows it instead of degrading the transcript).
                // The catch is the post-pass park: the decode is complete and
                // checkpointed (the session sits in COMPLETING), the delivered
                // text is the store's assembly, so parking hands the run to the
                // completing-resume arm, which skips the decode and reruns the
                // post-passes from the store on Resume. Same contract as the
                // stint park's interception above: no logError, no error
                // surface, no demotion; the run's backendOverride finally still
                // runs, since a return does not skip it.
                speakerLabeled = try {
                    if (!delivered.isSuccess) delivered
                    else when (val timeline = speakerTimeline) {
                        is SpeakerTimeline.Retained ->
                            applySpeakerLabels(context, delivered, timeline, listener)
                        is SpeakerTimeline.Windowed ->
                            // A timeline exists only for a file decode; the
                            // source path rides on the timeline itself.
                            applyWindowedSpeakerLabels(context, taskId, delivered, timeline, listener)
                        // TASK-1058: a timeline-absent delivery stamps its skip
                        // token; a labeled run carries none (the common case:
                        // skip the byte-identical copy, simplify efficiency
                        // round 2026-12-07).
                        null ->
                            if (speakerSkipToken == null) delivered
                            else delivered.map { it.copy(speakerSkipReason = speakerSkipToken) }
                    }
                } catch (e: SpeakerPassPaused) {
                    speakerTimeline = null
                    // Review (2026-12-07): the park's landing must never wipe
                    // the interim text the stint already wrote. The store
                    // assembly swallows a read failure to empty (the sick-disk
                    // class, TASK-1133), so the DELIVERED text backstops an
                    // empty store read. The two are NOT the same text: the
                    // store copy is the RAW per-chunk decode; the delivered
                    // result carries the polish chain's output. The fallback
                    // lands the polished class on the row (the better text);
                    // do not read this asymmetry away.
                    val parkedText = assembledSessionTextOf(taskId)
                        .takeIf { it.isNotEmpty() }
                        ?: delivered.getOrThrow().text
                    parkSessionAtBoundary(taskId, parkedText, context)
                    return RequestMainOutcome.Done(Result.failure(e))
                }
                // The retained chunks must not outlive the pass.
                speakerTimeline = null
                return null
        }
    }

    /**
     * TASK-1075 phase: the final funnel. The success/failure fold over
     * [RequestRunState.speakerLabeled] (logSuccess/onSuccess on one arm,
     * the failure writeback and listener.onError on the other) and the
     * delivered text return.
     */
    private suspend fun runFinalFunnel(state: RequestRunState): RequestMainOutcome {
        with(state) {
                // TASK-1409 B2-fix2 (rule A): the funnel asks FIRST. Every
                // decode-side failure arrives here as a RETURNED result
                // (thrown ones ride Errored to the small caller's loop,
                // which asks the same decision); before ANY row write,
                // listener call or notification, the ONE decision owner
                // says whether TinyASR cannot serve this note and an
                // installed engine can. A rerun replaces the outcome; no
                // error is surfaced for a note that is about to transcribe.
                speakerLabeled.exceptionOrNull()?.let { failure ->
                    decideEngineFallback(state, failure, fromLoadFailure = false)
                        ?.let { return it }
                }
                speakerLabeled.fold(
                    onSuccess = { transcriptionResult ->
                        // F8 (review): the delivered text is the FAST model's when
                        // refinement failed; credit it, not the accurate one.
                        if (transcriptionResult.firstPass?.skipOutcome != null) {
                            // F8 credit by DISPLAY name: the Logs model column
                            // renders verbatim, so a raw backend id must never
                            // reach it (loop arm newly routes completed phase-2
                            // runs through here too).
                            fastFirstPass?.processing?.backendId?.let { fastId ->
                                // The suspend derivation stays OUTSIDE the catch so
                                // a cancellation unwinds here, not at the next
                                // suspension point (review F8).
                                val name = displayNameForBackend(context, fastId)
                                runCatching { logDao.setModelName(taskId, name) }
                            }
                        }
                        // TASK-583 (GH #110): the dual arms skip on loops; a
                        // single-model run delivered loop text as a clean SUCCESS.
                        // Evaluate the delivered text here (policy: see the
                        // repetitionSuspected field).
                        val loopSuspected = transcriptionResult.firstPass == null &&
                            RepetitionLoopDetector.detect(transcriptionResult.text) != null
                        if (loopSuspected) {
                            Log.w(TAG, "Single-model repetition loop suspected on the delivered transcript (TASK-583)")
                        }
                        logSuccess(
                            taskId,
                            transcriptionResult.text,
                            duration,
                            isShareRequest = isShareRequest,
                            transcriptionResult.isPartial,
                            transcriptionResult.failedChunkCount,
                            rawTranscript = transcriptionResult.rawTranscript,
                            summary = transcriptionResult.summary,
                            summarySkipReason = transcriptionResult.summarySkipReason,
                            speakerSkipReason = transcriptionResult.speakerSkipReason,
                            segments = transcriptionResult.segments,
                            processing = transcriptionResult.processing
                                ?.withRefinement(
                                    refinedFrom = fastFirstPass?.processing?.takeIf {
                                        transcriptionResult.firstPass?.skipOutcome == null
                                    },
                                    skipOutcome = transcriptionResult.firstPass?.skipOutcome
                                        ?: dualSkip,
                                )
                                ?.let { if (loopSuspected) it.copy(repetitionSuspected = true) else it },
                            detectedLanguage = transcriptionResult.detectedLanguage,
                            languagePin = runLanguagePin,
                            firstPassTranscript = when {
                                // F4/F5 delivered the first pass AS the final text:
                                // no duplicate block; the caption carries the story.
                                transcriptionResult.firstPass?.skipOutcome != null -> null
                                else -> transcriptionResult.firstPass?.text
                            }
                        )
                        // TASK-1409 B2-fix2 (rule A): the fallback stamp
                        // lands BEFORE the listener hears success. The
                        // service's result notification reads the
                        // persisted stamp synchronously inside onSuccess
                        // (readEngineFallbackStamp), so a stamp written
                        // after the call raced the notification's read and
                        // the fallback note went missing from the surface
                        // that most often shows it. Metadata only, the
                        // same contract the old post-hoc write carried: a
                        // failed stamp never fails a delivered run.
                        engineFallbackFrom?.let { from ->
                            runCatching { logDao.setEngineFallbackFrom(taskId, from) }
                                .onFailure { Log.w(TAG, "Engine-fallback row stamp failed for $taskId", it) }
                        }
                        listener.onSuccess(taskId, transcriptionResult.text, isShareRequest, sourcePackage, duration,
                            confidence = transcriptionResult.confidence,
                            detectedLanguage = transcriptionResult.detectedLanguage,
                            isPartial = transcriptionResult.isPartial,
                            failedChunkCount = transcriptionResult.failedChunkCount,
                            streamedWithoutVad = transcriptionResult.streamedWithoutVad,
                            segments = transcriptionResult.segments,
                            repetitionSuspected = loopSuspected,
                            // GH #43: which fast model the text refined from, or
                            // the not-refined sentinel (F4/F5 delivery).
                            refinementOutcome = when {
                                transcriptionResult.firstPass?.skipOutcome != null ->
                                    DualRefinementPolicy.NOT_REFINED
                                // TASK-601: the contract is the fast model's DISPLAY
                                // name (formatted into the localized "Refined from
                                // %1$s"); the raw catalog id was reaching every
                                // locale's notification.
                                else -> fastFirstPass?.processing?.backendId
                                    ?.let { displayNameForBackend(context, it) }
                            }
                        )
                    },
                    onFailure = { rawError ->
                        // TASK-1409 close (review point 4): the final fold
                        // applies the SAME set-aside verdict mapping the
                        // load funnel does, so a decode-phase PackQuarantined
                        // (the covering switch's set-aside refusal) surfaces
                        // with the Models-tab action and the localized row
                        // copy instead of the raw English path-bearing
                        // ModelLoadError message.
                        val error = mapTinyAsrSetAsideVerdict(rawError, languageOverride)
                        val logMsg = error.message ?: "Unknown error"
                        // TASK-568: the decoded-at-failure context (written by the
                        // streaming catches) must survive this writeback, so no
                        // elapsed duration here; the notification instead GAINS
                        // the decoded-of-total sentence when the failure carries it.
                        // The streaming path already persisted the rich context
                        // (chunks, durations, backend) inside pipelineFailed; a
                        // second persist here would clobber it with the all-null
                        // shape, so only non-streaming failures write their own.
                        if (error !is PipelineFailure) {
                            persistFailureContext(taskId, error, context)
                        }
                        // TASK-679: the decode-side memory refusal rides the result
                        // (not a throw); it reaches this fold as InsufficientMemory.
                        // TASK-1364: isMemoryBreadcrumbFailure, so the gate-less
                        // post-OOM wrap does not double-record over its own catch.
                        if (isMemoryBreadcrumbFailure(error)) {
                            recordMemoryBreadcrumb(
                                context, error, filePath,
                                requestBackendId = backendOverride
                                    ?: backendManager.activeBackendId.value)
                        }
                        val blankError = error as? TranscriptionException.NoTranscriptionProduced
                        var userMsg = userFacingErrorMessage(context, error)
                        // TASK-1409 close (review point 4): the set-aside
                        // family's row carries the localized copy, never
                        // the raw English message with the pack path.
                        logError(taskId, if (blankError?.noSpeech == true ||
                            carriesLocalizedRowCopy(error)
                        ) userMsg else logMsg)
                        if (error is PipelineFailure) {
                            DecodedOfTotalFormat.format(context, error.decodedSeconds, error.totalSeconds)
                                ?.let { userMsg += " $it" }
                        }
                        val isNoModel = isNoModelConfiguredError(error)
                        listener.onError(taskId, listenerErrorCode(error, "INFERENCE_ERROR"),
                            userMsg, isShareRequest, isNoModel, duration,
                            isMemoryFailure = isMemoryClassFailure(error),
                            isDecodeError = isDecodeFamilyError(error),
                            noSpeech = blankError?.noSpeech == true,
                            isDownloadOfferError = isDownloadOfferError(error),
                            isSetAsideError = error is TranscriptionException.TinyAsrCrashUnrecoverable)
                    }
                )

                return RequestMainOutcome.Done(delivered.map { it.text })
        }
    }

    /**
     * TASK-1075: the small caller's outcome mapping. The former
     * [processRequestInner] catches live here as outcome arms; the
     * backendOverride unload keeps its finally contract (every exit,
     * including the cancellation rethrow, exactly as before).
     */
    private suspend fun finishRequestOutcome(
        state: RequestRunState,
        outcome: RequestMainOutcome,
    ): Result<String> {
        val result: Result<String> = try {
            when (outcome) {
                is RequestMainOutcome.Done -> outcome.result
                // TASK-1409 B2: the small caller's loop consumes Restart
                // before returning; reaching here is a dispatcher bug.
                is RequestMainOutcome.Restart -> throw IllegalStateException(
                    "Restart outcome reached finishRequestOutcome (backend=${outcome.backendOverride})")
                is RequestMainOutcome.LoadFailed -> handleLoadFailure(state, outcome.error)
                is RequestMainOutcome.Cancelled -> {
                    // TASK-1074: NO Room work here. The cancellation decision lives
                    // with the caller that cancelled the job: a user cancel settles
                    // from ITS live scope after cancelAndJoin ([settleUserCancel]),
                    // a scope teardown (service stop, system kill) settles nothing
                    // and leaves the session ACTIVE for SuspendedRunRecovery (the
                    // TASK-1037 invariant). Inside the cancelled coroutine a Room
                    // write would itself be cancelled anyway (the marker channel
                    // existed only to route around that), so the catch keeps only
                    // the non-Room throttle-key cleanup and the exit flag that
                    // keeps the accumulator alive for the caller's settle.
                    // TASK-1075: the rethrow now happens HERE, in a small frame,
                    // instead of unwinding the former giant handler chain.
                    lastInterimRoomWriteMs.remove(state.taskId)
                    throw outcome.exception
                }
                is RequestMainOutcome.Oom -> handleRequestOom(state, outcome.error)
                is RequestMainOutcome.Errored -> handleRequestError(state, outcome.error)
                is RequestMainOutcome.Unhandled -> throw outcome.error
            }
        } finally {
            if (state.backendOverride != null) {
                try {
                    backendManager.unloadActiveBackend()
                } catch (_: Exception) {
                }
            }
        }
        return result
    }

    /**
     * TASK-1409 B2-fix2 (rule A): the LOAD failure's surfacing, moved out
     * of the load phase so the funnel's rerun decision (the small
     * caller's loop) could see the failure before anything was reported.
     * The verdict mapping the old arm applied when no fallback engine
     * covers the note lives HERE: the corrupt/missing verdicts keep their
     * own re-download surface, a set-aside pack becomes the honest
     * TinyAsrCrashUnrecoverable verdict (the frozen session stays
     * restorable and the row parks PAUSED with the true error), and every
     * other uncovered load failure keeps the no-model class.
     */
    private suspend fun handleLoadFailure(state: RequestRunState, raw: Throwable): Result<String> {
        with(state) {
            // The verdict mapping is the TINYASR no-fallback story; every
            // other backend's load failure surfaces its own raw verdict,
            // and so do the classes with their own designed surfaces (the
            // corrupt/missing re-download copy, the transient refusal,
            // the language refusals with the pick-a-language error and
            // the download offer). ONE when, each class listed once.
            val error = when {
                phase2BackendId != BuiltInBackendIds.TINYASR -> raw
                raw is TranscriptionException.PackQuarantined -> {
                    val quarantined = raw as TranscriptionException.PackQuarantined
                    val languageHint = quarantined.language ?: languageOverride
                    // TASK-1420: with the seam OFF the candidate walk was
                    // never consulted, so the no-fallback claim would be a
                    // guess about installed engines; only the ON arm ran it.
                    Log.w(TAG, if (engineFallbackEnabled) {
                        "TinyASR load refused a set-aside pack and no " +
                            "installed fallback covers $languageHint"
                    } else {
                        "TinyASR load refused a set-aside pack and the engine fallback is off"
                    }, raw)
                    mapTinyAsrSetAsideVerdict(raw, languageHint)
                }
                raw is TranscriptionException.UnreadableModelLoad ||
                    raw is TranscriptionException.CorruptModelFiles ||
                    raw is TranscriptionException.MissingModelFiles ||
                    raw is TranscriptionException.LanguageNotAvailable ||
                    isDownloadOfferError(raw) -> raw
                raw is TranscriptionException.ModelLoadError ||
                    raw is TranscriptionException.NotInitialized -> {
                    Log.w(TAG, if (engineFallbackEnabled) {
                        "TinyASR load failed and no fallback engine is installed"
                    } else {
                        "TinyASR load failed and the engine fallback is off"
                    }, raw)
                    TranscriptionException.NotInitialized()
                }
                else -> raw
            }
            val userMsg = userFacingErrorMessage(context, error)
            val logMsg = "Failed to load backend: ${error.message}"
            val duration = System.currentTimeMillis() - startTime
            val isNoModel = isNoModelConfiguredError(error)
            persistFailureContext(taskId, error, context)
            // TASK-679: a memory-class load refusal (the opt-in pre-flight)
            // leaves the breadcrumb naming who was resident and which load
            // was refused; harmless no-op for every other load error.
            // TASK-1364: the gate-less wrap of a real OOM is excluded
            // here (isMemoryBreadcrumbFailure): its own catch already
            // recorded the real OOM.
            if (isMemoryBreadcrumbFailure(error)) {
                recordMemoryBreadcrumb(
                    context, error, filePath,
                    requestBackendId = backendOverride
                        ?: preferencesManager.transcriptionBackend.first())
            }
            // TASK-1409 B2-fix2 (rule C): a resumed session frozen on the
            // set-aside pack with no covering engine parks the row PAUSED
            // with the true error (the resume re-armed it as PROCESSING;
            // an unwritten row would render in-flight forever) and the
            // session stays RESTORABLE for a later Retry.
            if (error is TranscriptionException.TinyAsrCrashUnrecoverable &&
                resumeSession?.backendId == BuiltInBackendIds.TINYASR
            ) {
                sessionsKeptOnError.add(taskId)
                runCatching { logDao.parkProcessingAsPaused(taskId, userMsg) }
                    .onFailure { Log.w(TAG, "Failed to park $taskId back to PAUSED", it) }
                Log.w(TAG, "Resume $taskId frozen on the set-aside pack and no " +
                    "installed fallback covers ${error.language}; " +
                    "the row parks PAUSED and the session stays restorable")
            } else {
                // TASK-1409 close (review point 4): the set-aside family
                // writes the LOCALIZED copy on the row (no raw English
                // "Model load failed: ... <path>"); the technical detail
                // stays in logcat.
                logError(taskId,
                    if (carriesLocalizedRowCopy(error)) userMsg else logMsg,
                    duration)
            }
            listener.onError(taskId, listenerErrorCode(error, "BACKEND_LOAD_FAILED"),
                userMsg, isShareRequest, isNoModel, duration,
                isMemoryFailure = isMemoryClassFailure(error),
                isDownloadOfferError = isDownloadOfferError(error),
                isSetAsideError = error is TranscriptionException.TinyAsrCrashUnrecoverable)
            return Result.failure(error)
        }
    }

    /** TASK-1075: the former OOM catch arm, moved verbatim. */
    private suspend fun handleRequestOom(state: RequestRunState, e: OutOfMemoryError): Result<String> {
        with(state) {
                // TASK-396: OOM is an Error, not an Exception; without this catch it
                // escapes processRequest unhandled and the user sees a crash instead
                // of the memory advice. Keep this handler lean (the heap is exhausted):
                // reuse the existing logError/listener paths, map to the dedicated
                // string, and bail.
                Log.e(TAG, "Out of memory during transcription", e)
                // TASK-679: the breadcrumb FIRST (a synchronous write; every later
                // line in this handler could itself die on the exhausted heap and
                // the process may not survive the request at all).
                recordMemoryBreadcrumb(
                    context, e, filePath,
                    requestBackendId = backendOverride ?: backendManager.activeBackendId.value)
                val duration = System.currentTimeMillis() - startTime
                persistFailureContext(taskId, e, context)
                logError(taskId, "OutOfMemoryError")
                // TASK-631: the advice differs by protection state. With protection
                // OFF (default) the notification's action offers to enable it; with
                // protection ON it already tried the guard and the advice must be
                // close apps / smaller model, not "enable what is enabled". The
                // localized text travels as errorMessage (the service no longer
                // swaps the string for this code).
                val protectionOn = preferencesManager.memoryProtection.first()
                val oomMessage = context.getString(
                    if (protectionOn) R.string.error_oom_transcription_protected
                    else R.string.error_oom_transcription)
                listener.onError(taskId, "OUT_OF_MEMORY", oomMessage, isShareRequest, false, duration,
                    isMemoryFailure = !protectionOn)
                return Result.failure(TranscriptionException.InsufficientMemory(oomMessage))
        }
    }

    /** TASK-1409 B1: the failure is a TinyASR download offer (the heard
     *  language covered only by a NON-installed pack); the error
     *  notification's action opens the Models screen. The twin of
     *  [isMemoryClassFailure] / [isDecodeFamilyError] at the onError seam. */
    private fun isDownloadOfferError(e: Throwable): Boolean =
        e is TranscriptionException.LanguagePackNotInstalled

    /**
     * TASK-1409 B1-fix (review rule 7c): the typed language refusals ride
     * their own listener code, so the Open Transcribe bridge answers the
     * contract's UNSUPPORTED_LANGUAGE for them instead of UNEXPECTED. Other
     * errors keep the caller's vocabulary (BACKEND_LOAD_FAILED,
     * INFERENCE_ERROR); nothing matches on those strings besides the Tasker
     * reply prefix.
     */
    private fun listenerErrorCode(e: Throwable, fallback: String): String =
        if (e is TranscriptionException.LanguageNotAvailable || isDownloadOfferError(e))
            TranscriptionListener.ERROR_CODE_UNSUPPORTED_LANGUAGE else fallback

    /** TASK-1075: the former generic-Exception catch arm, moved verbatim. */
    private suspend fun handleRequestError(state: RequestRunState, e: Exception): Result<String> {
        with(state) {
                Log.e(TAG, "Error processing request", e)
                val duration = System.currentTimeMillis() - startTime
                val errorMsg = e.message ?: "Unknown error"
                persistFailureContext(taskId, e, context)
                logError(taskId, errorMsg)
                // TASK-606 R5 (round 15): route through the shared funnel (its
                // WedgeAbortException arm carries the localized string; every
                // other error keeps the raw message this catch always sent).
                val userMsg = if (e is WedgeAbortException) {
                    userFacingErrorMessage(context, e)
                } else {
                    errorMsg
                }
                listener.onError(taskId, "PROCESSING_ERROR", userMsg, isShareRequest, false, duration,
                    isDecodeError = isDecodeFamilyError(e))
                return Result.failure(e)
        }
    }

    // ---- Subtitle Extraction ----

    /**
     * Handles `requestType == "subtitles"`: extract embedded subtitle text without loading
     * any ASR model, and fall back to the normal ASR path when extraction yields nothing.
     *
     * @return `Result.success(text)` when subtitle text was produced and reported to
     *         [listener]; `Result.failure(...)` when the fallback ASR path itself failed
     *         (already reported to [listener]); `null` to signal the caller to run the
     *         normal ASR path (extraction returned null/blank). The `null` sentinel keeps
     *         the fallback's listener.onSuccess/onError calls in ONE place (the caller's
     *         result.fold) instead of duplicating them here.
     */
    private suspend fun processSubtitleRequest(
        taskId: String,
        filePath: String?,
        trackIndex: Int,
        source: String?,
        sourcePackage: String?,
        isShareRequest: Boolean,
        startTime: Long,
        context: Context,
        cacheDir: File,
        listener: TranscriptionListener,
        coroutineScope: CoroutineScope,
        queuePosition: Int,
        queueTotal: Int,
        prompt: String = "",
        backendOverride: String?
    ): Result<String>? {
        if (filePath.isNullOrEmpty() || trackIndex < 0) {
            Log.w(TAG, "subtitle request missing filePath or trackIndex (filePath=$filePath, trackIndex=$trackIndex) — falling back to ASR")
            listener.onStatusUpdate(context.getString(R.string.subtitle_fallback_status))
            return null
        }

        val text = try {
            SubtitleExtractor.extractToText(filePath, trackIndex)
        } catch (e: Exception) {
            Log.w(TAG, "Subtitle extraction threw — falling back to ASR", e)
            null
        }

        if (text.isNullOrBlank()) {
            Log.w(TAG, "subtitle extraction null/blank for trackIndex=$trackIndex — falling back to ASR")
            listener.onStatusUpdate(context.getString(R.string.subtitle_fallback_status))
            return null
        }

        // Extraction succeeded: report exactly as the audio success path does, then return.
        val duration = System.currentTimeMillis() - startTime
        // TASK-677 AC#5: the row must read as subtitle-sourced, not as ASR
        // output with a missing model (the History model line derives from
        // this marker; no modelName is ever written on this path).
        logSuccess(
            taskId, text, duration, isPartial = false, failedChunkCount = 0,
            processing = ProcessingContext(decodePath = ProcessingContext.DECODE_PATH_SUBTITLE_TRACK),
        )
        listener.onSuccess(
            taskId,
            text,
            isShareRequest,
            sourcePackage,
            duration,
            confidence = null,
            detectedLanguage = null,
            isPartial = false,
            failedChunkCount = 0
        )
        return Result.success(text)
    }

    /**
     * TASK-677 (GH #92 import half): requestType "subtitle_import". The
     * handed .srt/.vtt file becomes the transcript: cues preserved as
     * [TimedSegment] with the file's own segmentation (no re-segmentation,
     * AC#3), routed through the standard success funnel so History, the
     * result notification, auto-save and the timed exports all see the
     * cues. The row carries the subtitle_import processing context and no
     * model name (AC#5: not ASR output). A parse that yields no cues fails
     * the request; there is no fallback that could help a text file.
     */
    private suspend fun processSubtitleImportRequest(
        taskId: String,
        filePath: String?,
        sourcePackage: String?,
        isShareRequest: Boolean,
        startTime: Long,
        context: Context,
        listener: TranscriptionListener,
    ): Result<String> {
        val parsed = SubtitleParser.parseFile(filePath)
        if (parsed.segments.isEmpty()) {
            Log.w(TAG, "Subtitle import yielded no cues (taskId=$taskId): ${parsed.errorNote}")
            val message = context.getString(R.string.subtitle_import_failed)
            val duration = System.currentTimeMillis() - startTime
            logError(taskId, message, duration)
            listener.onError(taskId, "SUBTITLE_IMPORT_FAILED", message, isShareRequest, false, duration)
            return Result.failure(IllegalStateException("subtitle import yielded no cues: ${parsed.errorNote}"))
        }

        // Review F2: a partially damaged file must not import as silently
        // complete; the disclosure rides the transcript tail like the
        // failed-chunks note on exports (the TASK-538 lineage).
        val disclosure = if (parsed.skippedCues > 0) {
            "\n[" + context.resources.getQuantityString(
                R.plurals.subtitle_import_skipped_cues, parsed.skippedCues, parsed.skippedCues) + "]"
        } else ""
        val transcript = parsed.segments.joinToString(" ") { it.text } + disclosure
        val duration = System.currentTimeMillis() - startTime
        logSuccess(
            taskId = taskId,
            result = transcript,
            durationMs = duration,
            segments = parsed.segments,
            processing = ProcessingContext(decodePath = ProcessingContext.DECODE_PATH_SUBTITLE_IMPORT),
        )
        listener.onSuccess(
            taskId = taskId,
            resultText = transcript,
            isShareRequest = isShareRequest,
            sourcePackage = sourcePackage,
            durationMs = duration,
            segments = parsed.segments,
        )
        return Result.success(transcript)
    }

    // ---- Backend Loading ----

    /**
     * The shared degrade path of the optional LLM passes (punctuation,
     * summary): a cancellation is rethrown so processRequest's dedicated
     * CancellationException handling keeps its contract; any other failure
     * logs and delivers the untouched transcript. An optional extra may
     * never fail a completed transcription.
     */
    private fun degradeTo(result: TranscriptionResult, passName: String, e: Throwable): TranscriptionResult {
        if (e is CancellationException) throw e
        Log.w(TAG, "$passName pass failed; delivering the transcript unchanged", e)
        return result
    }

    /**
     * TASK-276: the punctuation pass. Chains Gemma after a non-punctuating ASR
     * model (GigaAM today): the transcript is complete in hand, so loading the
     * LLM through the normal backend swap unloads the ASR model first and the
     * two are never resident together. Every skip path (mode, per-model flag,
     * the text's own punctuation, context limit, no Gemma configured) avoids
     * the swap entirely, and any failure degrades to the raw transcript: an
     * optional polish may never fail a completed transcription. The backend
     * that produced the text is the manager's active one at fold time (the
     * queue is serial, so nothing else has loaded since).
     */
    private suspend fun applyPunctuationPass(
        context: Context,
        asrBackendId: String,
        result: TranscriptionResult,
        listener: TranscriptionListener,
    ): TranscriptionResult {
        // The LLM's own ASR output is covered by the custom-prompt final pass
        // (ChunkPromptPolicy.plan); polishing it here would double-pass.
        if (asrBackendId == LlmTranscriptionBackend.BACKEND_ID) return result
        // Everything from here runs under runCatching: a preference read, a
        // backend swap, or a generation failure in an OPTIONAL polish must
        // never break the delivery of a finished transcript.
        return runCatching {
            val mode = PunctuationPolicy.modeFromPref(preferencesManager.punctuationMode.first())
            val modelPunctuates = backendRegistry.byBackendId(asrBackendId)?.punctuatesOutput ?: true
            if (!PunctuationPolicy.shouldRun(mode, modelPunctuates, result.text)) return@runCatching result
            if (preferencesManager.modelPath.first().isNullOrBlank()) {
                Log.i(TAG, "Punctuation pass skipped: no Gemma model configured (delivering raw transcript)")
                return@runCatching result
            }
            listener.onStatusUpdate(context.getString(R.string.punctuation_status))
            ensureBackendLoaded(context, LlmTranscriptionBackend.BACKEND_ID).getOrThrow()
            val llm = backendManager.getActiveBackend() ?: error("LLM backend not active after load")
            // TASK-666: a fenced mode pins its prompt and ignores the user
            // override (an arbitrary override could break the fences the
            // token validation enforces); promptIsFenced is the policy's
            // one home for that dispatch.
            // TASK-666.2 review: one fence predicate for the prompt pin,
            // the joiner, and the per-chunk acceptance below.
            val fenced = PunctuationPolicy.promptIsFenced(mode)
            val passPrompt = if (fenced) {
                context.getString(R.string.punctuation_default_prompt_conservative)
            } else {
                // TASK-994: the personal dictionary rides the UNFENCED polish
                // prompt only; the fenced mode's token validation pins its
                // prompt, and a suffix could break the fences.
                withPersonalDictionary(
                    context,
                    PunctuationPolicy.effectivePrompt(
                        preferencesManager.punctuationPrompt.first(),
                        context.getString(R.string.punctuation_default_prompt)))
            }
            // TASK-666.2: over the context guard the pass runs CHUNKED (the
            // summary pass's map-reduce precedent, TASK-520; ContextChunker
            // splits at sentence boundaries under the same ceiling, so
            // paragraphing stays available on the long walls of text the
            // guard used to decline outright). Same prompt, same guards per
            // chunk; a chunk that fails ANY guard (generation, collapse, or
            // the conservative fence) contributes its ORIGINAL text, so one
            // misbehaving chunk costs its own paragraphing, never the whole
            // transcript. Chunks join with a paragraph break in fenced mode
            // (paragraphing is the mode's point) and a plain space in the
            // unfenced polish mode (flow restored).
            // ContextChunker's own identity path covers the under-guard
            // case (one chunk, same constant); the log fires only on a
            // real split.
            // TASK-994 review: the chunk budget leaves room for the FULL
            // rendered prompt (base instruction + the dictionary rider),
            // the same accounting the summary map stage applies; a
            // rider-only subtraction left every chunk overshooting by the
            // base prompt's length.
            val chunks = ContextChunker.split(
                result.text,
                maxChars = (PunctuationPolicy.MAX_TRANSCRIPT_CHARS - passPrompt.length).coerceAtLeast(1))
            if (chunks.size > 1) {
                Log.i(TAG, "Punctuation pass chunked: ${result.text.length} chars -> ${chunks.size} chunks")
            }
            val joiner = if (fenced) "\n\n" else " "
            // TASK-666.2 review: ONE shared wall for the whole pass. The
            // summary ladder's rule verbatim: chunks cannot multiply the
            // budget into a crawl, so the wall is CAPPED (a 10-chunk 2h
            // wall gets the same 120s ceiling the summary pass gets, not
            // 10x30s); a spent clock fails fast without entering the
            // engine, and the chunks past it keep their original text.
            val clock = LlmBudget.PassClock(
                "Punctuation",
                (LlmBudget.CLEANUP_BUDGET_MS * chunks.size)
                    .coerceAtMost(LlmBudget.SUMMARY_BUDGET_MS))
            val polishedParts = mutableListOf<String>()
            var failedChunks = 0
            var firstFailure: Throwable? = null
            var engineTimedOut = false
            for (chunk in chunks) {
                if (engineTimedOut) {
                    // TASK-594 breaker, the summary map stage's rule: a
                    // wedge timeout means the ENGINE is stuck, not that
                    // this chunk is hard; the remaining chunks keep their
                    // original text without another engine entry.
                    failedChunks++
                    polishedParts += chunk
                    continue
                }
                val generated = LlmBudget.guardedGenerate(
                    clock, llm, ChunkPromptPolicy.finalPrompt(passPrompt, chunk))
                val raw = generated.getOrNull()
                val candidate = raw?.takeIf { PunctuationPolicy.acceptable(mode, it, chunk) }
                if (candidate != null) {
                    polishedParts += candidate
                    continue
                }
                val failure = generated.exceptionOrNull()
                if (LlmBudget.isEngineTimeout(failure)) {
                    engineTimedOut = true
                }
                if (firstFailure == null) {
                    // A guard rejection carries no exception: synthesize the
                    // reason the pre-666.2 path logged (collapse with the
                    // char counts, or the fence), so the degrade telemetry
                    // never says nothing.
                    firstFailure = failure ?: IllegalStateException(
                        if (raw != null && !PunctuationPolicy.acceptablePolish(raw, chunk)) {
                            "punctuation pass collapsed the transcript " +
                                "(${raw.length} vs ${chunk.length} chars)"
                        } else {
                            "conservative cleanup altered the token sequence"
                        })
                }
                failedChunks++
                polishedParts += chunk
            }
            if (failedChunks > 0) {
                Log.w(TAG, "Punctuation pass: $failedChunks/${chunks.size} chunks kept their " +
                    "original text (first failure: ${firstFailure?.message})")
            }
            if (failedChunks == chunks.size) {
                // ALL chunks refused (the 1/1 single-shot case included):
                // the pass as a whole failed, so the original is delivered
                // verbatim; splicing our own paragraph breaks between raw
                // chunks would deliver a text the model never approved. The
                // first failure rides as the cause (the pre-666.2 path
                // carried a real stack into the degrade telemetry).
                throw IllegalStateException(
                    "punctuation pass rejected the transcript; keeping the original", firstFailure)
            }
            val polished = polishedParts.joinToString(joiner)
            val effectiveText = polished.ifBlank { result.text }
            result.copy(
                text = effectiveText,
                // TASK-672 review F3: with the collapse now UPSTREAM, the
                // polish receives an already-altered text; an existing
                // rawTranscript is the deeper original and must survive
                // (the first altering pass records it; later passes never
                // clobber it).
                rawTranscript = result.rawTranscript
                    ?: result.text.takeIf { it != effectiveText }
            )
        }.fold(
            onSuccess = { polished ->
                if (polished !== result) {
                    Log.i(TAG, "Punctuation pass applied (${result.text.length} -> ${polished.text.length} chars)")
                }
                polished
            },
            onFailure = { e ->
                degradeTo(result, "Punctuation", e)
            },
        )
    }

    /**
     * TASK-672 (GH #72): the deterministic repetition-loop collapse
     * (RepetitionCollapse, ported from Omnivoice's refinement tier; the
     * algorithm and its guards live there). Runs immediately after the
     * punctuation pass on the delivered text only: the pre-collapse
     * transcript rides the same rawTranscript seam the punctuation pass
     * uses, so the TASK-583 warning and the annotated-lineage surfaces
     * keep the raw recoverable. The dual-model loop detection (the
     * first-pass and fold arms above) reads the phase texts UPSTREAM of
     * this funnel and must keep seeing them uncollapsed. No preference
     * gate: this is crash-class artifact cleanup, the pass constants
     * are the guard.
     */
    /**
     * TASK-672: the deterministic loop collapse, FIRST in the polish chain
     * (review F3: after the punctuation pass, the polish's ", " separators
     * broke the 6-copy backref on multi-word loops). Review F6: an optional
     * polish may never fail a completed transcription, so it degrades to
     * the uncollapsed result on any failure (the sibling passes' contract).
     */
    private fun applyRepetitionCollapse(result: TranscriptionResult): TranscriptionResult =
        runCatching { collapseRepetition(result) }.fold(
            onSuccess = { it },
            onFailure = { degradeTo(result, "RepetitionCollapse", it) },
        )

    /**
     * TASK-910: long pauses become paragraph breaks (a gap between sentence
     * cues >= [ParagraphBreaks.PARAGRAPH_GAP_MS] renders as a double
     * newline). A pure whitespace reshaping with the siblings' contract: any
     * failure degrades to the unbroken result (degradeTo logs it), and the
     * rawTranscript seam stays untouched (a whitespace-only diff is noise:
     * the pass that next alters CONTENT records the raw, per the
     * first-alterer rule).
     */
    private fun applyParagraphBreaks(result: TranscriptionResult): TranscriptionResult =
        runCatching {
            val broken = ParagraphBreaks.apply(result.segments, result.text)
            if (broken == result.text) result
            else {
                Log.i(TAG, "Paragraph breaks applied (${result.segments.size} cues)")
                result.copy(text = broken)
            }
        }.fold(
            onSuccess = { it },
            onFailure = { degradeTo(result, "ParagraphBreaks", it) },
        )

    private fun collapseRepetition(result: TranscriptionResult): TranscriptionResult {
        val collapsed = RepetitionCollapse.collapse(result.text)
        // Review F7: the early return first; per-cue collapse is paid only
        // when the text itself actually carried a loop.
        if (collapsed == result.text) return result
        Log.i(TAG, "Repetition collapse applied (${result.text.length} -> ${collapsed.length} chars)")
        // Simplify F1 + review F4: cue-derived surfaces (SRT/VTT, annotated
        // share, auto-saved TXT) render segment.text verbatim; each cue
        // collapses too, and a cue whose text collapses to blank is DROPPED
        // (an empty VTT cue is invalid; with speaker labels it would render
        // a dangling prefix). Residual, documented: a loop split across a
        // cue boundary survives in the per-cue exports; fixing that needs
        // chunk-boundary stitching, out of this tier's scope.
        val collapsedSegments = result.segments
            .map { it.copy(text = RepetitionCollapse.collapse(it.text)) }
            .filter { it.text.isNotBlank() }
        return result.copy(
            text = collapsed,
            segments = collapsedSegments,
            // Upstream of every polish: the backend or a refinement may
            // already hold a raw; the first altering pass records it.
            rawTranscript = result.rawTranscript ?: result.text,
        )
    }


    /**
     * TASK-994: the personal-dictionary rider, ONE construction for every
     * Gemma pass (the prompt-line template and the pref read live here, so
     * a third pass cannot drift the resource or the semantics). Locale is
     * resolved at the call site per the package's pure-core convention.
     */
    private suspend fun withPersonalDictionary(context: android.content.Context, instruction: String): String =
        PersonalDictionary.withVocabularyLine(
            instruction,
            preferencesManager.keywordBiasing.first(),
        ) { terms -> context.getString(R.string.personal_dictionary_prompt_line, terms) }

    /**
     * TASK-520: map-reduce summary for transcripts past the context guard
     * (a 78-minute call is 60-80k chars; the single-shot pass would skip).
     * Runs AFTER the common gates and swap in [applySummaryPass], on the
     * already-loaded LLM. The TASK-498 retry ladder applies here too: each
     * instruction gets a full map-reduce attempt before the next runs.
     * Per-chunk failures degrade by dropping that partial (TASK-659
     * exception: the engine's prefill-overflow signal re-splits the chunk
     * once instead of dropping it); only a total
     * map failure (or the last attempt's reduce failure) fails the pass,
     * because an optional extra may never break the delivery. A summary
     * delivered despite dropped chunks carries the TASK-538 partial note
     * ([partialNote]) so the user sees it covers less than the whole call.
     */
    private suspend fun summarizeLongTranscript(
        llm: TranscriptionBackend,
        instructions: List<String>,
        presetKey: String?,
        result: TranscriptionResult,
        clock: LlmBudget.PassClock,
        partialNote: String,
    ): TranscriptionResult {
        var lastFailure: Throwable? = null
        for ((attempt, instruction) in instructions.withIndex()) {
            if (attempt > 0) {
                // Review R2: a pass-budget timeout spent the SHARED clock;
                // retrying would enter the engine on a spent clock for a
                // generation that can never finish in zero time.
                if (lastFailure is LlmBudget.PassTimeoutException) {
                    Log.i(TAG, "Summary pass clock spent by the previous attempt; not retrying")
                    break
                }
                Log.i(TAG, "Primary summary instruction (preset or custom) did not produce an acceptable map-reduce summary; retrying with the built-in prompt")
            }
            val generation = summarizeWithMapReduce(llm, instruction, presetKey.takeIf { attempt == 0 }, result.text, MAX_SUMMARY_LEVELS, clock)
            // TASK-607 F7: the LATEST attempt's outcome wins, matching the
            // single-shot ladder (which overwrites): timeout-then-guards
            // must record GUARDS, not stick to the stale timeout failure.
            lastFailure = generation.failure
            val summary = generation.summary
            // TASK-1165: the guard keys on the INSTRUCTION that produced the
            // output, not the stored preset: attempt 0 is the preset's
            // primary (the CLEAN_TEXT coverage floor applies), every retry
            // is the built-in recap (the TASK-498 degrade contract, whose
            // recap-shaped output could never pass the clean floor).
            if (summary != null && SummaryPolicy.acceptableForPreset(
                    presetKey.takeIf { attempt == 0 }, summary, result.text)) {
                // TASK-538: the guards above judged the MODEL output; the note
                // is app-added disclosure and never a guard input. It rides the
                // summary text itself so every surface that renders the
                // summary (the History block and its copy button) discloses
                // the coverage gap; share and export carry only the
                // transcript, which has its own partial banner.
                val delivered = if (generation.droppedChunks > 0) "$summary\n\n$partialNote" else summary
                Log.i(TAG, "Summary map-reduce applied (${result.text.length} chars -> ${delivered.length}-char summary)")
                return result.copy(summary = delivered)
            }
        }
        // Match the single-shot tail: a THROWN generation (map or reduce)
        // fails the pass; completed-but-rejected output is the guards
        // verdict. The reason rides the result (TASK-494).
        lastFailure?.let { throw it }
        Log.w(TAG, "Summary map-reduce produced no acceptable summary after ${instructions.size} attempt(s); delivering without, reason recorded")
        return result.copy(summarySkipReason = SummaryPolicy.SKIP_REASON_GUARDS)
    }

    /**
     * Recursive map-reduce core, bounded by the level budget (not by
     * shrinkage: a near-copier model passes the 1.2x guard per chunk, so
     * growth is possible until the budget stops it). Null summary with a
     * null failure = completed but rejected (guards); null summary with a
     * failure = a generation crashed (failed). Cancellation always
     * propagates (the house contract): the map loop rethrows it instead
     * of recording it as a chunk failure. TASK-659: a chunk that overflows
     * a fresh session's token-bounded state entries (the JNI prefill
     * signal) is re-split once at half budget instead of dropped; see the
     * map loop.
     */
    private suspend fun summarizeWithMapReduce(
        llm: TranscriptionBackend,
        instruction: String,
        // TASK-1165: the ATTEMPT-scoped guard key (the true presetKey on the
        // primary attempt, null when the ladder is already on the built-in
        // recap retry, so the recap's own guards apply). Drives both the
        // per-chunk/coverage guards and the CLEAN_TEXT reduce mode.
        guardPresetKey: String?,
        text: String,
        levelsLeft: Int,
        clock: LlmBudget.PassClock,
    ): SummaryGeneration {
        // Single generation whenever the text fits the guard (the common
        // reduce case: joined partials are a fraction of the original).
        // TASK-659 review F2: the CHAR guard can still exceed the engine's
        // token state entries (the motivating heavy-script case); on that
        // signal fall through to the map stage instead of failing the whole
        // attempt with every map partial already in hand.
        if (SummaryPolicy.withinContextLimit(text)) {
            val generated = clock.generate(llm, ChunkPromptPolicy.finalPrompt(instruction, text))
                .map { it.trim() }
            val candidate = generated.getOrNull()
            if (candidate != null && SummaryPolicy.acceptableForPreset(guardPresetKey, candidate, text)) {
                return SummaryGeneration(candidate)
            }
            val singleFailure = generated.exceptionOrNull()
            if (singleFailure == null ||
                singleFailure !is TranscriptionException.PrefillOverflow
            ) {
                return SummaryGeneration(null, failure = singleFailure)
            }
            Log.i(TAG, "Summary stage: single-shot overflowed a fresh session's state entries; chunking")
        }
        if (levelsLeft <= 0) return SummaryGeneration(null)
        // TASK-994: the instructions (with the dictionary rider) prepend
        // every chunk via ChunkPromptPolicy.finalPrompt; the chunk budget
        // must leave room for the longest instruction.
        val instructionBudget = instruction.length
        val chunks = ContextChunker.split(
            text,
            maxChars = (PunctuationPolicy.MAX_TRANSCRIPT_CHARS - instructionBudget).coerceAtLeast(1))
        Log.i(TAG, "Summary map stage: ${chunks.size} chunks (${text.length} chars, budget ${PunctuationPolicy.MAX_TRANSCRIPT_CHARS - instructionBudget})")
        val partials = mutableListOf<String>()
        var lastFailure: Throwable? = null
        var droppedChunks = 0
        for ((index, chunk) in chunks.withIndex()) {
            // TASK-659: mechanics of the adaptive re-split (the WHY lives at
            // LlmManager's boundary classifier, next to the anchor): an overflowing chunk
            // re-splits ONCE at half budget, pieces generate in place (the
            // worklist keeps the single wedge-abort and drop sites below),
            // and a piece never re-splits again.
            val pending = ArrayDeque<MapUnit>()
            pending.addLast(MapUnit(chunk, canResplit = chunk.length > RE_SPLIT_FLOOR_CHARS))
            while (pending.isNotEmpty()) {
                val unit = pending.removeFirst()
                val generated = LlmBudget.guardedGenerate(
                    clock, llm, ChunkPromptPolicy.finalPrompt(instruction, unit.text))
                val candidate = generated.getOrNull()
                if (candidate != null && SummaryPolicy.acceptableForPreset(guardPresetKey, candidate, unit.text)) {
                    partials += candidate
                    continue
                }
                val failure = generated.exceptionOrNull()
                if (LlmBudget.isEngineTimeout(failure)) {
                    // TASK-594 circuit breaker: a timeout means the engine is
                    // wedged, not that this chunk is hard; grinding the
                    // remaining chunks at one ceiling each turns a hang into
                    // a 40-70 minute crawl. Abort with what we have.
                    // TASK-674: the pass-budget timeout aborts too (it is
                    // deliberately NOT a wedge marker; the shared PassClock
                    // has already spent the pass's wall on this chunk).
                    Log.w(TAG, "Summary map stage: generation timeout on chunk " +
                        "${index + 1}/${chunks.size}; aborting the attempt")
                    // No partial salvage: a first-chunk summary would pass the
                    // whole-transcript length guard and ship as if it covered
                    // the call (review F1). Null routes the timeout through
                    // the ladder's failure path (SKIP_REASON_TIMEOUT for a
                    // pass-budget fire, SKIP_REASON_FAILED otherwise).
                    return SummaryGeneration(null, failure = failure)
                }
                // TASK-659: bounded halving on the overflow signal. The
                // first overflow of a chunk pays one doomed prefill; every
                // later unit of this stage halves preemptively is NOT done
                // (the signal is per-session and content-dependent), so a
                // same-script sibling chunk pays its own one prefill before
                // halving: accepted cost, bounded by the chunk count.
                if (unit.canResplit && failure is TranscriptionException.PrefillOverflow) {
                    val budget = (unit.text.length / 2).coerceAtLeast(RE_SPLIT_FLOOR_CHARS / 2)
                    val pieces = SummaryPolicy.reSplitPieces(unit.text, budget)
                    Log.i(TAG, "Summary map stage: unit of chunk ${index + 1}/${chunks.size} overflowed a fresh " +
                        "session's state entries; halving into ${pieces.size} pieces")
                    pieces.forEach {
                        pending.addLast(MapUnit(it, canResplit = it.length > RE_SPLIT_FLOOR_CHARS))
                    }
                    continue
                }
                failure?.let { lastFailure = it }
                // TASK-538: a chunk that contributes no partial narrows what
                // the delivered summary can cover; the count feeds the
                // partial-coverage note in summarizeLongTranscript. TASK-659:
                // a dropped re-split piece counts as a dropped
                // chunk-equivalent so the disclosure stays honest.
                droppedChunks++
                val unitLabel = if (unit.text.length <= RE_SPLIT_FLOOR_CHARS) "a floor-size piece of chunk ${index + 1}/${chunks.size}"
                    else "chunk ${index + 1}/${chunks.size}"
                Log.w(TAG, "Summary map stage: $unitLabel produced no usable partial; continuing")
            }
        }
        if (partials.isEmpty()) return SummaryGeneration(null, failure = lastFailure)
        // A lone surviving partial cannot gain coverage from a reduce over
        // itself. TASK-607 F6: a one-chunk recap of a multi-chunk transcript
        // has no coverage floor (length 20..1.2x passes a chunk-echo), the
        // exact hazard the timeout branch refuses: deliver it only when it
        // covers a floor of the transcript, else treat as a failed map stage.
        if (partials.size == 1) {
            val lone = partials.first()
            return if (SummaryPolicy.hasCoverageFloor(lone, text.length)) {
                SummaryGeneration(lone, failure = lastFailure, droppedChunks = droppedChunks)
            } else {
                Log.w(TAG, "Summary map stage: the lone partial fails the coverage floor; refusing the one-chunk recap")
                SummaryGeneration(null, failure = lastFailure)
            }
        }
        // TASK-1165: the CLEAN_TEXT reduce CONCATENATES instead of
        // regenerating: a cleanup instruction is a near-copier, so
        // re-cleaning the joined partials cannot shrink them below the
        // context guard and the recursion would burn every level (the
        // level-budget hazard) and then fall back to a recap. The cleaned
        // partials ARE the deliverable.
        if (SummaryPreset.fromKey(guardPresetKey) == SummaryPreset.CLEAN_TEXT) {
            return SummaryGeneration(partials.joinToString("\n\n"), droppedChunks = droppedChunks)
        }
        val reduced = summarizeWithMapReduce(llm, instruction, guardPresetKey, partials.joinToString("\n\n"), levelsLeft - 1, clock)
        return reduced.copy(droppedChunks = droppedChunks + reduced.droppedChunks)
    }

    /** TASK-659: one unit of the map stage's worklist: an original chunk or
     *  a re-split piece. [canResplit] is the bounded-halving guard: a unit
     *  above [RE_SPLIT_FLOOR_CHARS] may halve again on overflow; below it,
     *  the drop path takes over (the depth is logarithmic by construction:
     *  at most log2(12k/floor) halvings per chunk). */
    private data class MapUnit(val text: String, val canResplit: Boolean)

    /** TASK-520: the map-reduce core's verdict (a summary, or why not).
     *  TASK-538: [droppedChunks] counts map chunks that contributed no partial
     *  (timeouts excepted; they abort the attempt instead). */
    private data class SummaryGeneration(
        val summary: String?,
        val failure: Throwable? = null,
        val droppedChunks: Int = 0,
    )

    /**
     * TASK-121.4: the summary pass at the transcribeAudio funnel, chained
     * after the punctuation pass. Every skip path (toggle off, short
     * length, no Gemma configured) avoids the backend swap entirely, and
     * any failure degrades to no summary: an optional extra may never
     * fail a completed transcription. Transcripts past the context guard
     * take the TASK-520 map-reduce branch below instead of skipping.
     */
    /**
     * TASK-121.4: the summary pass. Chains Gemma after a long transcription
     * (the punctuation pass, when it ran, has already left the LLM active)
     * and attaches a short summary as METADATA: the delivered transcript is
     * never replaced (content preservation is the app's prime directive).
     * Opt-in and skipped for short transcripts; every skip path (toggle,
     * length, context limit, no Gemma configured) avoids the swap entirely,
     * and any failure degrades to no summary: an optional extra may never
     * fail a completed transcription.
     */
    private suspend fun applySummaryPass(
        context: Context,
        result: TranscriptionResult,
        listener: TranscriptionListener,
    ): TranscriptionResult {
        // Everything from here runs under runCatching: a preference read, a
        // backend swap, or a generation failure in an OPTIONAL extra must
        // never break the delivery of a finished transcript.
        return runCatching {
            if (!preferencesManager.summarizeEnabled.first()) return@runCatching result
            if (!SummaryPolicy.needsSummary(result.text)) return@runCatching result
            // The no-Gemma skip runs BEFORE any branch that can swap the
            // backend (TASK-520 review: a >12k transcript with no model
            // configured used to enter the map-reduce load and unload the
            // working ASR backend on its way to a wrong skip reason).
            if (preferencesManager.modelPath.first().isNullOrBlank()) {
                Log.i(TAG, "Summary pass skipped: no Gemma model configured (delivering transcript without summary)")
                return@runCatching result.copy(summarySkipReason = SummaryPolicy.SKIP_REASON_NO_MODEL)
            }
            listener.onStatusUpdate(context.getString(R.string.summarize_status))
            // Same swap bracket as the punctuation pass: when it ran, the LLM
            // is already active and this is a no-op; when it did not, the ASR
            // model unloads first and the two are never resident together.
            ensureBackendLoaded(context, LlmTranscriptionBackend.BACKEND_ID).getOrThrow()
            val llm = backendManager.getActiveBackend() ?: error("LLM backend not active after load")
            // TASK-674: ONE wall clock for the whole summary pass, shared by
            // the ladder's attempts and the map-reduce chunks so neither can
            // multiply the budget; on exhaustion the pass degrades with the
            // honest timeout skip reason (see the fold below).
            val clock = LlmBudget.PassClock("Summary", LlmBudget.SUMMARY_BUDGET_MS)
            // Language-aware by instruction: the curated default tells the
            // model to answer in the transcript's language (the app locale
            // is deliberately not resolved into the prompt). TASK-483: a
            // saved prompt overrides the built-in, same contract as the
            // punctuation pass (blank = built-in). TASK-993: the preset key
            // selects a named instruction (action items, minutes, clean
            // text); the
            // ladder keeps the TASK-498 retry contract (a failed primary
            // attempt degrades to the built-in recap) and applies to the
            // map-reduce path too.
            val builtInInstruction = context.getString(R.string.summary_default_prompt)
            // TASK-993 review: the legacy promotion runs at startup as a
            // fire-and-forget coroutine, but a transcription can cold-start
            // the process straight into THIS pass (Tasker, a share): the
            // reconcile is idempotent and one cheap DataStore read, so the
            // pass itself promotes legacy state before reading the keys and
            // the race is closed at the consumer.
            preferencesManager.reconcileLegacySummaryPrompt()
            val customInstruction = preferencesManager.summaryPrompt.first()
            // TASK-1165: read once; the preset-aware guards and the
            // CLEAN_TEXT reduce mode key on the SAME key the ladder used.
            val presetKey = preferencesManager.summaryPreset.first()
            val instructions = SummaryPolicy.instructionLadder(
                presetKey = presetKey,
                customPrompt = customInstruction,
                builtIn = builtInInstruction,
                actionItems = context.getString(R.string.summary_preset_action_items_prompt),
                meetingMinutes = context.getString(R.string.summary_preset_meeting_minutes_prompt),
                cleanText = context.getString(R.string.summary_preset_clean_text_prompt),
                // TASK-994: the personal dictionary rides EVERY ladder
                // attempt (mapped AFTER the ladder so its custom-vs-built-in
                // equality stays pure and the dedup keeps working).
            ).map { withPersonalDictionary(context, it) }
            // TASK-994 review: the guard counts the LONGEST rendered
            // instruction exactly (the rider is already inside it via
            // withPersonalDictionary): no duplicated render, no separator
            // arithmetic to keep in lockstep with withVocabularyLine.
            val maxInstructionChars = instructions.maxOf { it.length }
            if (!SummaryPolicy.withinContextLimit(result.text.length + maxInstructionChars)) {
                // TASK-520: too long for ONE generation, not too long to
                // summarize: map over context-sized chunks, reduce the
                // partials. Falls back to the recorded skip only when the
                // map stage dies entirely (see summarizeLongTranscript).
                Log.i(TAG, "Summary pass: ${result.text.length} chars exceeds the context guard; map-reduce over chunks")
                return@runCatching summarizeLongTranscript(
                    llm = llm, instructions = instructions, presetKey = presetKey, result = result,
                    clock = clock,
                    partialNote = context.getString(R.string.summary_partial_note))
            }
            var summary: String? = null
            var generationFailure: Throwable? = null
            var lastCandidateChars = -1
            for ((attempt, instruction) in instructions.withIndex()) {
                if (attempt > 0) {
                    // Review R2: same spent-clock break as the map ladder.
                    if (generationFailure is LlmBudget.PassTimeoutException) {
                        Log.i(TAG, "Summary pass clock spent by the previous attempt; not retrying")
                        break
                    }
                    Log.i(TAG, "Primary summary instruction (preset or custom) did not produce an acceptable summary; retrying with the built-in prompt")
                }
                val generated = clock.generate(
                    llm, ChunkPromptPolicy.finalPrompt(instruction, result.text)
                ).map { it.trim() }
                // Log every thrown attempt when it happens: the loop below
                // overwrites generationFailure, and a first crash the retry
                // rescued must not vanish from logcat.
                generated.exceptionOrNull()?.let {
                    Log.w(TAG, "Summary generation attempt ${attempt + 1} of ${instructions.size} failed", it)
                }
                val candidate = generated.getOrNull()
                if (candidate != null) lastCandidateChars = candidate.length
                // Same TASK-1165 rule as the map-reduce delivery guard: the
                // guard follows the producing instruction (preset primary on
                // attempt 0, the recap on the ladder retry).
                if (candidate != null && SummaryPolicy.acceptableForPreset(
                        presetKey.takeIf { attempt == 0 }, candidate, result.text)) {
                    summary = candidate
                    break
                }
                generationFailure = generated.exceptionOrNull()
            }
            if (summary != null) return@runCatching result.copy(summary = summary)
            // A thrown generation error on the LAST attempt is a failed
            // pass (the outer fold degrades with SKIP_REASON_FAILED); a
            // completed-but-rejected output is the guards verdict.
            generationFailure?.let { throw it }
            // TASK-494: not an error; the reason rides the result instead
            // of dying in logcat. The length detail separates a stutter-short
            // rejection from a rewrite-long one during triage.
            Log.w(TAG, "Summary rejected by the guards after ${instructions.size} attempt(s) " +
                "(last candidate $lastCandidateChars chars vs transcript ${result.text.length}); delivering without, reason recorded")
            return@runCatching result.copy(summarySkipReason = SummaryPolicy.SKIP_REASON_GUARDS)
        }.fold(
            onSuccess = { withSummary ->
                if (withSummary.summary != null) {
                    Log.i(TAG, "Summary pass applied (${result.text.length} chars -> ${withSummary.summary.length}-char summary)")
                }
                withSummary
            },
            onFailure = { e ->
                // TASK-494: an attended attempt that died mid-generation is
                // as invisible as a guard rejection; record it too, then
                // degrade as before. TASK-674: a wall-clock timeout gets its
                // own honest token (the UI captions it distinctly).
                val reason = if (e is LlmBudget.PassTimeoutException) {
                    SummaryPolicy.SKIP_REASON_TIMEOUT
                } else {
                    SummaryPolicy.SKIP_REASON_FAILED
                }
                degradeTo(result.copy(summarySkipReason = reason), "Summary", e)
            },
        )
    }

    /**
     * TASK-1358: the ONE consumption of the healed-path drift flag. When the
     * entry about to produce this row is drift-flagged (a heal persisted a
     * different saved path with no stamp: a text pass, an auto-resolution
     * over a non-blank saved path), the row is told through the existing
     * switchedToSibling channel and the flag is SPENT: the single-row
     * outcome a transcription-lane heal produces through [onSiblingSwitch],
     * one request later. The flag is spent only when the stamp actually
     * landed (a failed stamp keeps the debt; the metadata-write contract of
     * [logDao.setModelName] three lines above the call site: rethrow
     * cancellation, never break the run). Two accepted edges, on record: the
     * spend happens at LOAD success, exactly where the heal arms stamp (a
     * decode that fails afterwards still spends the flag on that request's
     * error row: the sibling engine served the request); and the
     * read/stamp/clear sequence is not atomic against a concurrent arm on a
     * parallel request (a one-shot class tolerance, the demotion set's own
     * window).
     */
    private suspend fun consumeHealedPathDrift(entryId: String, taskId: String) {
        if (preferencesManager.healedPathDrift.first().contains(entryId)) {
            runCatching { logDao.setSwitchedToSibling(taskId) }
                .onFailureRethrowingCancel()
                .onSuccess { preferencesManager.clearHealedPathDrift(entryId) }
        }
    }

    /**
     * TASK-1381: the auto-resolution drift gate the catalog and whistle
     * loaders share. A blank saved path names no user choice, so it is never
     * drift. The drift is VARIANT-shaped on EVERY lane, read through the
     * strict recognizer ([CatalogEntry.recognizedVariantForSavedPath] on both
     * paths, TASK-1384): a DIFFERENT variant returns true. The caller stamps
     * the CURRENT request's row through [onSiblingSwitch] once its load
     * succeeds on a callback lane (the cohere/llm heal shape), or arms the
     * one-shot flag pre-load on a callback-less lane (the two-pass fast
     * load, the completing-session resume; a failed load keeps the next
     * row's debt there). The SAME variant in another directory (a catalog
     * revision renamed the dir; the orphan cleaner reclaimed the old one)
     * marks nothing, on every lane. An UNRECOGNIZED directory name on
     * either side is no drift either (TASK-1384): a retired dirName cannot
     * say which variant lived there, and [variantForSavedPath]'s
     * default-variant fallback would read a non-default variant's vanished
     * dirName as a switch onto itself under its new name. The caller's
     * success stamp rides the callback's own lane discipline: a
     * callback-carrying site stamps the row it produced, the same exposure
     * the sibling-heal stamp has carried since TASK-909 (the stamping sites
     * do not re-check the transcript-row request type; today every
     * callback-carrying lane's load produces a transcript row or an error
     * row, the consumer's own gate at the phase-2 site keeps the consumer on
     * transcript rows only). A pre-existing flag set by an earlier arm may
     * make the consumer stamp the same row the caller's stamp already told:
     * the row flag is an idempotent boolean and the spend is the flag's own
     * one-shot contract.
     */
    private suspend fun armOrFlagAutoResolutionDrift(
        entry: CatalogEntry,
        backendId: String,
        savedPath: String?,
        resolvedPath: String,
        onSiblingSwitch: (suspend () -> Unit)?,
    ): Boolean {
        if (savedPath.isNullOrBlank()) return false
        // Caller contract: the resolved path is PERSISTED before this call,
        // so a same-variant re-home leaves no debt behind for the next
        // request (it reads saved == resolved).
        val savedVariant = entry.recognizedVariantForSavedPath(savedPath)
        val resolvedVariant = entry.recognizedVariantForSavedPath(resolvedPath)
        val variantDrift = savedVariant != null && resolvedVariant != null &&
            savedVariant != resolvedVariant
        if (onSiblingSwitch == null) {
            if (variantDrift) preferencesManager.armHealedPathDrift(backendId)
            return false
        }
        return variantDrift
    }

    /**
     * TASK-1125 slice 5: the address pass's model lane, the production
     * adapter from the app's Gemma route to the address engine's
     * [AddressModel] seam. It is the SAME bracket the punctuation and
     * summary passes ride, in the same order: the no-Gemma gate (a failed
     * Result naming the missing model, the op's own ask_probe wording), the
     * [ensureBackendLoaded] backend swap (which unloads a resident ASR
     * backend first, so the two engines are never resident together), and
     * the active backend handed out as the seam, a method reference over
     * [TranscriptionBackend.generateText]. LOADING STAYS OUTSIDE the pass
     * budget exactly as for those passes: their [LlmBudget.PassClock] is
     * created after the swap, so the wall wraps only the generation, and
     * this method does not sit under any budget at all (the caller
     * measures the two phases separately, which is why the debug probe
     * reports loadMs and generationMs apart). RELEASE is the passes' own
     * policy: the LLM stays resident after the call and the idle keep-alive
     * owns its unload (the next request's backend swap unloads it first,
     * the designed recovery).
     *
     * Mutual exclusion: generations on the engine serialize on LlmManager's
     * conversationMutex, the mechanism every pass shares. An IN-PIPELINE
     * caller (a future wiring inside processRequest, after the transcript
     * is complete) rides the request queue's serialization like the passes;
     * an OUT-OF-BAND caller (the debug probe) must gate itself on
     * InferenceService's isTranscribing BEFORE calling, because the swap
     * below would pull a resident engine out from under a running
     * transcription. Disclosed residual of that gate: it is check-then-act,
     * so a request starting inside the window unloads the probe's model
     * mid-pass; the probe degrades to the engine's MODEL_FAILED outcome
     * while the request itself re-ensures its own backend per request and
     * is never corrupted.
     */
    suspend fun activeAddressModel(context: Context): Result<AddressModel> = runCatching {
        if (preferencesManager.modelPath.first().isNullOrBlank()) {
            error("no Gemma model configured (set key=model_path or op=get paths.llm reports the current one)")
        }
        ensureBackendLoaded(context, LlmTranscriptionBackend.BACKEND_ID).getOrThrow()
        val llm = backendManager.getActiveBackend() ?: error("LLM backend not active after load")
        AddressModel { prompt -> llm.generateText(prompt) }
    }.onFailureRethrowingCancel()

    private suspend fun ensureBackendLoaded(
        context: Context,
        backendOverride: String? = null,
        /** TASK-546 AC3: replaces the persisted language preference for this request's config. */
        languageOverride: String? = null,
        /** TASK-1409 B1-fix3 (review rule 6): a resumed session's FROZEN
         * tinyasr pack: the variant comparison expects IT (not the saved
         * path another note moved) and the load reloads it without
         * persisting. Null for every ordinary request. */
        tinyasrPackDir: String? = null,
        /** TASK-909/904: invoked when the load healed onto a sibling
         *  variant and the retry SUCCEEDED (the switch is then stamped on
         *  the request's row). The refinement lanes (summary, punctuation,
         *  the two-pass fast load) omit it DELIBERATELY: their switch swaps
         *  a text-pass engine, not the model that produced the transcript,
         *  so the row's provenance stays untouched (the saved-path drift a
         *  text-pass switch leaves behind is tracked on its own task). */
        onSiblingSwitch: (suspend () -> Unit)? = null,
    ): Result<Unit> {
        val hasBackend = backendManager.hasActiveBackend()
        val activeBackend = backendManager.getActiveBackend()
        val backendReady = activeBackend?.isReady() ?: false
        val preferredBackendId = backendOverride ?: preferencesManager.transcriptionBackend.first()
        val activeBackendId = activeBackend?.id
        // TASK-1164 slice 2 (the simplify round's efficiency pass): resolve
        // the cohere keyed lane ONCE per residency evaluation and share it
        // between the two checks that compare it. The interim's two
        // comparisons read in-memory preferences; slice 2 made each side a
        // KEYED READ plus a directory walk, so resolving twice per warm
        // request would be real duplicated per-request IO. Null for every
        // other id: no walk is paid unless the cohere id is preferred.
        val cohereKeyedBundle = if (preferredBackendId == BuiltInBackendIds.COHERE_TRANSCRIBE) {
            cohereKeyedBundlePath()
        } else {
            null
        }
        // TASK-1164 slice 2, the NAMED cohere seam (kept from the
        // TASK-1176 interim by the maintainer-approved "one identity,
        // shared engine" scope): the preference carries the entry id while
        // the loaded instance reports "llm" (setActiveBackend keys on the
        // INSTANCE id), so that pair is not a mismatch, or every request
        // would unload and reload the model. A separate
        // TranscriptionBackend instance carrying the cohere id would
        // retire the seam, but lifting the exec lane out of LlmManager is
        // its own deferred task, recorded in the task notes; the seam
        // stays NAMED here and in the load dispatch below.
        val laneEquivalent = preferredBackendId == BuiltInBackendIds.COHERE_TRANSCRIBE &&
            activeBackendId == LlmTranscriptionBackend.BACKEND_ID &&
            // TASK-1176 review F2 (the TASK-626 class): the lane seam must
            // not vouch for a warm engine holding a DIFFERENT bundle.
            // TASK-1164 slice 2, FAIL-CLOSED (the pre-suite review's F2):
            // the cohere identity lives in the KEYED variant directory, so
            // both sides compare BUNDLE against BUNDLE, the warm engine's
            // litertlm file against the bundle resolved inside the keyed
            // dir (never a directory against a file: that mismatch would
            // reload on every request). A keyed lane that resolves nothing
            // folds the seam too: vouching on the id pair alone would let
            // a warm engine of unknown bundle (a Gemma selection gone
            // warm, a TEST_SPI write, a partial restore) serve the request
            // credited as Cohere, and the exec lane re-reads the bundle
            // per call, so the sherpa blank-side serve-warm analogy does
            // not reach it. The fold answers the honest no-model verdict
            // through the keyed-only load below.
            cohereKeyedBundle?.let { it == llmManager.getModelPath() } ?: false
        val backendMismatch = hasBackend && activeBackendId != preferredBackendId && !laneEquivalent
        // TASK-626: the backend id alone is not a residency identity. Switching
        // variant within one entry (useModel) or writing the saved path directly
        // (TEST_SPI) keeps the id and swaps the model: a warm backend would keep
        // decoding with the OLD recognizer while the UI names the new variant.
        val variantMismatch = !backendMismatch &&
            variantChanged(activeBackend, preferredBackendId, cohereKeyedBundle, tinyasrPackDir)
        // TASK-546 AC3: the configured language is the third identity
        // component, compared by VALUE: a re-run override must reach the
        // recognizer, and the next ordinary request must recover the
        // preference after an override run left a different language warm
        // (without this, that stale language would silently serve while the
        // row pins the preference).
        val languageMismatch = !backendMismatch &&
            languageResidencyMismatch(context, activeBackend, preferredBackendId, languageOverride)
        // TASK-681: the LAN-offload backend is stateless (no native engine
        // to keep warm), so while it is the preferred backend its config is
        // re-resolved EVERY request: the path identity above cannot see a
        // Settings key or model edit, and the reload costs nothing.
        val remoteResync = preferredBackendId == RemoteOmnivoiceBackend.BACKEND_ID &&
            activeBackendId == RemoteOmnivoiceBackend.BACKEND_ID

        if (!hasBackend || !backendReady || backendMismatch || variantMismatch || languageMismatch || remoteResync) {
            Log.i(TAG, "Backend needs (re)load (hasBackend=$hasBackend, ready=$backendReady, active=$activeBackendId, preferred=$preferredBackendId, variantMismatch=$variantMismatch, languageMismatch=$languageMismatch, remoteResync=$remoteResync)")

            // TASK-1409 A2 (review): the TinyASR pin-not-covered refusal
            // lands BEFORE the unload. The loader answers the same typed
            // verdict after the load dispatch, so failing here first keeps
            // the warm engine resident (its "before any backend is
            // displaced" promise, which the unload-first order broke).
            // The verdict is computed ONCE and handed to the loader (a
            // plain pass-through: null = covered, one evaluation per load).
            var tinyasrVerdict: TinyAsrLanguageVerdict? = null
            if (preferredBackendId == BuiltInBackendIds.TINYASR) {
                tinyasrVerdict = tinyasrLanguageVerdict(context, languageOverride)
                tinyasrVerdict.refusal?.let { refusal ->
                    Log.i(TAG, "TinyASR language not servable (${refusal.message}); refusing before displacing the warm backend")
                    return Result.failure(refusal)
                }
            }

            if (hasBackend) {
                Log.i(TAG, "Unloading previous backend: $activeBackendId")
                backendManager.unloadActiveBackend()
            }

            // Sherpa-onnx consolidation: the load dispatch keys on the registry
            // descriptor (the catalog entry id); every built-in model goes through
            // the one generic [loadCatalogBackend]. Unknown ids yield a null
            // descriptor and fall through to the LLM loader, exactly as the
            // former ModelType-keyed when did.
            // External ids are intercepted BEFORE the registry lookup for a behavioral
            // reason, not a registry gap: a prefix-matched id whose record is gone must
            // fail fast with ExternalModelUnavailable instead of falling through to the
            // LLM loader (pinned by the unknown-external-id override test).
            val loadResult = if (preferredBackendId.startsWith(ExternalModelRecord.BACKEND_ID_PREFIX)) {
                loadExternalBackend(context, preferredBackendId, languageOverride)
            } else when (preferredBackendId) {
                // TASK-853: the whistle arm is NAMED (before the registry
                // fallthrough): a whistle descriptor exists, and the generic
                // fallthrough would build a sherpa DIRECTORY config for a
                // single .cact FILE.
                BuiltInBackendIds.WHISTLE -> loadWhistleBackend(context, languageOverride, onSiblingSwitch)
                // TASK-1409: the tinyasr arm is NAMED for the same reason
                // whistle's is: the registry fallthrough would build a
                // sherpa DIRECTORY config for a three-file own-engine pack.
                BuiltInBackendIds.TINYASR -> loadTinyAsrBackend(
                    context, languageOverride, onSiblingSwitch,
                    // The pre-unload gate's verdict, already evaluated once.
                    tinyasrVerdict?.refusal,
                    // The verdict's covering dir, so the load resolves
                    // nothing again (null = the loader owns resolution);
                    // B1-fix3 rule 6: a resumed session's FROZEN pack
                    // outranks the verdict's resolution, and the load does
                    // not persist it over the global saved path.
                    tinyasrPackDir ?: tinyasrVerdict?.resolvedDir,
                    persistResolution = tinyasrPackDir == null)
                // The LLM backend ("llm") stores its model in the generic preference.
                LlmTranscriptionBackend.BACKEND_ID -> loadLlmBackend(context, onSiblingSwitch)
                // TASK-1164 slice 2, the NAMED load arm (kept deliberately:
                // the "one identity, shared engine" scope): no
                // TranscriptionBackend INSTANCE carries the cohere id, so
                // the registry fallthrough would end at setActiveBackend's
                // backends[id] lookup with "Unknown backend:
                // cohere-transcribe" (proven on device, the 2026-12-12
                // regression battery). The identity is first-class now
                // (the keyed lane through every door); the ENGINE stays
                // the llm one, and a separate instance remains its own
                // deferred task, recorded in the task notes.
                BuiltInBackendIds.COHERE_TRANSCRIBE -> loadCohereBackend(context, onSiblingSwitch)
                // TASK-681: the LAN-offload backend; its loader owns the
                // not-enabled verdict so a disabled service can never fall
                // through to the LLM loader below.
                RemoteOmnivoiceBackend.BACKEND_ID -> loadRemoteBackend(context)
                else -> backendRegistry.byBackendId(preferredBackendId)?.let { descriptor ->
                    loadCatalogBackend(context, descriptor, languageOverride, onSiblingSwitch)
                } ?: loadLlmBackend(context, onSiblingSwitch)
            }

            loadResult.fold(
                onSuccess = {
                    Log.i(TAG, "Backend auto-loaded successfully: $preferredBackendId")
                    val timeout = preferencesManager.keepAliveTimeout.first()
                    backendManager.setKeepAliveTimeout(timeout)
                    // TASK-1409 B2-fix (rule 1): no decode-identity stamp
                    // here anymore. The marker is a NATIVE-CALL-SCOPED
                    // section owned by TinyAsrBackend's wrapper (stamped
                    // before each TinyASR call group, cleared after its
                    // return), so a crash on ANY other engine finds the
                    // marker cleared and no stale tinyasr pack dir
                    // survives into the set-aside arm. The B2
                    // load-scoped stamp covered only the window between
                    // a successful load and the next stamp, and let a
                    // sherpa speaker pass or a Gemma load run UNDER the
                    // TinyASR stamp.
                },
                onFailure = { return Result.failure(it) }
            )
        }

        return Result.success(Unit)
    }

    /**
     * TASK-1339: the ONE predicate exempting the omni_runner lane from the
     * RAM-derived chunk-cap tightening (and its minimum-chunk refusal): the
     * decode runs in the runner SUBPROCESS, so the policy's in-process
     * attention pricing does not apply (see the call site for the full
     * reasoning). Named, not inlined, so the exemption is testable without
     * driving a constrained-memory pipeline run.
     */
    internal fun runnerLaneExemptFromMemoryTightening(backend: TranscriptionBackend): Boolean =
        backend is LlmTranscriptionBackend && backend.runsDecodeInSubprocess

    /**
     * TASK-626: true when the warm [activeBackend] holds a different model
     * than the saved path names for [preferredBackendId] (same id, different
     * variant). The saved path is the single source every writer converges on
     * (useModel persists the variant choice; [loadCatalogBackend] persists
     * its resolution), so this one comparison covers them all. A blank side
     * is no identity claim, not a mismatch: every shipped backend reports a
     * concrete path while ready (unload nulls path and readiness together),
     * and a blank saved path means auto-resolution, which the loader
     * persists so the mismatch cannot flap. One corner keeps serving warm
     * by design: a variant DELETED while its backend stays warm leaves the
     * saved path blank (deleteModel clears it) and the resident engine
     * answers until idle-unload, exactly as before this fix.
     *
     * The expected side deliberately does NOT reuse [modelPathForBackend]:
     * its unknown-id fallback answers the GENERIC Gemma path, which would
     * compare an unrelated preference against e.g. an external engine whose
     * record is mid-deletion (registry descriptor already gone) and
     * manufacture a reload whose only outcome is failing a request the old
     * code served warm. Unknown-to-the-registry ids carry no path identity.
     */
    private suspend fun variantChanged(
        activeBackend: TranscriptionBackend?,
        preferredBackendId: String,
        cohereKeyedBundle: String?,
        /** TASK-1409 B1-fix3 (review rule 6): a resumed session's frozen
         * tinyasr pack; when set, IT is the expected path (the saved slot
         * may name another note's language choice), the one exception to
         * the saved-path identity below. */
        tinyasrPackDir: String? = null,
    ): Boolean {
        val loaded = activeBackend?.getModelPath()?.takeIf { it.isNotBlank() } ?: return false
        val expected = when {
            // The resume's frozen pack is the identity for tinyasr.
            preferredBackendId == BuiltInBackendIds.TINYASR && tinyasrPackDir != null ->
                tinyasrPackDir
            preferredBackendId == LlmTranscriptionBackend.BACKEND_ID ->
                preferencesManager.modelPath.first()
            // TASK-1164 slice 2: the cohere id's saved identity is the KEYED
            // variant directory, so the expected side is the BUNDLE resolved
            // inside it (bundle against the warm engine's litertlm FILE,
            // never a directory against a file: the interim's generic-lane
            // comparison manufactured exactly that reload, TASK-1176 F2).
            // The value is pre-resolved by the caller and shared with the
            // [laneEquivalent] seam, so one residency evaluation pays one
            // keyed read plus one walk. A keyed lane that resolves nothing
            // answers the null convention above (no claim); unreachable in
            // practice for this id, since the fail-closed seam has already
            // folded and reloaded on a blank keyed lane before this check
            // can run.
            preferredBackendId == BuiltInBackendIds.COHERE_TRANSCRIBE ->
                cohereKeyedBundle
            else -> backendRegistry.byBackendId(preferredBackendId)
                ?.modelPathFlow?.invoke(preferencesManager)?.first()
        } ?: return false
        return expected.isNotBlank() && expected != loaded
    }

    /**
     * TASK-546 AC3: whether the warm backend's CONFIGURED language differs
     * from what this request would configure (the override when present, the
     * preference otherwise), resolved through the same policy the load path
     * uses. Null resident (the interface default) or an unknown-to-the-catalog
     * id carries no language identity: warm, the [variantChanged] convention.
     * The backend stores blank-resolved config values as "auto", so the
     * expected side normalizes identically before comparing.
     */
    private suspend fun languageResidencyMismatch(
        context: Context,
        activeBackend: TranscriptionBackend?,
        preferredBackendId: String,
        languageOverride: String?,
    ): Boolean {
        // Blank = no claim, the null convention: the real backend never stores
        // a blank (the store normalizes the blank resolution to "auto"), so a
        // blank answer means "this backend does not track its language"
        // (test doubles, non-sherpa engines) and stays warm.
        val resident = activeBackend?.getConfiguredLanguage()?.takeIf { it.isNotEmpty() } ?: return false
        val preference = languageOverride ?: preferencesManager.transcriptionLanguage.first()
        val phoneLanguage = com.antivocale.app.util.LocaleManager.phoneLanguage(context)
        val expected = when {
            // TASK-462: externals resolve through the same policy's external
            // arm (the record's family decides capability); a null record is
            // an unresolvable backend, not a mismatch (stays warm).
            // TASK-1409 B1-fix2 (review rule 1): the expected side is the
            // FINAL config language (the pin folded through the family's
            // own vocabulary and defaults), the same value the backend's
            // getConfiguredLanguage reports from the load, so the two
            // sides can never disagree about the fold (a German external
            // whisper under a global it pin answered "de" resident and
            // "auto" expected, reloading every note).
            preferredBackendId.startsWith(ExternalModelRecord.BACKEND_ID_PREFIX) -> {
                val id = preferredBackendId.removePrefix(ExternalModelRecord.BACKEND_ID_PREFIX)
                val record = externalModelStore.byId(id) ?: return false
                TranscriptionLanguagePolicy.externalConfigLanguage(record, preference, phoneLanguage)
            }
            else -> {
                val entry = BundledCatalog.byId(preferredBackendId) ?: return false
                // TASK-1409 B1-fix (/simplify round): the expected side IS
                // the loader's resolution, not a mirror of it (a future edit
                // to one arm that missed the other would reload every
                // request). The vocabulary path is the RESIDENT variant's,
                // which equals the loaded one in the steady state this
                // check serves.
                resolveEntryLanguage(
                    context, entry, languageOverride,
                    activeBackend?.getModelPath())
            }
        }
        return expected.ifBlank { "auto" } != resident
    }

    /**
     * TASK-853: the whistle loader. The saved path is the variant DIR
     * (every backend's convention: the Active pill, the delete dialog,
     * and variantChanged's predicates assume it); the .cact filename is
     * derived at config time from the variant's own catalog data. The
     * language is
     * the passLanguage resolution through [resolveEntryLanguage] (TASK-1409
     * B1-fix: a pin the variant does not know is coerced, auto maps to
     * detect); the backend itself retires codes outside the engine's seven
     * to detect, and the residency check's expected side goes through the
     * SAME resolution, so the two sides speak one vocabulary.
     */
    private suspend fun loadWhistleBackend(
        context: Context,
        languageOverride: String?,
        /** TASK-909/904/1381: sibling-switch stamp (see ensureBackendLoaded). */
        onSiblingSwitch: (suspend () -> Unit)? = null,
    ): Result<Unit> {
        // The filename is CATALOG DATA (the entry's own default-variant
        // file), not a literal here: a future variant with a different
        // filename must not silently strand auto-resolution. singleOrNull
        // encodes the one-file assumption loudly.
        val entry = BundledCatalog.byId(BuiltInBackendIds.WHISTLE)
            ?: return Result.failure(TranscriptionException.NotInitialized())
        // The FILENAME follows the variant the SAVED PATH names (the
        // resolution convention the language picker uses): a future
        // non-default variant with its own filename must not silently fall
        // back to the default's.
        val savedDirProbe = backendRegistry.byBackendId(BuiltInBackendIds.WHISTLE)
            ?.modelPathFlow?.invoke(preferencesManager)?.first()
        val cactName = (entry.variantForSavedPath(savedDirProbe) ?: entry.defaultVariant)
            .files.singleOrNull()?.name
            ?: return Result.failure(TranscriptionException.NotInitialized())
        // The saved-path convention is the variant DIR (every other
        // backend's convention: the Active pill, the delete dialog, and
        // variantChanged's endsWith predicates all assume it); the .cact
        // file is derived at config time.
        val savedDir = backendRegistry.byBackendId(BuiltInBackendIds.WHISTLE)
            ?.modelPathFlow?.invoke(preferencesManager)?.first()
        val resolvedDir = when {
            !savedDir.isNullOrBlank() && File(File(savedDir), cactName).isFile -> savedDir
            else -> SherpaModelDownloader.of(BuiltInBackendIds.WHISTLE).getModelPath(context)
        } ?: return Result.failure(TranscriptionException.NotInitialized())
        val cactPath = File(File(resolvedDir), cactName).absolutePath
        // TASK-1381/1384: the twin of the catalog auto-resolution rule
        // (armOrFlagAutoResolutionDrift). The ONE strict recognizer collapses
        // every current whistle heal to the no-drift case (a single variant
        // in the catalog, pinned in BundledModelCatalogTest), so neither
        // lane marks today; the rule stays generic for a future second
        // variant.
        // TASK-1381/1384: the shared auto-resolution drift arm (the ONE
        // strict recognizer collapses every current whistle heal to the
        // no-drift case, pinned in BundledModelCatalogTest; the rule
        // stays generic for a future second variant).
        val whistleDescriptor = backendRegistry.byBackendId(BuiltInBackendIds.WHISTLE)
            ?: return Result.failure(TranscriptionException.NotInitialized())
        val autoResolutionVariantDrift = armAutoResolutionDrift(
            entry, whistleDescriptor, savedDir, resolvedDir, onSiblingSwitch)
        val language = resolveEntryLanguage(context, entry, languageOverride, resolvedDir)
        val load = backendManager.setActiveBackend(
            backendId = BuiltInBackendIds.WHISTLE,
            context = context,
            config = BackendConfig.WhistleConfig(
                cactPath = cactPath,
                language = language,
            )
        )
        // TASK-1381: the shared drift tail (the single-variant catalog keeps
        // the branch dark today, a premise pinned in
        // BundledModelCatalogTest).
        return stampAutoResolutionDrift(
            BuiltInBackendIds.WHISTLE, autoResolutionVariantDrift, load, onSiblingSwitch)
    }

    /**
     * TASK-1409 B1: the ONE pack resolution for a CONCRETE TinyASR
     * language, across every installed pack. The declared rule (TASK-1422):
     * among the INSTALLED variants covering the language, the pack the user
     * SELECTED (the saved path) wins when it is valid and not set aside;
     * otherwise the FIRST in catalog order answers (en sits in several
     * packs, fa in two; a selection that is not installed or does not cover
     * the language changes nothing). A language covered only by a
     * NON-installed catalog pack answers the download offer; one no pack
     * covers answers the plain refusal with the installed union. Null for a
     * blank language (auto: the per-file decision owns the pack) or a
     * missing entry.
     */
    internal sealed interface TinyAsrPackResolution {
        /** The installed pack DIR to load (hashes verified at the load). */
        data class Resolved(val dir: String) : TinyAsrPackResolution

        /** Only a non-installed catalog pack covers the language. */
        data class Offer(val variant: CatalogVariant) : TinyAsrPackResolution

        /** No catalog pack covers the language. */
        data class Refused(val installedLanguages: List<String>) : TinyAsrPackResolution

        /**
         * TASK-1409 B2-fix (rule 2): an installed pack covers the
         * language, but the engine closed the app on it and the store set
         * it aside. The typed verdict is the quarantined-pack load error
         * (a ModelLoadError subtype, so the fallback owner's arms answer
         * it), with the language riding along; the download offer is the
         * verdict it REPLACES for this shape.
         */
        data class SetAside(val dir: String) : TinyAsrPackResolution

        /**
         * The ONE mapping to the typed verdict a caller surfaces: the
         * download offer for [Offer], the plain refusal for [Refused],
         * the set-aside error for [SetAside], null for [Resolved]
         * (servable) .
         */
        fun toError(language: String): TranscriptionException? = when (this) {
            is Offer -> TranscriptionException.LanguagePackNotInstalled(
                language, variant.name, variant.estimatedSizeMB)
            is Refused -> TranscriptionException.LanguageNotAvailable(
                language, installedLanguages)
            is SetAside -> TranscriptionException.PackQuarantined(dir, language)
            is Resolved -> null
        }
    }

    /**
     * Covering-first and lazy: only the COVERING variants' dirs are
     * probed (usually one to five of the 38), and the first VALID one
     * answers [TinyAsrPackResolution.Resolved] without walking the rest.
     * TASK-1422: the user's SELECTED pack (the saved path's variant) is
     * answered FIRST among the valid covering candidates, so an explicit
     * choice routes the request instead of losing to catalog order
     * (measured on English: 7.7 WER on en-ru-uk against 10.8 on
     * en-es-it-pt); a selection that is not one of those candidates (not
     * installed, not covering this language) or is set aside changes
     * nothing and the catalog-order walk decides. The installed-union walk
     * (every dir) runs only when NO catalog pack covers the language, for
     * the [TinyAsrPackResolution.Refused] payload.
     */
    private suspend fun tinyasrResolvePack(
        context: Context,
        language: String,
    ): TinyAsrPackResolution? {
        if (language.isBlank()) return null
        val entry = BundledCatalog.byId(BuiltInBackendIds.TINYASR) ?: return null
        val manager = SherpaModelManager.of(BuiltInBackendIds.TINYASR)
        val covering = entry.variants.filter { variant ->
            TinyAsrLanguageChoice.isCovered(language, entry.languagesFor(variant))
        }
        val storage = manager.getModelStorageDir(context)
        // TASK-1409 B2-fix (rule 2): installed-but-set-aside is its OWN
        // verdict, distinct from not-installed. A pack the engine closed
        // the app on answers SetAside (the honest typed error and the
        // fallback owner's input), never the download offer the old
        // installable-only filter produced for an INSTALLED pack.
        val validDirs = covering.mapNotNull { variant ->
            File(storage, variant.dirName).takeIf { manager.isValidModelDir(it) }
        }
        // TASK-1422: the selection first. The saved path names a variant
        // through the ONE strict dirName recognizer, and only a candidate
        // of THIS resolution counts: a selected pack that is not installed,
        // not valid, or does not cover the language stays out, and a
        // set-aside one is skipped exactly like the catalog walk below
        // skips it.
        val selectedPackDir = modelPathForBackend(BuiltInBackendIds.TINYASR)
            .let { saved -> entry.recognizedVariantForSavedPath(saved) }
            ?.let { selected -> validDirs.firstOrNull { it.name == selected.dirName } }
            ?.takeIf { !TinyAsrPackQuarantine.isQuarantined(context, it.absolutePath) }
        selectedPackDir?.let { return TinyAsrPackResolution.Resolved(it.absolutePath) }
        validDirs.firstOrNull {
            !TinyAsrPackQuarantine.isQuarantined(context, it.absolutePath)
        }?.let { return TinyAsrPackResolution.Resolved(it.absolutePath) }
        validDirs.firstOrNull()?.let {
            return TinyAsrPackResolution.SetAside(it.absolutePath)
        }
        covering.firstOrNull()?.let { return TinyAsrPackResolution.Offer(it) }
        return TinyAsrPackResolution.Refused(
            SherpaModelManager.tinyasrInstalledLanguages(context).toList())
    }

    /**
     * TASK-1409 B1: the ONE per-request language verdict, resolved without
     * touching any backend: the typed error when the language cannot be
     * served (offer or plain refusal), the covering installed pack's dir
     * when it can, both nulls for auto. The ensure gate returns the
     * refusal before anything is displaced; the loader consumes the dir
     * instead of resolving again.
     */
    private class TinyAsrLanguageVerdict(
        val refusal: TranscriptionException?,
        val resolvedDir: String?,
    )

    private suspend fun tinyasrLanguageVerdict(
        context: Context,
        languageOverride: String?,
    ): TinyAsrLanguageVerdict {
        val entry = BundledCatalog.byId(BuiltInBackendIds.TINYASR)
            ?: return TinyAsrLanguageVerdict(null, null)
        val language = resolveEntryLanguage(context, entry, languageOverride)
        val resolution = tinyasrResolvePack(context, language)
        return TinyAsrLanguageVerdict(
            refusal = resolution?.toError(language),
            resolvedDir = (resolution as? TinyAsrPackResolution.Resolved)?.dir,
        )
    }

    /**
     * TASK-1409 B1-fix3 (review rule 5): the ONE remembered-pack capture
     * both switch sites share: the RESIDENT engine's own path (the
     * in-memory authority), the saved path only as a fallback when no
     * resident answered. Captured BEFORE the switch attempt: a heal inside
     * the switch must never redefine "previous" by re-reading the saved
     * path after the fact.
     */
    private suspend fun rememberedTinyAsrPackDir(backend: TranscriptionBackend): String? =
        backend.getModelPath()
            ?: modelPathForBackend(BuiltInBackendIds.TINYASR)?.takeIf { it.isNotBlank() }

    /**
     * TASK-1409 B1: the pack-switch attempt both auto hooks share (the
     * per-file decision and the whole-file single-chunk policy). A heard
     * language ANOTHER installed pack covers is servable: one switch
     * through the existing load path (hashes verified, the covering dir
     * handed down so the load does not resolve again). Null = no installed
     * pack covers it, the caller keeps the original refusal; a failure =
     * the error to surface instead (the switch's load error, or the typed
     * download offer when only a non-installed pack covers the language).
     *
     * TASK-1409 B1-fix (review rule 4): a successful switch tells the row
     * through [onRowPackLoaded] with the covering dir, so the row names the
     * pack that DECODES, not the one the pre-decision credit stamped.
     *
     * TASK-1409 B1-fix3 (review rules 5 and 7): the switch loads the
     * covering pack WITHOUT a language pin (the decode re-hears through
     * the per-call policy, and a pinned identity made the next automatic
     * note languageMismatch-reload the SAME pack) and the load NEVER heals
     * onto a sibling (a corrupt covering pack is removed and reported, not
     * replaced by a pack that is neither the requested one nor the user's;
     * the callers' below-threshold return decides what decodes next).
     */
    private suspend fun switchToCoveringPack(
        context: Context,
        refusal: TranscriptionException.LanguageNotAvailable,
        /** The CURRENT row's switch stamp: a mid-run pack change marks the
         *  row that switched, never the one-shot flag the next unrelated
         *  row would consume (the code-review finding). The stamp survives
         *  ONLY for the load's saved-pack drift tail (B1-fix3 rule 5: the
         *  language-driven arm never heals onto a sibling, so it never
         *  stamps); the switch itself stamps nothing (rule 2). */
        onRowSwitch: (suspend () -> Unit)?,
        onRowPackLoaded: (suspend (String) -> Unit)? = null,
    ): Result<Unit>? {
        val resolution = tinyasrResolvePack(context, refusal.language)
        val resolved = resolution as? TinyAsrPackResolution.Resolved ?: run {
            // Not switchable. TASK-1409 B2-fix2 (rule A): a covering pack
            // that is INSTALLED but SET ASIDE is its own verdict, not the
            // original refusal and not silence: the typed set-aside error
            // rides to the callers, whose below-threshold return must NOT
            // decode the note on the remaining packs' default (Italian
            // delivered as French with a SUCCESS) but hand it to the
            // funnel's decision instead.
            return when (resolution) {
                is TinyAsrPackResolution.Offer ->
                    Result.failure(resolution.toError(refusal.language)!!)
                is TinyAsrPackResolution.SetAside ->
                    Result.failure(resolution.toError(refusal.language)!!)
                else -> null
            }
        }
        Log.i(TAG, "TinyASR language ${refusal.language} sits in another installed pack; switching")
        return loadTinyAsrBackend(
            // B1-fix4 (review rule 4): "" like the failed switch's return,
            // never null: null re-reads the GLOBAL preference, and a
            // concrete pin there became the covering pack's IDENTITY (the
            // load then refused naming the wrong language, or decoded the
            // wrong one) while the decode re-hears through the per-call
            // policy anyway.
            context, languageOverride = "", onSiblingSwitch = onRowSwitch,
            // The resolution already proved the language servable; the
            // dir is handed down so the load resolves nothing again.
            pinRefusal = null, resolvedPackDir = resolved.dir,
        ).onSuccess {
            // TASK-1409 B1-fix2 (review rule 2a, /simplify round): the row
            // names the pack that actually LOADED: the RESIDENT engine's
            // own model path (the same in-memory authority variantChanged
            // trusts). resolved.dir is only the pre-load request.
            val loaded = backendManager.getActiveBackend()?.getModelPath()
            onRowPackLoaded?.invoke(loaded?.takeIf { it.isNotBlank() } ?: resolved.dir)
        }
    }

    /**
     * TASK-1409 B2-fix2 (/simplify round): the ONE rule both below-
     * threshold switch arms apply. A failed switch may return to the
     * previous pack (a RESIDENCY RESTORE only since the close round's
     * review point 5: nothing ever decodes there; the note ends with
     * the covering pack's typed load error) ONLY for a plain load
     * failure: the download OFFER keeps its remedy (the covering pack
     * is not installed, nothing was displaced), and the set-aside
     * verdict is not a load failure to return from but TinyASR saying
     * it cannot serve the note, which the funnel reruns on a covering
     * engine instead.
     */
    private fun switchFailureAllowsReturnToPreviousPack(
        switchError: Throwable,
    ): Boolean =
        switchError !is TranscriptionException.LanguagePackNotInstalled &&
            switchError !is TranscriptionException.PackQuarantined

    /** The row-stamp closure the switch and the dispatch site share. */
    private fun rowSwitchStamp(taskId: String): suspend () -> Unit =
        { runCatching { logDao.setSwitchedToSibling(taskId) } }

    /**
     * TASK-1409 B1-fix (review rule 4): the row's name update for a mid-run
     * pack switch; metadata-only, never breaking the run (the same contract
     * as the pre-decision credit's [LogDao.setModelName] write: rethrow
     * cancellation, swallow everything else).
     */
    private fun rowPackNameUpdater(taskId: String, context: Context): suspend (String) -> Unit =
        { dir ->
            runCatching {
                logDao.setModelName(taskId, variantAwareDisplayName(
                    context, backendRegistry.byBackendId(BuiltInBackendIds.TINYASR), dir))
            }.onFailureRethrowingCancel()
        }

    /**
     * TASK-1409: the TinyASR loader, the whistle shape. The saved path is
     * the variant DIR; the three UNPACKED file names (asr pack, Silero
     * VAD, tinylid) are CATALOG DATA derived ONCE by the config's own
     * pack-role factory. The language is the passLanguage resolution; a
     * pin the pack does not cover fails HERE, before any backend is
     * displaced (the task's decision: the typed error, never a silent
     * fallback). A typed corruption/missing verdict from the backend's
     * pre-native gate rides ONE of two heals (B1-fix3 rule 5): the
     * saved-path arm the generic catalog loader also rides (delete, heal
     * onto the sibling, one retry), while every LANGUAGE-driven
     * resolution (covering pack, pin, frozen resume pack) rides the
     * no-sibling heal (delete and report; see
     * [loadWithLanguageSwitchHeal]).
     */
    private suspend fun loadTinyAsrBackend(
        context: Context,
        languageOverride: String?,
        /** TASK-909/904/1381: sibling-switch stamp (see ensureBackendLoaded). */
        onSiblingSwitch: (suspend () -> Unit)? = null,
        /** TASK-1409 A2 (simplify): the pre-unload gate's already-evaluated
         *  verdict, passed down so the load evaluates the refusal once.
         *  TASK-1409 B1: typed as the base class, the offer verdict joined
         *  the refusal. Null = servable; a non-null verdict fails the load
         *  here. NO default: omitting it must be a compile error, or a
         *  future caller silently loads an uncovered pin. */
        pinRefusal: TranscriptionException?,
        /** TASK-1409 B1 (simplify): the verdict's covering pack dir, when
         *  the caller already resolved one (the ensure gate and the two
         *  switch hooks). Null = this load owns the resolution; a non-null
         *  dir is TRUSTED (its variant was validated by the resolution
         *  that produced it, typically this same request). */
        resolvedPackDir: String? = null,
        /** TASK-1409 B1-fix3 (review rule 6): the resumed session's FROZEN
         *  pack loads WITHOUT touching the saved path (another note's
         *  language decision moved it; the session's own stint must not
         *  fight over the global preference). False suppresses the
         *  save-after-success persist and the drift arm. */
        persistResolution: Boolean = true,
    ): Result<Unit> {
        val entry = BundledCatalog.byId(BuiltInBackendIds.TINYASR)
            ?: return Result.failure(TranscriptionException.NotInitialized())
        val descriptor = backendRegistry.byBackendId(BuiltInBackendIds.TINYASR)
            ?: return Result.failure(TranscriptionException.NotInitialized())
        val savedDir = descriptor.modelPathFlow(preferencesManager).first()
        val variant = entry.variantForSavedPath(savedDir)
        val language = resolveEntryLanguage(context, entry, languageOverride)
        // The not-servable verdict BEFORE any load (the task's decision:
        // the typed error, never a silent fallback). The verdict is the
        // ensureBackendLoaded gate's ONE evaluation, passed down.
        pinRefusal?.let { return Result.failure(it) }
        val threads = preferencesManager.threadCount.first()
        fun configFor(dir: String): BackendConfig.TinyAsrConfig? {
            // The variant is re-derived PER DIR: the heal's sibling retry
            // (and B1's second pack) must name ITS files, not the
            // entry-time variant's; an unrecognized dir keeps the
            // entry-time resolution.
            val perDir = entry.recognizedVariantForSavedPath(dir) ?: variant
            return BackendConfig.TinyAsrConfig.forPackDir(dir, perDir, threads, language)
        }
        // TASK-1409 B1: a CONCRETE language picks its covering installed
        // pack (the user's selected pack first when it covers the language,
        // catalog order after; TASK-1422), replacing the saved-path
        // resolution for that request; auto keeps the saved-path behavior
        // (the per-file decision owns the pack). A caller-handed dir skips
        // the resolution (one evaluation per request, the A2 contract);
        // the resolve runs lazily so the handed-dir switch pays none
        // (/simplify round: it was computed and discarded).
        val savedPackHealthy = !savedDir.isNullOrBlank() &&
            SherpaModelManager.of(BuiltInBackendIds.TINYASR).isValidModelPath(savedDir)
        // /simplify round: the saved slot's quarantine verdict is evaluated
        // ONCE and feeds both the resolution arm and the persist gate
        // below (the pin-key rebuild makes repeated reads pure waste).
        val savedSetAside = !savedDir.isNullOrBlank() &&
            TinyAsrPackQuarantine.isQuarantined(context, savedDir)
        val resolvedDir = when {
            resolvedPackDir != null -> resolvedPackDir
            language.isNotBlank() -> {
                // Non-null for a non-blank language once the entry resolved
                // above; the guard keeps the contract explicit.
                val resolution = tinyasrResolvePack(context, language)
                    ?: return Result.failure(TranscriptionException.NotInitialized())
                when (resolution) {
                    // Servable: the resolution's own dir.
                    is TinyAsrPackResolution.Resolved -> resolution.dir
                    else -> return Result.failure(resolution.toError(language)!!)
                }
            }
            // Auto (or a blank resolution): the saved-path resolution. The
            // saved-dir health verdict is the ONE the drift decision below
            // reads (/simplify round: the dir choice and the drift arm must
            // not disagree over the same disk state). TASK-1409 B2: a
            // set-aside pack never serves as the saved resolution (auto
            // falls onto the next installed pack instead, the same
            // re-resolution a fresh install runs); the last-resort manager
            // answer below may still name it when NOTHING else is
            // installed, and the set-aside guard inside loadOn
            // refuses it (the engine-fallback arm then serves the note).
            else -> when {
                savedPackHealthy && !savedSetAside -> savedDir
                else -> resolveActiveTinyAsrPackDirLastResort(context, fallbackPath = savedDir)
            }
        } ?: return Result.failure(TranscriptionException.NotInitialized())
        // TASK-1409 B1-fix2 (review rule 3): the resolution PERSISTS ONLY
        // AFTER a load succeeds on it. The save used to run before the
        // load: a failed switch left the saved path on the broken pack, so
        // the request died AND every later request retried the broken one
        // (the heal chain only fires on typed verdicts). The damage tell
        // keeps its own rule (B1-fix rule 2): armed only when the SAVED dir
        // was broken, never for a healthy-saved language selection; and a
        // FAILED load now moves nothing and tells nothing (nothing moved).
        suspend fun loadOn(dir: String): Result<Unit> {
            // TASK-1409 B2 (criterion 3), close round: the set-aside guard,
            // the LAST word on which pack may load, lives INSIDE the loader
            // so every loadOn caller answers it: the handed-down dirs (a
            // frozen resume pack, a covering switch) and, the hole this
            // closes, the heal's SIBLING RETRY (the unfiltered sibling
            // resolution could name the quarantined pack the deletion just
            // created). No heal fires on the refusal: the files are intact
            // (the engine, not the bytes, is the suspect). The
            // ModelLoadError family the engine-fallback arm catches
            // answers.
            if (TinyAsrPackQuarantine.isQuarantined(context, dir)) {
                return Result.failure(TranscriptionException.PackQuarantined(dir))
            }
            val config = configFor(dir)
                ?: return Result.failure(TranscriptionException.NotInitialized())
            return backendManager.setActiveBackend(
                backendId = BuiltInBackendIds.TINYASR,
                context = context,
                config = config)
        }
        val load = loadOn(resolvedDir)
        // TASK-1409 B1-fix3 (review rule 5): a pack resolution the LANGUAGE
        // drove (a handed-down covering dir, a concrete pin, the frozen
        // resume pack) NEVER heals onto a sibling: the no-sibling heal
        // removes the broken pack and answers the typed verdict for the
        // caller's below-threshold return to decide what decodes next.
        // The sibling heal exists for the saved-path damage class; applied
        // during a language change it loaded a pack that was neither the
        // requested one nor the user's, moved the saved path onto it, and
        // the re-decision then refused on it.
        val noSiblingHeal = resolvedPackDir != null || language.isNotBlank()
        val healed = if (noSiblingHeal) {
            loadWithLanguageSwitchHeal(context, descriptor, resolvedDir, savedDir, load)
        } else {
            // The saved-path arm keeps the classic heal chain (it owns its
            // own persist and stamps; its answer is final).
            loadWithTypedHeal(context, descriptor, resolvedDir, onSiblingSwitch, ::loadOn, load)
        }
        if (healed != null) return healed
        // TASK-1409 B2-fix2 (rule A): while the SAVED pack is set aside,
        // the substitute the auto resolution fell onto serves THIS NOTE
        // ONLY. Persisting it would silently rewrite the user's choice
        // the moment the set-aside lifts (the saved slot would name a
        // pack they never picked, the exact drift the store exists to
        // keep visible); a blank or broken-beyond-repair saved slot keeps
        // the classic persist (a fresh install's first resolution, or a
        // removed pack's successor).
        if (persistResolution && !savedSetAside && load.isSuccess && resolvedDir != savedDir) {
            descriptor.saveModelPath(preferencesManager, resolvedDir)
            if (!savedPackHealthy &&
                armOrFlagAutoResolutionDrift(entry, BuiltInBackendIds.TINYASR, savedDir, resolvedDir, onSiblingSwitch)
            ) {
                onSiblingSwitch?.invoke()
            }
        }
        // TASK-1409 B2-fix (rule 1): no decode-identity stamp here. The
        // marker lives ONLY inside TinyAsrBackend's native-call wrapper
        // (stamped before each call group, cleared after the return);
        // this load-scoped stamp left the marker live across the whole
        // run, so a crash on another engine or between calls misread it.
        return load
    }

    /**
     * TASK-1409 B2: the auto-arm resolution skipping set-aside packs
     * ([SherpaModelManager.resolveActiveModelPath]'s walk with the
     * quarantine filter): catalog order, first valid dir the engine may
     * still load. Null when every installed pack is set aside (the caller
     * falls to the manager's own answer, which the loader's set-aside
     * guard then refuses).
     */
    private fun resolveActiveTinyAsrPackDir(context: Context): String? {
        val entry = BundledCatalog.byId(BuiltInBackendIds.TINYASR) ?: return null
        val manager = SherpaModelManager.of(BuiltInBackendIds.TINYASR)
        val storage = manager.getModelStorageDir(context)
        return entry.variants.firstNotNullOfOrNull { variant ->
            installableTinyAsrPackDir(context, manager, storage, variant)
        }?.absolutePath
    }

    /**
     * TASK-1409 close (review point 1): the ONE last-resort resolution the
     * loader's auto arm and the heal's sibling share: the FILTERED walk
     * first (catalog order over the packs the engine may still load), the
     * manager's own answer only when nothing loadable remains (that answer
     * may name a set-aside pack; loadOn's guard then refuses it and the
     * honest verdict surfaces, the documented everything-else-set-aside
     * shape).
     */
    private fun resolveActiveTinyAsrPackDirLastResort(
        context: Context,
        fallbackPath: String? = null,
    ): String? =
        resolveActiveTinyAsrPackDir(context)
            ?: SherpaModelManager.of(BuiltInBackendIds.TINYASR)
                .resolveActiveModelPath(context, fallbackPath = fallbackPath)

    /**
     * TASK-1409 B2: the ONE installable-pack predicate the covering
     * resolution ([tinyasrResolvePack]) and the auto re-resolution
     * ([resolveActiveTinyAsrPackDir]) share: a variant dir the manager
     * validates AND the set-aside store does not refuse (the engine closed
     * the app on a set-aside pack; reloading it is the crash loop the
     * filter exists to break). One owner so the two resolution paths
     * cannot drift apart on that rule.
     */
    private fun installableTinyAsrPackDir(
        context: Context,
        manager: SherpaModelManager,
        storage: File,
        variant: CatalogVariant,
    ): File? =
        File(storage, variant.dirName).takeIf {
            manager.isValidModelDir(it) &&
                !TinyAsrPackQuarantine.isQuarantined(context, it.absolutePath)
        }

    /**
     * TASK-1409 B2-fix2 (rule A): THE funnel decision, the one owner of
     * every engine-fallback rerun. Called from exactly three failure
     * exits and nowhere else: the decode fold ([runFinalFunnel], before
     * anything is surfaced), and the small caller's loop (for the load
     * phase's [RequestMainOutcome.LoadFailed] and a THROWN decode error
     * riding [RequestMainOutcome.Errored]). A fresh TinyASR run whose
     * failure the pure predicate classes as "this engine cannot serve
     * the note" reruns on the first covering candidate; a RERUN whose
     * own LOAD failed pops the queue on ANY failure class (the rule's
     * "if the first does not load, the next is tried"). Null = surface
     * the failure on its own designed surface.
     */
    private suspend fun decideEngineFallback(
        state: RequestRunState,
        failure: Throwable,
        /** Whether this failure left the run at the LOAD phase (the
         * loop's LoadFailed outcome) rather than the decode fold: the
         * queue-advance rule accepts ANY load class, while a rerun's
         * decode failure fails the note honestly. */
        fromLoadFailure: Boolean,
    ): RequestMainOutcome.Restart? {
        if (!engineFallbackEnabled) return null
        if (state.engineFallbackFrom != null) {
            if (fromLoadFailure && state.fallbackQueue.isNotEmpty()) {
                Log.w(TAG, "Fallback ${state.engineFallbackFrom}'s load failed " +
                    "(${failure.message}); trying ${state.fallbackQueue.first()}")
                return RequestMainOutcome.Restart(
                    state.fallbackQueue.first(), state.engineFallbackFrom,
                    state.fallbackQueue.drop(1))
            }
            return null
        }
        if (state.phase2BackendId != BuiltInBackendIds.TINYASR) return null
        if (!tinyAsrCannotServeFailure(state.context, failure)) return null
        val language = engineFallbackLanguageHint(state, failure)
        val candidates = pickTinyAsrFallbackCandidates(state.context, language)
        if (candidates.isEmpty()) return null
        // Code-review round (important): ask the STORE, not the run state.
        // A session can ENGAGE mid-run (the measured arm writes its row
        // long after the gate hydrated resumeSession), and a live tinyasr
        // session must not survive a same-id restart: the rerun's gate
        // would hydrate it and resume the stint's tail on ANOTHER engine,
        // the cross-model stitch the identity freeze refuses.
        val session = runCatching { sessionDao.getSession(state.taskId) }.getOrNull()
            ?: state.resumeSession
        if (session != null && session.backendId == BuiltInBackendIds.TINYASR) {
            return landPartialThenRerun(state, candidates)
        }
        Log.w(TAG, "TinyASR cannot serve the note (${failure.message}); " +
            "rerunning it on ${candidates.first()}")
        return RequestMainOutcome.Restart(
            candidates.first(), BuiltInBackendIds.TINYASR, candidates.drop(1))
    }

    /**
     * TASK-1409 B2-fix2 (rule A): the pure predicate. Is this failure one
     * of the classes where TinyASR cannot serve the note? The load
     * family's non-transient members (a typed load error, the set-aside
     * refusal; the corrupt/missing verdicts keep their re-download
     * surface and an unreadable dir is a maybe the walk never answers),
     * a native refusal the engine answered without aborting, an
     * unhealable not-initialized, and the language refusals ONLY when an
     * installed pack the store set aside covers that language (otherwise
     * the honest answer is the pick-a-language error or the download
     * offer, both their own designed surfaces). Internal for the funnel
     * tests.
     */
    internal fun tinyAsrCannotServeFailure(context: Context, failure: Throwable): Boolean {
        if (failure is TranscriptionException.NativeError) return true
        if (failure is TranscriptionException.NotInitialized) return true
        if (failure is TranscriptionException.PackQuarantined) return true
        if (failure is TranscriptionException.UnreadableModelLoad) return false
        if (failure is TranscriptionException.CorruptModelFiles) return false
        if (failure is TranscriptionException.MissingModelFiles) return false
        if (failure is TranscriptionException.ModelLoadError) return true
        val language = when (failure) {
            is TranscriptionException.LanguageNotAvailable -> failure.language
            is TranscriptionException.LanguagePackNotInstalled -> failure.language
            else -> return false
        }
        return setAsidePackCoversLanguage(context, language)
    }

    /**
     * TASK-1409 B2-fix2 (rule A): does an INSTALLED pack the store set
     * aside cover [language]? The language refusals qualify for the
     * funnel only in that shape: the pack exists on disk, the engine
     * closed the app on it, and the note's language is exactly what it
     * would have served (the emulator case: Italian heard, the Greek
     * pack loaded, the Italian pack set aside). The coverage vocabulary
     * is the manager's set-aside walk (dir-validity checked) through the
     * ONE membership rule, the same pairing the backend's choice uses.
     */
    private fun setAsidePackCoversLanguage(context: Context, language: String): Boolean =
        language.isNotBlank() && TinyAsrLanguageChoice.isCovered(
            language, SherpaModelManager.tinyasrSetAsideLanguages(context).toList())

    /**
     * TASK-1409 B2-fix2 (rule A): the note's language for the candidate
     * walk, in the rule's order: the request's override (through the ONE
     * raw-pin resolver, so the phone sentinel resolves to the locale code
     * instead of leaking through as a literal), else the language the
     * failure itself carries (the heard or pinned language of a language
     * refusal, the pack verdict's decided language), else unknown (null).
     * A resumed stint's frozen pin arrives as the request's language
     * override (the resume hydration), so it needs no arm of its own.
     */
    private suspend fun engineFallbackLanguageHint(
        state: RequestRunState,
        failure: Throwable,
    ): String? {
        runCatching { resolveRawPin(state.context, state.languageOverride) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
        return when (failure) {
            is TranscriptionException.LanguageNotAvailable -> failure.language
            is TranscriptionException.LanguagePackNotInstalled -> failure.language
            is TranscriptionException.PackQuarantined -> failure.language
            else -> null
        }
    }

    /**
     * TASK-1409 B2-fix (rule 2): the ONE fallback owner. The candidates
     * are the INSTALLED engines the registry composes (built-ins AND the
     * external imports: a user import that covers the language is a
     * candidate, the rule says so explicitly), skipping hidden-on-build
     * and silently-demoted ids (the demotion's own rule: the explicit
     * pick is the only re-enable). With a KNOWN language only the
     * engines that cover it qualify, ordered by the app's own quality
     * rule (measured WER for the language, then size, ties stable on the
     * registry order); with unknown coverage every installed engine
     * qualifies. Empty when nothing qualifies (the callers surface the
     * typed honest failure). The failed TinyASR backend itself never
     * re-enters the list.
     */
    internal suspend fun pickTinyAsrFallbackCandidates(
        context: Context,
        languageHint: String?,
    ): List<String> = runCatching {
        // The same build-visibility rule the fast-entry walk applies (a
        // cohere pick on a build without its runner would only fail its
        // own load; skipping it here keeps the rerun bound for genuine
        // engine failures).
        val runnerPresent = OmniRunnerExecutor.runnerPresent(context)
        // The note's language, in the ordering vocabulary the quality
        // table uses. The auto/system sentinels are NOT languages: they
        // mean unknown coverage, and the walk then lets every installed
        // engine serve (the rule's "nessuna se ignota").
        val language = languageHint?.trim()
            ?.takeIf {
                it.isNotBlank() && it != TranscriptionLanguagePolicy.PREF_AUTO &&
                    it != TranscriptionLanguagePolicy.PREF_SYSTEM
            }
            ?.let { DeviceFitSuggestion.orderingLanguage(it) }
        val measurements = ModelAccuracy.load(context)
        // ONE demotion read for the whole walk (the per-id shape re-read
        // the same underlying set for every candidate).
        val demotedIds = runCatching { silentModelDemoter.demotedBackends.first() }
            .getOrDefault(emptySet())
        data class Candidate(
            val id: String,
            val languages: Set<String>,
            val sizeMb: Long,
            val wer: Double?,
        )
        val all = backendRegistry.backends
            .filter { it.backendId != BuiltInBackendIds.TINYASR }
            .filter { !BuiltInBackendIds.hiddenOnThisBuild(it.backendId, runnerPresent) }
            .filter { it.backendId !in demotedIds }
            .mapNotNull { descriptor ->
                val id = descriptor.backendId
                // The installed truth is the UNION of the two sources the
                // old walk used: the descriptor's path (the preference/store
                // flow the externals and the llm lane ride) and the sherpa
                // disk walk (a family whose active dir is valid on disk).
                // Either answer installs the candidate.
                // runCatching per candidate: ONE unreadable preference
                // flow must not empty the whole walk (the fail-open rule
                // the walk's callers rely on); it degrades to that id not
                // being installed, never to no candidates at all.
                val path = runCatching { modelPathForBackend(id) }.getOrDefault("")
                val pathResolves = path.isNotBlank() && File(path).exists()
                // ONE disk probe per sherpa candidate (the walk is a full
                // variant validation), resolved lazily: only when the
                // preference path answers nothing.
                val diskPath = if (pathResolves ||
                    id == LlmTranscriptionBackend.BACKEND_ID ||
                    id.startsWith(ExternalModelRecord.BACKEND_ID_PREFIX)
                ) {
                    null
                } else {
                    runCatching { SherpaModelManager.of(id).resolveActiveModelPath(context) }
                        .getOrNull()
                }
                if (!pathResolves && diskPath == null) return@mapNotNull null
                val installedPath = if (pathResolves) path else diskPath.orEmpty()
                // Code-review round: the coverage vocabulary is the
                // INSTALLED VARIANT's declared list, never the entry-level
                // one (gigaam's entry claims en+ru while its only variant
                // covers ru; whisper's entry-level list is empty while its
                // variants carry the languages): the entry set overclaims
                // (a wrong-language SUCCESS) and underclaims (a valid
                // candidate never offered) in both directions. Externals
                // keep the record's own declared list.
                val languages = if (id.startsWith(ExternalModelRecord.BACKEND_ID_PREFIX)) {
                    backendRegistry.languagesFor(id)
                } else {
                    runCatching {
                        val entry = BundledCatalog.byId(id)
                        val variant = entry?.recognizedVariantForSavedPath(installedPath)
                        when {
                            variant != null -> entry!!.languagesFor(variant).toSet()
                            entry != null -> entry.languages.toSet()
                            else -> emptySet()
                        }
                    }.getOrDefault(emptySet())
                }
                Candidate(
                    id = id,
                    languages = languages,
                    // TASK-1409 B2-fix2 (rule A): the SIZE is the dir
                    // tree's file sum through the same [modelSizeBytes]
                    // every other footprint reads (File.length() on a
                    // DIRECTORY answers the dir entry's own size, a few
                    // kB that never matched model-accuracy.json's
                    // footprint and left the order to the registry).
                    sizeMb = modelSizeBytes(File(installedPath)) / (1024L * 1024L),
                    // TASK-1409 B2-fix2 (rule A): the VARIANT key for the
                    // quality table is the installed path's own name: the
                    // sherpa convention stores the VARIANT DIR as the
                    // saved path, so parentFile.name named the entry's
                    // storage root and every wer lookup keyed on a
                    // variant that does not exist.
                    wer = language?.let {
                        DeviceFitSuggestion.qualityWer(
                            id, File(installedPath).name, it, measurements)
                    },
                )
            }
        // Rule 2's coverage wall: with a KNOWN language only the engines
        // that cover it are candidates (a fallback that cannot serve the
        // note's language would deliver wrong text as SUCCESS, the exact
        // outcome the rule bans); with unknown coverage only the
        // MULTILINGUAL engines qualify (TASK-1409 B2-fix2 rule A: a
        // single-language engine handed an unknown-language note is a
        // guaranteed wrong-language decode, never GigaAM's Russian for an
        // arbitrary voice note; the engines that declare more than one
        // language are the ones that hear the note and pick). The base-code
        // match mirrors the pin vocabulary (zh-Hans covers zh; no-Bokmal
        // covers no).
        val covering = all.filter { candidate ->
            if (language == null) {
                // TASK-1409 B2-fix2 (rule A): unknown language, so the
                // candidate must decide the language itself: only
                // genuinely multilingual coverage qualifies (the named
                // threshold's comment carries the rule).
                candidate.languages.size >= MIN_DECLARED_LANGUAGES_FOR_UNKNOWN_NOTE
            } else {
                candidate.languages.any { declared ->
                    // The project's ONE comparator (the nb/nn->no and
                    // underscore folds the hand-rolled base match lost).
                    com.antivocale.app.util.LanguageTags.sameLanguage(language, declared)
                }
            }
        }
        // The app's own quality order: language coverage first (all
        // candidates cover by the wall above), best measured WER for the
        // language, then size; stable on ties so the catalog order
        // survives.
        DeviceFitSuggestion.order(
            models = covering,
            userLanguage = language.orEmpty(),
            sizeMb = { it.sizeMb },
            languages = { it.languages },
            wer = { it.wer },
        ).map { it.id }
    }.getOrDefault(emptyList())

    /**
     * TASK-1409 B1-fix3 (review rule 5): the language-driven arm's typed
     * heal: remove the corrupt/missing pack and answer the load's own
     * verdict, with NO sibling retry (the rule 5 text: the repair never
     * picks a brother during a change for language). The saved path moves
     * ONLY when it names the removed dir itself: B1-fix4 (review rule 7)
     * it falls onto the resolver's next installed pack (a dangling slot
     * while siblings exist was the defect) and the takeover ARMS the
     * TASK-1358 drift tell, cleared only when the removed one was the
     * LAST. Then the entry goes not-installed and the same
     * share-surface retirement healModelDir applies fires (the alias must
     * not stay selectable). The twin-check/delete head is deliberately the
     * second copy of healModelDir's (a third lives in loadCohereBackend):
     * the tails differ by rule, and unifying them would parameterize the
     * sibling takeover this arm exists to refuse.
     */
    private suspend fun loadWithLanguageSwitchHeal(
        context: Context,
        descriptor: BackendDescriptor,
        resolvedPath: String,
        savedDir: String?,
        load: Result<Unit>,
    ): Result<Unit>? {
        val loadFailure = load.exceptionOrNull()
        if (loadFailure !is TranscriptionException.CorruptModelFiles &&
            loadFailure !is TranscriptionException.MissingModelFiles
        ) {
            return null
        }
        if (updateTwinOwns(File(resolvedPath))) {
            return Result.failure(updateTwinDeferralError(File(resolvedPath)))
        }
        val manager = SherpaModelManager.of(descriptor.backendId)
        if (!manager.deleteModel(resolvedPath)) {
            return Result.failure(TranscriptionException.ModelLoadError(
                "model dir could not be removed: $resolvedPath"))
        }
        Log.w(TAG, "Language-driven load removed the broken pack $resolvedPath; " +
            "no sibling taken (the Models tab re-offers the download)")
        val savedNamedRemoved = savedDir != null &&
            File(savedDir).absolutePath == File(resolvedPath).absolutePath
        val remaining = manager.resolveActiveModelPath(context)
        if (savedNamedRemoved) {
            // B1-fix4 (review rule 7): the saved slot does not stay empty
            // while other packs are installed: it falls back to the next
            // installed one (catalog order, the resolver's own answer),
            // exactly like a fresh install's first resolution; only a
            // last-pack removal clears it. The takeover is TOLD (code
            // review F3): the slot now names a pack the user never chose,
            // so the TASK-1358 one-shot drift flag arms and the entry's
            // next row says so (the run itself failed; a stamp would have
            // no row to land on).
            if (remaining != null) {
                descriptor.saveModelPath(preferencesManager, remaining)
                BundledCatalog.byId(descriptor.backendId)?.let { entry ->
                    armOrFlagAutoResolutionDrift(entry, descriptor.backendId, savedDir, remaining, null)
                }
            } else {
                descriptor.clearModelPath(preferencesManager)
            }
        }
        if (remaining == null) {
            // The entry just went not-installed: the same retirement
            // healModelDir applies (a stale drift flag, the selectable
            // share alias, a dangling refinement pin).
            preferencesManager.clearHealedPathDrift(descriptor.backendId)
            shareTargetManager.onModelDeletedNow(descriptor.backendId)
            shareShortcutManager.refresh()
            preferencesManager.clearRefinementPinIfNaming(descriptor.backendId)
        }
        return load
    }

    /**
     * TASK-1409 (simplify): the loader-shared drift arm, extracted from
     * its third copy (the whistle, tinyasr and generic catalog loaders
     * carried it verbatim). Persists a resolution's variant takeover and
     * arms the drift tell; false when saved already names the resolved
     * dir.
     */
    private suspend fun armAutoResolutionDrift(
        entry: com.antivocale.app.data.catalog.CatalogEntry,
        descriptor: BackendDescriptor,
        savedDir: String?,
        resolvedDir: String,
        onSiblingSwitch: (suspend () -> Unit)?,
    ): Boolean {
        if (resolvedDir == savedDir) return false
        // The DESCRIPTOR owns the write (the loadCatalogBackend
        // convention): one home per backend for path storage.
        descriptor.saveModelPath(preferencesManager, resolvedDir)
        // The ARM's verdict IS the drift flag: a resolution onto the SAME
        // variant (the single-variant collapses, an unrecognized retired
        // dirName) is no drift to tell, and armOrFlagAutoResolutionDrift
        // answers exactly that (its return value, which the pre-extraction
        // copies assigned; dropping it stamped same-variant takeovers).
        return armOrFlagAutoResolutionDrift(
            entry, descriptor.backendId, savedDir, resolvedDir, onSiblingSwitch)
    }

    /**
     * TASK-1409 (simplify): the loader-shared drift tail. On success the
     * row is told and no flag debt may survive; on failure the stamp
     * never happened, so the debt falls back to the one-shot flag (the
     * TASK-1358 "a failed load keeps the next row's mark" rule).
     */
    private suspend fun stampAutoResolutionDrift(
        backendId: String,
        drifted: Boolean,
        load: Result<Unit>,
        onSiblingSwitch: (suspend () -> Unit)?,
    ): Result<Unit> {
        if (drifted) {
            if (load.isSuccess) onSiblingSwitch?.invoke()
            else preferencesManager.armHealedPathDrift(backendId)
        }
        return load
    }

    /**
     * TASK-1409 (simplify): the loader-shared entry-language resolution
     * (the preference read with the request-side override, resolved
     * through the ONE policy every config-builder site shares).
     *
     * TASK-1409 B1-fix (review rule 1b): every entry EXCEPT TinyASR coerces
     * a concrete pin against the LOADED variant's catalog languages (a
     * native engine validates the pin literally; sherpa's Whisper decoder
     * exits the process on an unknown language). The TinyASR arm keeps the
     * RAW resolution: its typed pack gate (tinyasrResolvePack) owns the
     * vocabulary and answers the download offer or plain refusal for any
     * pin, and coercing here would silence both.
     */
    private suspend fun resolveEntryLanguage(
        context: Context,
        entry: com.antivocale.app.data.catalog.CatalogEntry,
        languageOverride: String?,
        /** The path whose variant's languages are the pin's vocabulary (the
         *  variant that will LOAD, so a healed resolution names its own
         *  languages); null falls to the default variant's list. */
        resolvedDir: String? = null,
    ): String {
        val preference = languageOverride ?: preferencesManager.transcriptionLanguage.first()
        val phoneLanguage = com.antivocale.app.util.LocaleManager.phoneLanguage(context)
        if (entry.id == BuiltInBackendIds.TINYASR) {
            return TranscriptionLanguagePolicy.resolveOffline(preference, phoneLanguage)
        }
        return TranscriptionLanguagePolicy.resolveForEntry(
            phoneLanguage = phoneLanguage,
            preference = preference,
            entry = entry,
            knownLanguages = TranscriptionLanguagePolicy.offeredLanguages(resolvedDir, entry),
        )
    }

    /**
     * TASK-1241: the 1.19.x download-completion bug stored the variant
     * DIRECTORY in the generic llm model path (the preference is a FILE
     * path). Both llm-lane loaders resolve such a stored value through the
     * shared [LlmTranscriptionBackend.litertlmBundleIn] walk and heal the
     * preference ONCE: the bundle is intact inside the stored directory,
     * so a user who hit the bug recovers at the next load with no
     * re-download. A value that is neither a file nor a resolvable
     * directory passes through untouched so the backend keeps its honest
     * verdict (file not found / empty or truncated), never a silent
     * no-model.
     */
    private suspend fun llmLaneModelPath(): String? {
        val saved = preferencesManager.modelPath.first() ?: return null
        val bundle = LlmTranscriptionBackend.litertlmBundleIn(File(saved)) ?: return saved
        Log.w(TAG, "Healed the stored llm model path (TASK-1241: it named a variant directory): $saved")
        // The persist is best-effort hygiene: the load proceeds on the
        // resolved bundle regardless (a failed heal write retries next load).
        runCatching { preferencesManager.saveModelPath(bundle.absolutePath) }
            .onFailure { Log.w(TAG, "Heal persist failed, the load proceeds: ${it.message}") }
        return bundle.absolutePath
    }

    /**
     * TASK-1164 slice 2: the Cohere lane's saved identity, ONE lane for
     * every door (the interim's split persistence is retired). The KEYED
     * preference holds the variant directory; this resolves the .litertlm
     * bundle inside it, the same bundle-against-bundle identity the
     * [laneEquivalent] seam and [variantChanged] compare, so the load and
     * the residency checks can never disagree about what "the same model"
     * means. Null when the keyed lane is blank or its directory resolves
     * no bundle: every consumer treats that as NO identity (the seam folds
     * fail-closed, the load answers the honest no-model verdict).
     */
    private suspend fun cohereKeyedBundlePath(): String? =
        preferencesManager.sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE).first()
            ?.let { dir -> LlmTranscriptionBackend.litertlmBundleIn(java.io.File(dir))?.absolutePath }

    /**
     * TASK-1164 slice 2 (the interim TASK-1176 loader it replaces): the
     * load reads the KEYED lane only. Every door now writes it (the Models
     * tab, the completion, the shortcut, the SPI), the startup
     * CohereIdentityCarryOver heals what older builds left in the generic
     * slot, and a generic value is the GEMMA lane's alone: falling back to
     * it after a headless activation would serve the Gemma bundle credited
     * as Cohere, the exact class the interim's preferred-keyed ordering
     * closed.
     *
     * TASK-1177: the load rides the TASK-661 heal contract (the second
     * copy of the heal skeleton beside [healModelDir], kept inline because
     * no TranscriptionBackend instance carries the cohere id: the
     * deliberate slice-2 seam, its own deferred task). The backend's pin gate types a corrupt
     * bundle [TranscriptionException.CorruptModelFiles]; only that verdict
     * deletes anything (the dir goes, the Models tab re-offers the
     * download) and a validating sibling variant takes over with ONE
     * transparent retry. No nested heal: a corrupt sibling gets its own
     * heal chain on the next request (the sherpa arm's bound).
     *
     * TASK-1339 AC#3a (closes the TASK-1164 slice 2 gap this KDoc used
     * to name): the successful sibling takeover fires [onSiblingSwitch],
     * the same stamp the sherpa arm passes so the History row says the
     * chosen variant was not the one used. The no-sibling arm stamps
     * nothing (nothing served).
     */
    private suspend fun loadCohereBackend(
        context: Context,
        onSiblingSwitch: (suspend () -> Unit)? = null,
    ): Result<Unit> {
        val modelPath = cohereKeyedBundlePath()
            ?: return Result.failure(TranscriptionException.NotInitialized())
        val load = backendManager.setActiveBackend(
            backendId = LlmTranscriptionBackend.BACKEND_ID,
            context = context,
            config = BackendConfig.LiteRTConfig(modelPath = modelPath)
        )
        if (load.exceptionOrNull() !is TranscriptionException.CorruptModelFiles) {
            return load
        }

        // The heal: delete the corrupt VARIANT DIR (the bundle's parent).
        val manager = SherpaModelManager.of(BuiltInBackendIds.COHERE_TRANSCRIBE)
        val corruptDir = java.io.File(modelPath).parentFile
        // TASK-1351 (condition a): an update twin owns the dir - defer.
        if (corruptDir != null && updateTwinOwns(corruptDir)) {
            return Result.failure(updateTwinDeferralError(corruptDir))
        }
        val deleted = corruptDir?.let { manager.deleteModel(it.absolutePath) } == true
        if (!deleted) {
            Log.e(TAG, "Cohere heal deletion FAILED at $corruptDir; " +
                "delivering the generic error and retrying the heal on the next load")
            return Result.failure(TranscriptionException.ModelLoadError(
                "model dir could not be removed: $corruptDir"))
        }
        Log.w(TAG, "Cohere heal deleted $corruptDir; the Models tab offers the re-download")

        val siblingDir = manager.resolveActiveModelPath(context)
            ?.let { java.io.File(it) }
            ?.takeIf { it.isDirectory }
        // Review round (TASK-1177): every Cohere variant is a DISTINCT
        // LANGUAGE bundle, and resolveActiveModelPath picks catalog order,
        // so an unguarded switch would silently transcribe the user's
        // language with the wrong model. A sibling may take over only when
        // it SHARES a language with the corrupt variant; otherwise the
        // corrupt verdict stands and the Models tab re-offers the download.
        // TASK-1319: the rule moved to CohereVariantLanguages, shared with
        // the delete arm's fallback (ONE copy, no second derivation).
        val corruptDirName = java.io.File(modelPath).parentFile?.name
        val languageCompatible = siblingDir == null ||
            CohereVariantLanguages.siblingSharesLanguage(corruptDirName, siblingDir.name)
        val sibling = if (languageCompatible) {
            siblingDir?.let { dir ->
                LlmTranscriptionBackend.litertlmBundleIn(dir)?.let { bundle -> dir to bundle }
            }
        } else {
            null
        }
        return if (sibling != null) {
            preferencesManager.saveSherpaModelPath(
                BuiltInBackendIds.COHERE_TRANSCRIBE, sibling.first.absolutePath)
            // TASK-1358: the stamp-less lanes reach this arm through the
            // completing-session resume (and, on builds with the runner, the
            // fast arm); the same one-shot rule as the llm heal applies.
            if (onSiblingSwitch == null) {
                preferencesManager.armHealedPathDrift(BuiltInBackendIds.COHERE_TRANSCRIBE)
            }
            backendManager.setActiveBackend(
                backendId = LlmTranscriptionBackend.BACKEND_ID,
                context = context,
                config = BackendConfig.LiteRTConfig(modelPath = sibling.second.absolutePath)
            )
                // TASK-1339 AC#3a: only a takeover that actually loads stamps.
                .onSuccess { onSiblingSwitch?.invoke() }
        } else {
            preferencesManager.clearSherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE)
            // TASK-1358: the entry just went not-installed; drop a stale drift flag.
            preferencesManager.clearHealedPathDrift(BuiltInBackendIds.COHERE_TRANSCRIBE)
            // TASK-1164 slice 2: the generic slot is the GEMMA lane's and
            // stays untouched here (the interim's clear-it-when-this-load-
            // came-from-it branch died with the generic fallback); a value
            // this lane never reads cannot dangle for it.
            // Mirror the Models-tab delete's share-surface retirement (the
            // alias must not stay selectable for a not-installed model).
            shareTargetManager.onModelDeletedNow(BuiltInBackendIds.COHERE_TRANSCRIBE)
            shareShortcutManager.refresh()
            // TASK-1320: the delete arms' dangling-pin scrub, same
            // retirement set (the keyed lane just emptied; a pin on this
            // entry would dangle).
            preferencesManager.clearRefinementPinIfNaming(BuiltInBackendIds.COHERE_TRANSCRIBE)
            load
        }
    }

    private suspend fun loadLlmBackend(
        context: Context,
        onSiblingSwitch: (suspend () -> Unit)? = null,
    ): Result<Unit> {
        val modelPath = llmLaneModelPath()
        if (modelPath.isNullOrBlank()) {
            return Result.failure(TranscriptionException.NotInitialized())
        }
        val load = backendManager.setActiveBackend(
            backendId = LlmTranscriptionBackend.BACKEND_ID,
            context = context,
            config = BackendConfig.LiteRTConfig(modelPath = modelPath)
        )
        if (load.exceptionOrNull() !is TranscriptionException.CorruptModelFiles) {
            return load
        }
        // Review round (TASK-1177): the catalog Gemma flow (entry "llm")
        // lands PINNED bundles under files/models/<variant-dir>/, so the
        // backend's gate types corrupt Gemma bundles exactly like Cohere's,
        // and this lane heals under the same contract (the generic
        // modelPath preference is this lane's store; the entry's variants
        // share one language set, so no cross-language sibling guard here).
        // The legacy FLAT gemma files sit directly in files/models/ and name
        // no variant dir, so the gate never fires for them.
        val manager = SherpaModelManager.of(LlmTranscriptionBackend.BACKEND_ID)
        val corruptDir = java.io.File(modelPath).parentFile
        // TASK-1351 (condition a): an update twin owns the dir - defer.
        if (corruptDir != null && updateTwinOwns(corruptDir)) {
            return Result.failure(updateTwinDeferralError(corruptDir))
        }
        val deleted = corruptDir?.let { manager.deleteModel(it.absolutePath) } == true
        if (!deleted) {
            Log.e(TAG, "LLM heal deletion FAILED at $corruptDir; " +
                "delivering the generic error and retrying the heal on the next load")
            return Result.failure(TranscriptionException.ModelLoadError(
                "model dir could not be removed: $corruptDir"))
        }
        Log.w(TAG, "LLM heal deleted $corruptDir; the Models tab offers the re-download")
        val siblingDir = manager.resolveActiveModelPath(context)
            ?.let { java.io.File(it) }
            ?.takeIf { it.isDirectory }
        val siblingBundle = siblingDir?.let { LlmTranscriptionBackend.litertlmBundleIn(it) }
        return if (siblingBundle != null) {
            preferencesManager.saveModelPath(siblingBundle.absolutePath)
            // TASK-1358: on the stamp-less lanes (summary, punctuation, the
            // two-pass fast load, the completing resume) this persist
            // overwrites the user's variant choice with no row ever told, so
            // the one-shot drift flag arms: the entry's first transcription
            // stamps its row and consumes it. The transcription lane's own
            // heal stamps through [onSiblingSwitch] and arms nothing.
            if (onSiblingSwitch == null) {
                preferencesManager.armHealedPathDrift(LlmTranscriptionBackend.BACKEND_ID)
            }
            backendManager.setActiveBackend(
                backendId = LlmTranscriptionBackend.BACKEND_ID,
                context = context,
                config = BackendConfig.LiteRTConfig(modelPath = siblingBundle.absolutePath)
            )
                // TASK-1339 AC#3b: the Gemma takeover stamped nothing before
                // this fix; only a takeover that actually loads stamps.
                .onSuccess { onSiblingSwitch?.invoke() }
        } else {
            preferencesManager.clearModelPath()
            // TASK-1358: the entry just went not-installed; a stale drift
            // flag has no one to warn and would outlive its model.
            preferencesManager.clearHealedPathDrift(LlmTranscriptionBackend.BACKEND_ID)
            shareTargetManager.onModelDeletedNow(LlmTranscriptionBackend.BACKEND_ID)
            shareShortcutManager.refresh()
            // TASK-1323: the delete arms' dangling-pin scrub (this lane's
            // deleteGemmaVariant deactivate branch already carries it); the
            // gemma lane just emptied and a pin naming it would dangle.
            preferencesManager.clearRefinementPinIfNaming(LlmTranscriptionBackend.BACKEND_ID)
            load
        }
    }

    /**
     * TASK-681: the LAN-offload loader. No model lives on disk: the
     * configuration is the Settings triple (enabled, endpoint, key) and the
     * endpoint doubles as the path identity. A disabled toggle or a blank
     * endpoint is the [TranscriptionException.NotInitialized] no-model UX
     * (the error notification's model-selection action), never a silent
     * fallthrough to the LLM loader.
     */
    private suspend fun loadRemoteBackend(context: Context): Result<Unit> {
        if (!preferencesManager.remoteOmnivoiceEnabled.first()) {
            return Result.failure(TranscriptionException.NotInitialized())
        }
        val endpoint = preferencesManager.remoteOmnivoiceEndpoint.first().trim()
        if (endpoint.isBlank()) {
            return Result.failure(TranscriptionException.NotInitialized())
        }
        return backendManager.setActiveBackend(
            backendId = RemoteOmnivoiceBackend.BACKEND_ID,
            context = context,
            config = BackendConfig.RemoteConfig(
                baseUrl = endpoint,
                apiKey = preferencesManager.remoteOmnivoiceApiKey.first().trim(),
                model = preferencesManager.remoteOmnivoiceModel.first().trim(),
            )
        )
    }

    private suspend fun loadCatalogBackend(
        context: Context,
        descriptor: BackendDescriptor,
        /** TASK-546 AC3: request-scoped language override; null reads the preference. */
        languageOverride: String?,
        /** TASK-909/904: sibling-switch stamp (see ensureBackendLoaded). */
        onSiblingSwitch: (suspend () -> Unit)? = null,
    ): Result<Unit> {
        val entry = BundledCatalog.byId(descriptor.backendId)
            ?: return Result.failure(TranscriptionException.NotInitialized())
        // The saved path is the user's explicit variant choice (useModel(variant)): honor
        // it when it still exists. Only fall back to auto-resolution when the saved path
        // is blank or its directory is gone (deleted, cleaner).
        val savedPath = descriptor.modelPathFlow(preferencesManager).first()
        val resolvedPath = when {
            !savedPath.isNullOrBlank() && File(savedPath).isDirectory -> savedPath
            else -> SherpaModelManager.of(entry.id).resolveActiveModelPath(context, fallbackPath = savedPath)
        } ?: return Result.failure(TranscriptionException.NotInitialized())
        // Persist the resolved path so the rest of the app (UI, benchmark) sees a valid path.
        // TASK-1381/1384: the drift a resolution leaves is VARIANT-shaped on
        // EVERY lane (armOrFlagAutoResolutionDrift): a different variant
        // stamps THIS request's row at the load's success tail below on a
        // callback lane or arms the one-shot flag on a callback-less lane,
        // and the same variant in another directory marks nothing.
        val autoResolutionVariantDrift = armAutoResolutionDrift(
            entry, descriptor, savedPath, resolvedPath, onSiblingSwitch)
        // Language wiring is catalog data: languageOption (online Nemotron) passes "auto"
        // or a code per stream; passLanguage (offline Whisper) maps "auto" to "" so the
        // model auto-detects and passes a concrete code through; everything else gets "".
        // Single-language variants (Distil-IT) are forced later in SherpaBackend, which
        // keeps winning over this resolution. TASK-546 AC3: a per-request override
        // speaks the same vocabulary and replaces the read, never the stored value.
        // TASK-547 note: the shared resolver reads the DEVICE locale (the
        // system one, not the app locale) for the phone pin.
        // TASK-1409 B1-fix: the coercion vocabulary is the RESOLVED
        // variant's languages (the one about to load).
        val language = resolveEntryLanguage(context, entry, languageOverride, resolvedPath)
        val label = entry.resourceTitlePair()
            ?.let { (resId, args) -> context.placeholderAwareString(resId, args) }
            ?: (entry.display as? CatalogDisplay.Literal)?.text.orEmpty()
        suspend fun loadOn(path: String): Result<Unit> = configureSherpaBackend(
            backendId = descriptor.backendId,
            modelPath = path,
            label = label,
            language = language,
            context = context,
            modelType = entry.modelType,
        )
        val load = loadOn(resolvedPath)
        // TASK-1409: the typed-heal chain (the TASK-660 layer-2 block,
        // extracted so the named tinyasr arm rides the SAME semantics
        // instead of copying it). Null = no typed verdict, the caller's
        // own tail keeps flowing.
        loadWithTypedHeal(context, descriptor, resolvedPath, onSiblingSwitch, ::loadOn, load)
            ?.let { return it }
        // TASK-1381: the current-row stamp for a variant drift the resolution
        // itself healed (the TASK-1358 adjacent defect). On success the row is
        // told and no flag debt may survive (the Sibling retry path above
        // already stamped: the second write here is the same idempotent
        // boolean, review F3). On failure the stamp never happened, so the
        // debt falls back to the one-shot flag: the resolved path was already
        // persisted, so without the arm the next request would see saved ==
        // resolved and the variant takeover would be permanently untold
        // (review F1; TASK-1358's "a failed load keeps the next row's mark").
        // The typed heal-chain early returns above stay outside this fallback:
        // the sibling-retry failure keeps its TASK-1358 callback-lane shape.
        return stampAutoResolutionDrift(
            descriptor.backendId, autoResolutionVariantDrift, load, onSiblingSwitch)
    }

    /**
     * TASK-1409: the typed-heal chain extracted from the generic catalog
     * loader's tail (TASK-660 layer 2, widened by TASK-885/904/1351/1358)
     * so the NAMED tinyasr arm rides the same semantics instead of a
     * copy. Runs only when [load] failed with a typed corruption or
     * missing verdict; every branch returns that load's definitive
     * result, and null means "no typed verdict, keep flowing" (the
     * caller's own tail owns that case). [loadOn] retries a sibling on
     * its fresh path exactly once.
     */
    private suspend fun loadWithTypedHeal(
        context: Context,
        descriptor: BackendDescriptor,
        resolvedPath: String,
        onSiblingSwitch: (suspend () -> Unit)?,
        loadOn: suspend (String) -> Result<Unit>,
        load: Result<Unit>,
    ): Result<Unit>? {
        val loadFailure = load.exceptionOrNull()
        if (loadFailure !is TranscriptionException.CorruptModelFiles &&
            loadFailure !is TranscriptionException.MissingModelFiles
        ) {
            return null
        }
        when (val heal = healModelDir(context, descriptor, resolvedPath)) {
            HealOutcome.DeletionFailed -> return Result.failure(
                TranscriptionException.ModelLoadError(
                    "model dir could not be removed: $resolvedPath"))
            HealOutcome.DeferredToRecovery -> return Result.failure(
                updateTwinDeferralError(File(resolvedPath)))
            is HealOutcome.Sibling -> {
                // TASK-1358: the stamp-less-lane rule (the fast pass and
                // the completing resume reach this arm without a
                // callback). Armed BEFORE the retry: the saved path
                // already moved, so a failed retry (a transient load
                // failure) must not lose the next row's mark.
                if (onSiblingSwitch == null) {
                    preferencesManager.armHealedPathDrift(descriptor.backendId)
                }
                val retry = loadOn(heal.path)
                val retryFailure = retry.exceptionOrNull()
                if (retryFailure != null) {
                    // Bounded: NO nested heal here. The saved path (the
                    // sibling) gets its own heal chain on the NEXT
                    // request; self-limiting, one variant per request.
                    // Review F2: the re-raise carries NO sibling flag
                    // (the plain healed copy names the actual remedy).
                    return Result.failure(
                        when (retryFailure) {
                            is TranscriptionException.CorruptModelFiles ->
                                TranscriptionException.CorruptModelFiles(retryFailure.detail)
                            is TranscriptionException.MissingModelFiles ->
                                TranscriptionException.MissingModelFiles(retryFailure.detail)
                            else -> retryFailure
                        })
                }
                // TASK-909/904: stamp the switch on the row.
                onSiblingSwitch?.invoke()
                return retry
            }
            HealOutcome.NoSibling -> return load
        }
    }

    /**
     * TASK-887/904: the heal's tri-state outcome (the Boolean could not
     * say WHICH success landed, and the History row's copy needs exactly
     * that). TASK-904: SIBLING carries the freshly saved path so the
     * load can be retried ONCE on it instead of failing the request.
     */
    /**
     * TASK-1351 (condition a): true when an update twin (-update/-old)
     * sits beside [dir], which means the update lane owns it - an
     * in-flight swap window, or a crash leftover the startup recovery
     * will settle.
     */
    private fun updateTwinOwns(dir: File?): Boolean =
        dir != null && com.antivocale.app.data.download.UpdateDirNames.hasTwin(dir)

    /** The heal lanes' shared deferral: the one honest failure copy. */
    private fun updateTwinDeferralError(dir: File): TranscriptionException.ModelLoadError {
        Log.w(TAG, "Model dir heal deferred: an update twin owns $dir")
        return TranscriptionException.ModelLoadError(
            "model dir is owned by an interrupted revision update " +
                "(recovered at the next app start): $dir")
    }

    private sealed interface HealOutcome {
        /** The directory could not be deleted; nothing was claimed. */
        data object DeletionFailed : HealOutcome

        /**
         * TASK-1351 (condition a): an update twin (-update/-old) sits
         * beside the dir, so the update lane owns it: nothing was deleted
         * or rebuilt; the startup recovery settles the twins.
         */
        data object DeferredToRecovery : HealOutcome

        /** Deleted, and this sibling variant took over the saved path. */
        data class Sibling(val path: String) : HealOutcome

        /** Deleted, no sibling: the entry is not-installed and re-downloadable. */
        data object NoSibling : HealOutcome
    }

    /**
     * TASK-660 layer 2 (widened by TASK-885 to the missing-files verdict):
     * deletes the bad model DIRECTORY and re-resolves
     * the saved path the same WAY as the Models-tab delete (delete dir; a
     * remaining healthy sibling variant stays active, none leaves the entry
     * not-installed for a clean re-download), INCLUDING the tab's
     * share-surface retirement on the cleared branch (review F2: the alias
     * must not stay selectable for a not-installed model) and its
     * refinement-pin scrub (TASK-1320: the delete arms' dangling-pin rule).
     * The one tab side effect deliberately NOT mirrored is the in-memory
     * CatalogState update: that cache belongs to the Models tab's ViewModel.
     *
     * Layer split, deliberate (reviews F1+F3): the backend's gate leaves the
     * corrupt files ON DISK so its typed verdict stays repeatable for every
     * caller (a direct initialize like the benchmark cannot heal and must not
     * wedge the entry behind a stripped dir); THIS heal then removes the whole
     * directory and rewrites the saved-path preference, which only the
     * orchestrator owns. Returns [HealOutcome.DeletionFailed] when the
     * deletion fails, so the caller downgrades to the generic error instead
     * of claiming removal; [HealOutcome.Sibling] vs [HealOutcome.NoSibling]
     * is the TASK-887 fact the History row's copy keys on.
     */
    private suspend fun healModelDir(
        context: Context,
        descriptor: BackendDescriptor,
        resolvedPath: String,
    ): HealOutcome {
        // TASK-1351 (condition a): deleting here would destroy the
        // rollback's bytes; rebuilding (the re-download the heal offers)
        // would race the recovery's restore. Defer, fail closed.
        if (updateTwinOwns(File(resolvedPath))) {
            return HealOutcome.DeferredToRecovery
        }
        val manager = SherpaModelManager.of(descriptor.backendId)
        val deleted = manager.deleteModel(resolvedPath)
        if (!deleted) {
            // Review F3: with the dir still on disk (and the bad files
            // still in it; the backend no longer strips them), every later
            // load re-runs this heal; claiming removal now would be a lie on
            // every History row until one deletion succeeds.
            Log.e(TAG, "Model dir heal deletion FAILED at $resolvedPath; " +
                "delivering the generic error and retrying the heal on the next load")
            return HealOutcome.DeletionFailed
        }
        Log.w(TAG, "Model dir heal deleted $resolvedPath; " +
            "the Models tab offers the re-download")
        // TASK-1409 close (review point 1): the heal's sibling must skip
        // set-aside packs; tinyasr rides the SAME last-resort resolution
        // the loader's auto arm applies. Every other backend has no
        // quarantine store and keeps the plain walk.
        val next = if (descriptor.backendId == BuiltInBackendIds.TINYASR) {
            resolveActiveTinyAsrPackDirLastResort(context)
        } else {
            manager.resolveActiveModelPath(context)
        }
        if (next != null) {
            descriptor.saveModelPath(preferencesManager, next)
            return HealOutcome.Sibling(next)
        }
        descriptor.clearModelPath(preferencesManager)
        // TASK-1358: the entry just went not-installed; drop a stale drift flag.
        preferencesManager.clearHealedPathDrift(descriptor.backendId)
        // Review F2: mirror the Models-tab delete's share-surface
        // retirement (the alias must not stay selectable for a
        // not-installed model). TASK-738: the suspend form stays so the
        // retirement lands BEFORE the shortcut refresh below.
        shareTargetManager.onModelDeletedNow(descriptor.backendId)
        shareShortcutManager.refresh()
        // TASK-1320: the delete arms' dangling-pin scrub (the entry just
        // became not-installed; a pin on it degrades every two-pass run
        // until the user re-picks).
        preferencesManager.clearRefinementPinIfNaming(descriptor.backendId)
        return HealOutcome.NoSibling
    }

    /**
     * GH #43 (design D3/D6): phase 1 of a two-pass run. Resolves the fast
     * streaming backend through [DualRefinementPolicy], loads it, and runs
     * the normal audio path with a listener that only forwards progress.
     * The first-pass text is force-written to the row (unthrottled, the
     * persistPipelineFailureContext salvage precedent) so it stays visible
     * while phase 2 refines. Returns null whenever the pass does not apply
     * or failed: the request then proceeds single-model exactly as today.
     */
    private suspend fun runRefinementFirstPass(
        taskId: String,
        requestType: String,
        backendOverride: String?,
        /** TASK-546 AC3: the streaming pass loads through the same catalog
         *  config path, so the override applies here too (a re-run must not
         *  stream one language and refine under another). */
        languageOverride: String?,
        filePath: String?,
        prompt: String,
        queuePosition: Int,
        queueTotal: Int,
        context: Context,
        cacheDir: File,
        listener: TranscriptionListener,
        coroutineScope: CoroutineScope,
        onSkipped: (DualRefinementPolicy.SkipOutcome) -> Unit = {},
    ): FirstPassOutcome? {
        // TASK-740 (GH #127): the pin is read HERE (a two-pass candidate is
        // the only consumer; single-model runs never pay the read) and rides
        // the outcome to the caller, which applies it to the phase-2 load.
        // Defensive (the collectSpeakers idiom): a source that cannot answer
        // degrades to inherit-active, never failing the pass.
        val refinePin = runCatching {
            preferencesManager.refinementModelBackendId.first()
        }.getOrDefault("").takeIf(String::isNotBlank)
        // TASK-932 review F2: ONE accurate computation, the same shape the
        // Settings gate resolves (the pin when set, the selected backend
        // otherwise). The fast-id resolution excludes it, so the resolved
        // arm can never equal the refinement target (GH #176); the policy's
        // degenerate check stays as the final guard. The arm is supplied
        // LAZY (its resolution walks every candidate's model dir on disk),
        // so the policy's cheap conditions gate the probe and no copy of
        // them can drift here (a future condition only ever lands in the
        // policy).
        val selectedBackendId = preferencesManager.transcriptionBackend.first()
        val fastId = DualRefinementPolicy.fastBackendFor(
            requestType = requestType,
            backendOverride = backendOverride,
            refinementEnabled = preferencesManager.refinementEnabled.first(),
            selectedBackendId = selectedBackendId,
            fastArm = {
                installedFastBackendId(
                    context, refinePin ?: selectedBackendId, languageOverride)
            },
            refineOverride = refinePin,
        ) ?: return null

        // F1: a fast-model load failure skips phase 1 silently; the run
        // degrades to single-model (the skip token rides the context).
        val load = ensureBackendLoaded(context, fastId, languageOverride)
        if (load.isFailure) {
            Log.i(TAG, "Fast first pass skipped (load failed): ${load.exceptionOrNull()?.message}")
            onSkipped(DualRefinementPolicy.SkipOutcome.plain(DualRefinementPolicy.SKIP_FAST_LOAD_FAILED))
            return null
        }
        // The base listener is passed as-is: processAudioRequest reports
        // failures as return values and never calls the funnel callbacks, so
        // plain delegation (which an empty wrapper reduced to) is identity.
        val result = processAudioRequest(
            taskId = taskId, filePath = filePath, prompt = prompt,
            queuePosition = queuePosition, queueTotal = queueTotal,
            context = context, cacheDir = cacheDir,
            listener = listener, coroutineScope = coroutineScope,
            // TASK-1108: the fast pass's own identity (the id this pass
            // loaded; a mid-stint NotInitialized reloads it, not the
            // accurate backend).
            reEnsureBackend = {
                ensureBackendLoaded(context, fastId, languageOverride,
                    onSiblingSwitch = { runCatching { logDao.setSwitchedToSibling(taskId) } })
            },
        )
        val outcome = result.getOrNull()?.takeIf { it.text.isNotBlank() }
        if (outcome == null) {
            // F2/F3: mid-stream death or a blank pass. The TASK-568 machinery
            // salvaged any partial onto the row; phase 2 supersedes it.
            Log.i(TAG, "Fast first pass produced no usable text; single-model run")
            onSkipped(DualRefinementPolicy.SkipOutcome(DualRefinementPolicy.SKIP_FAST_BLANK))
            return null
        }
        // TASK-579 (AC2, the other direction): a budget-filling loop from the
        // fast pass must not ride the row as the first pass nor survive as
        // the F4/F5 fallback text; the run degrades to single-model instead.
        val fastLoop = RepetitionLoopDetector.detect(outcome.text)
        if (fastLoop != null) {
            val loopMetrics = fastLoop.metrics()
            Log.i(TAG, "Fast first pass repetition loop (${fastLoop.reason} $loopMetrics); single-model run")
            onSkipped(DualRefinementPolicy.SkipOutcome.loopOutcome(DualRefinementPolicy.SKIP_FAST_LOOP, loopMetrics))
            return null
        }
        // Force-write the complete first-pass text so the row shows it while
        // PROCESSING (the interim throttle would otherwise sit on it), and
        // seed the crash-recovery state with it (review F3): phase 2 runs
        // with interim writes suppressed, so without a fresh seed the state
        // goes stale and the interruption dialog misfires mid-run.
        runCatching {
            // TASK-1122 increment 3: the first-pass text spills past the cap
            // like any other one-shot landing.
            transcriptTextStore.landFullInterim(taskId, outcome.text)
            // Phase 4 review: a session CANDIDATE never seeds (the
            // fail-open fast pass of a candidate whose header later
            // engages the session would otherwise arm the interrupted-run
            // dialog for work that parks, the TASK-602 class; the row's
            // interim text is unaffected).
            if (!runIsSessionCandidate) {
                armRecoverySeed(taskId, outcome.text)
            }
        }.onFailureRethrowingCancel {
            // TASK-1137 review: a swallowed CancellationException here let
            // the already-cancelled run continue into phase-2 loading (the
            // house contract this consolidation exists to close).
            Log.w(TAG, "Fast first-pass landing failed for $taskId", it)
        }
        return FirstPassOutcome(
            text = outcome.text,
            // Belt-and-braces stamp: today all four audio assembly paths
            // stamp backendId themselves and no backend ever supplies its
            // own ProcessingContext, so this is normally a same-value copy;
            // a future arm that forgets the stamp still credits the fast
            // model here. No test pins the four stamps yet (TASK-601
            // residue, with TASK-595's harness).
            processing = (outcome.processing ?: ProcessingContext(decodePath = "whole_file"))
                .copy(backendId = fastId),
            confidence = outcome.confidence,
            detectedLanguage = outcome.detectedLanguage,
            segments = outcome.segments,
            isPartial = outcome.isPartial,
            failedChunkCount = outcome.failedChunkCount,
            refinePin = refinePin,
        )
    }

    /**
     * GH #83: the whole-file arm of the speaker-labeling pass. Runs the
     * diarization engine on the concatenated preprocessed chunks (the cues'
     * own timeline) and names the clusters from the same samples.
     */
    private suspend fun applySpeakerLabels(
        context: Context,
        result: Result<TranscriptionResult>,
        timeline: SpeakerTimeline.Retained,
        listener: TranscriptionListener,
    ): Result<TranscriptionResult> = speakerPass(context, result, listener) { threads ->
        // The preprocessor's own merge keeps this copy's memory-peak
        // contract pinned with its tests (code review F8); the list is
        // dead after the merge, so its destructive clear is fine.
        val samples = audioPreprocessor.mergeAndResample(
            timeline.chunks.toMutableList(), timeline.sampleRate).first
        // TASK-1084: the hint reaches BOTH arms (the whole-file arm rides
        // sherpa's num_clusters; the windowed arm's Kotlin cut takes it in
        // its params), so the chip's promise holds on every diarized row.
        val segments = wholeFileDiarization(context, samples, timeline.sampleRate, threads, runSpeakerCountHint)
        // TASK-1095: the SAME sensitivity preference reaches this arm, but
        // only as far as the summary: sherpa's native clustering exposes no
        // absorb or second-stage knob, and its threshold is the clustering
        // gate the sensitivity design forbids touching, so no step can move
        // a knob here (the windowed arm is where the steps act).
        val sensitivity = SpeakerSensitivity.fromName(preferencesManager.speakerSensitivity.first())
        val statsSummary = wholeFileStatsSummary(segments, runSpeakerCountHint, sensitivity)
        Log.i(TAG, "Speaker labels: whole-file stats $statsSummary")
        // TASK-670 (GH #83): the optional naming pass, AFTER the diarizer's
        // release (review R2: the extractor loads its own titanet; running
        // both native sessions at once doubled the ~40MB footprint at
        // exactly the moment TASK-679's OOM class hits).
        SpeakerPassLabels(
            segments,
            speakerClusterNames(context, segments, samples, timeline.sampleRate, threads),
            statsSummary = statsSummary)
    }

    /**
     * TASK-1060.4: the windowed arm of the speaker-labeling pass, for runs
     * that could not hold their decode, or (TASK-1091) segmented it by VAD
     * ([SpeakerTimeline.Windowed]). It re-decodes the original file once
     * from the start on the pipeline's contiguous 16 kHz timeline (no VAD),
     * so its segments share the cues' timeline, and names clusters by their
     * piece-embedding centroids. The resident backend is released before the
     * first window (TASK-1066): the run never needs it again, and the
     * next request or resumed stint reloads it cold like any idle unload.
     *
     * Resumed sessions keep the measured re-split when their persisted cues
     * carry measured words (TASK-1115): cues rebuilt from the session store
     * (TimedSegmentsConverter.fromJson) carry no tokens, which are transient
     * and never serialized, but the persisted words back the same
     * [SpeakerResplit.Tier.WORD_BOUNDARY] split. Only cues whose words are
     * estimated, count-mismatched against the text, or absent (rows before
     * TASK-928, positional cues) fall to the proportional SILENCE_GAP tier
     * or the honest mixed label.
     */
    private suspend fun applyWindowedSpeakerLabels(
        context: Context,
        taskId: String,
        result: Result<TranscriptionResult>,
        timeline: SpeakerTimeline.Windowed,
        listener: TranscriptionListener,
    ): Result<TranscriptionResult> = speakerPass(context, result, listener,
        // TASK-1058: a degraded windowed row is unlabeled, and the arm's own
        // reason (budget, resumed stint) is the honest class. VAD_SEGMENTED
        // maps to no token (its arm shape is the VAD toggle's choice).
        skipReasonOnDegrade = SpeakerTimeline.skipTokenFor(timeline.reason)) { threads ->
        // TASK-1066: the windowed arm exists BECAUSE of memory pressure (the
        // TASK-597 gate), yet its first windows ran on top of the idle ASR
        // model until the keep-alive timer fired mid-pass (device run 2:
        // peak PSS 1836 MB with both resident vs 277-479 MB after). The
        // transcript is fully delivered by the time this arm is chosen, and
        // the pass is terminal for backend use in the run (the row write and
        // the listener callbacks never re-enter the manager), so the
        // resident engine is dead weight: release it before the diarizer's
        // own native session starts. Recoverability: the backend's unload
        // stops its keep-alive timer itself, and the next request or a
        // resumed stint reloads through ensureBackendLoaded exactly as after
        // an idle unload. When the punctuation/summary swap already put the
        // LLM in the active seat, this releases the LLM instead, which the
        // same terminality covers. Like the backendOverride finally: an
        // unload failure must not degrade the labels.
        runCatching { backendManager.unloadActiveBackend() }
            .onFailure { Log.w(TAG, "Unload before the windowed speaker pass failed; the pass continues", it) }
        Log.i(TAG, "Speaker labels: windowed pass, ${timeline.reason.logText}")
        val status = context.getString(R.string.speaker_labels_status)
        val startMs = System.currentTimeMillis()
        val durationSeconds = timeline.totalSamples?.let { (it / SESSION_SAMPLE_RATE).toInt() } ?: 0
        var lastPercent = -1
        // TASK-1068: the pass IS a pausable span of this session run (13-40
        // minutes of windows on the device, each with a cheap cooperative
        // boundary), so the stint's pause affordance stays armed for its
        // length: the tracker re-arm below is what makes requestSessionPause
        // answer true and what keeps the notification's Pause button and the
        // History row's Pause on this task while the windows run. Sessionless
        // runs never arm (a park needs a session to park; arming would strand
        // the row). The finally applies the stint's residue discipline: a
        // boundary the flag never reached, a pass exit of any kind, and the
        // honored pause all leave the tracker null and the flag consumed, so
        // no later stint of this task id ever parks on a stale tap.
        // RESIDUE (code review 2026-12-07), documented not fixed: the
        // punctuation/summary stretch that runs BETWEEN the stint's end and
        // this re-arm keeps the stint's last notification (with its Pause
        // button) on screen with the tracker null, so a tap there is
        // refused (the same silent-drop shape, minutes wide instead of
        // tens); fixing it needs that pass to repost without the button or
        // gain its own boundary, deliberately out of this change.
        if (runIsSessionRun) setActiveSessionTaskId(taskId)
        val diarization = try {
            windowedDiarization(context, timeline.filePath, timeline.totalSamples, threads, runSpeakerCountHint, { fraction ->
                // The native callback fires per embedded chunk: post only percent changes.
                val percent = (fraction * 100).toInt().coerceIn(0, 99)
                if (percent != lastPercent) {
                    lastPercent = percent
                    listener.onProgress(status, percent, "", durationSeconds, startMs, 0)
                }
            }, { done, total ->
                // TASK-1068: the window boundary is the pass's cooperative
                // pause boundary, checked BEFORE the status update so a
                // pause lands without a ghost repost of the processing
                // notification. TASK-1060.5: the per-window cadence is the
                // bounded one (a window runs minutes, never seconds), so
                // this fires once per window regardless of how many native
                // chunks the segmentation reported inside it. The thrown
                // [SpeakerPassPaused] unwinds through the diarizer's
                // collect (the decoder flow releases itself) and
                // [degradeTo] rethrows it; [processRequestInner] parks.
                if (sessionPauseRequested.remove(taskId)) throw SpeakerPassPaused()
                listener.onStatusUpdate(context.getString(
                    R.string.speaker_labels_window_progress,
                    done.toString(), total?.toString() ?: "?"))
            })
        } finally {
            if (runIsSessionRun) disarmSessionPauseAffordance(taskId)
        }
        with(diarization.stats) {
            Log.i(TAG, "Speaker labels: windowed stats pieces=$piecesIn coarsened=$piecesAfterCoarsen " +
                "rawClusters=$rawClusters absorbed=$absorbedClusters/${absorbedSec.toInt()}s " +
                "dropped=$droppedClusters/${droppedSec.toInt()}s unusableEmbeddings=$unusableEmbeddings " +
                "unlabeledUnsampled=$unlabeledUnsampled/${unlabeledUnsampledSec.toInt()}s " +
                "subsampleRefused=$subsampleRefused " +
                "stage2Merges=$stage2Merges reassigned=$reassignedPieces/${reassignedSec.toInt()}s " +
                "speakers=${diarization.centroids.size}")
            // TASK-1060.8: per-merge detail so a device under-merge (a real
            // voice absorbed into another) is diagnosable from the log alone.
            // The ids are RAW cluster ids (pre-densification), not Speaker N.
            // Capped: logcat truncates a line around 4 KB, so a fragment-heavy
            // file would silently lose the tail merges this exists to show.
            if (stage2Detail.isNotEmpty()) {
                val shown = stage2Detail.take(20)
                val more = stage2Detail.size - shown.size
                Log.i(TAG, "Speaker labels: stage2 merges (raw cluster ids) " +
                    shown.joinToString(", ") +
                    (if (more > 0) " and $more more" else ""))
            }
            // TASK-1058 owns surfacing this skip to the user; until then the
            // log is the only trace that every cue came back unlabeled.
            if (subsampleRefused) {
                Log.w(TAG, "Speaker labels: $piecesAfterCoarsen pieces exceed twice the " +
                    "cap $maxPieces, so nothing was clustered and every cue stays unlabeled")
            }
        }
        SpeakerPassLabels(
            diarization.segments,
            SpeakerNamer.nameCentroids(diarization.segments, diarization.centroids, namingIdentities()),
            diarization.unlabeledSpans,
            statsSummary = speakerPassStatsSummary(diarization),
        )
    }

    /**
     * TASK-1084: the speaker pass's params and stats as one compact string
     * for the row's processing context - the rotation-proof replacement for
     * chasing the logcat (three lost-stats incidents 2026-11-30/12-01; the
     * buffer rotates mid-run on a phone in use). Numbers only, merge
     * profile capped at 20 like the log line.
     */
    private fun speakerPassStatsSummary(diarization: WindowedDiarization): String =
        with(diarization.stats) {
            buildString {
                append("${diarization.paramsSummary ?: "params=?"} | ")
                append("raw=$rawClusters absorbed=$absorbedClusters/${absorbedSec.toInt()}s ")
                append("dropped=$droppedClusters/${droppedSec.toInt()}s unusable=$unusableEmbeddings ")
                append("nullDrops=$nullEmbeddingDrops unsampled=$unlabeledUnsampled | ")
                append("stage2=$stage2Merges reassigned=$reassignedPieces/${reassignedSec.toInt()}s ")
                append("speakers=${diarization.centroids.size}")
            if (stage2Detail.isNotEmpty()) {
                val shown = stage2Detail.take(20)
                append(" merges[${shown.joinToString(",")}")
                if (stage2Detail.size > shown.size) append(";+${stage2Detail.size - shown.size}")
                append("]")
            }
        }
    }

    /**
     * TASK-1091: the whole-file arm's own row summary, closing the gap where
     * only the windowed arm persisted one. sherpa's engine clusters natively
     * and reports no per-cluster accounting (no absorbed/dropped/stage2
     * analogs exist to read), so this carries the params plus what the
     * returned dense segments can say; the arms are told apart by
     * arm=whole against the windowed raw=/stage2= markers (the other
     * keys overlap: both carry hint=, thr= and speakers=).
     */
    private fun wholeFileStatsSummary(
        segments: List<DiarizedSegment>,
        speakerCountHint: Int,
        sensitivity: SpeakerSensitivity,
    ): String =
        buildString {
            append("arm=whole hint=$speakerCountHint thr=${SpeakerDiarizer.AUTO_THRESHOLD} ")
            // TASK-1095 review: the whole-file arm applies no sensitivity
            // knob (sherpa's clustering has no absorb/stage-2 analog), so
            // the stamp marks the STORED preference, not an applied one.
            append("sens=${sensitivity.name.lowercase()}/inert ")
            append("segs=${segments.size} speakers=${segments.distinctBy { it.speaker }.size} ")
            append("labeled=${segments.sumOf { (it.endSec - it.startSec).toDouble() }.toInt()}s")
        }

    /**
     * What a speaker-pass arm hands the shared labeling: the dense segments,
     * the cluster names, and (windowed arm only, TASK-1060.9) the speech the
     * pass left without a speaker.
     */
    private class SpeakerPassLabels(
        val segments: List<DiarizedSegment>,
        val names: Map<Int, String>,
        val unlabeledSpans: List<TimeSpan> = emptyList(),
        /** TASK-1084: the pass's params+stats summary for the row's
         * processing context (rotation-proof; the logcat loses them). */
        val statsSummary: String? = null,
    )

    /**
     * GH #83: what both speaker-pass arms share: the status, the model
     * download, the cue labeling and the failure contract. [diarize]
     * returns the arm's [SpeakerPassLabels]. Additive only: any
     * failure logs and returns the input unchanged.
     */
    private suspend fun speakerPass(
        context: Context,
        result: Result<TranscriptionResult>,
        listener: TranscriptionListener,
        /** TASK-1058: the skip token a degraded row carries (the arm's honest
         *  class); null keeps the row untouched. The default is
         *  SKIP_PASS_FAILED (simplify altitude round: an arm whose timeline
         *  existed but whose pass failed is its own class, and the stamp
         *  lives HERE where degrade happens, not per call site). Arms with
         *  a more specific honest reason pass it explicitly. */
        skipReasonOnDegrade: String? = SpeakerTimeline.SKIP_PASS_FAILED,
        diarize: suspend (threads: Int) -> SpeakerPassLabels,
    ): Result<TranscriptionResult> {
        val transcription = result.getOrNull() ?: return result
        if (transcription.segments.isEmpty()) return result
        // The failure arm recovers OUT HERE (fold, the punctuation pass's
        // shape): a .map recovery inside runCatching would never run, and
        // the failure would surface as INFERENCE_ERROR on a transcript
        // that already succeeded. Cancellation rethrows through degradeTo;
        // everything else degrades to the unlabeled result. The status
        // precedes the first-use download so the row never sits silent
        // behind ~47 MB.
        return runCatching {
            listener.onStatusUpdate(context.getString(R.string.speaker_labels_status))
            ensureDiarizationModels(context).getOrThrow()
            val labels = diarize(preferencesManager.threadCount.first())
            SpeakerLabelTail.withSpeakerLabels(
                transcription, labels.segments, labels.names, labels.unlabeledSpans,
                statsSummary = labels.statsSummary)
        }.fold(
            onSuccess = { Result.success(it) },
            onFailure = { failure ->
                Result.success(degradeTo(
                    transcription.copy(speakerSkipReason = skipReasonOnDegrade),
                    "Speaker labels", failure))
            },
        )
    }

    /**
     * TASK-1060.4 seams: the model download and the native diarization
     * behind each speaker-pass arm (sessions created and released inside).
     * Tests swap in fakes to pin the routing and the shared labeling.
     */
    internal var ensureDiarizationModels: suspend (Context) -> Result<Unit> =
        DiarizationModels::ensureDownloaded

    internal var wholeFileDiarization:
        suspend (Context, FloatArray, Int, Int, Int) -> List<DiarizedSegment> =
        { context, samples, sampleRate, threads, speakerCountHint ->
            val diarizer = SpeakerDiarizer.create(
                segmentationModel = DiarizationModels.segmentationFile(context),
                embeddingModel = DiarizationModels.embeddingFile(context),
                numThreads = threads,
                speakerCountHint = speakerCountHint,
            ).getOrThrow()
            try {
                diarizer.diarize(samples, sampleRate)
            } finally {
                diarizer.release()
            }
        }

    /** The last two parameters receive the pass's overall progress, 0..1, and
     *  the per-window progress (windows done, window total when known). */
    internal var windowedDiarization:
        suspend (Context, String, Long?, Int, Int, (Float) -> Unit, (Int, Int?) -> Unit) -> WindowedDiarization =
        { context, filePath, totalSamples, threads, speakerCountHint, onProgress, onWindowProgress ->
            var windowsDone = 0
            var windows: Int? = null
            fun report(inWindow: Float) {
                windows?.let { onProgress((windowsDone + inWindow) / it) }
            }
            // The pipeline's memory readings, or the STREAMING ceiling logs a
            // misleading fail-open warning on every pass.
            val availableRamBytes = runCatching { MemoryReadings.availableRamBytes(context) }.getOrNull()
            val maxHeapBytes = MemoryReadings.maxHeapBytes()
            // TASK-1060.7: the window buffer and the clustering matrix scale
            // with the same raw budget the retention guard reads.
            // TASK-1095: the sensitivity step layers its knob variants ON
            // TOP of the budget-derived params (BALANCED layers nothing).
            val sensitivity = SpeakerSensitivity.fromName(preferencesManager.speakerSensitivity.first())
            val params = sensitivity.applyTo(WindowedDiarizationParams.forRetentionBudget(
                AudioDurationPolicy.retentionBudgetBytes(availableRamBytes, maxHeapBytes),
                WindowedDiarizer.SAMPLE_RATE,
            ).copy(speakerCountHint = speakerCountHint))
            val paramsSummary = "hint=${params.speakerCountHint} thr=${params.threshold} " +
                "gate=${params.absorbMaxDistance} s2=${params.stage2MaxDistance} " +
                "anti=${params.antiCollapseMaxDistance} sens=${sensitivity.name.lowercase()} " +
                "win=${params.windowSec.toInt()}s maxPieces=${params.maxPieces}"
            Log.d(TAG, "Speaker labels: windowed params $paramsSummary")
            val diarizer = WindowedDiarizer.native(
                segmentationModel = DiarizationModels.segmentationFile(context),
                embeddingModel = DiarizationModels.embeddingFile(context),
                numThreads = threads,
                params = params,
                onSegmentProgress = { done, total -> if (total > 0) report(done.toFloat() / total) },
            )
            windows = totalSamples?.let(diarizer::windowCount)
            val chunks = audioPreprocessor.prepareAudioStream(
                inputPath = filePath,
                enableVad = false,
                availableRamBytes = availableRamBytes,
                maxHeapBytes = maxHeapBytes)
                .filterIsInstance<StreamEvent.Chunk>()
                .map { event ->
                    check(event.chunk.sampleRate == WindowedDiarizer.SAMPLE_RATE) {
                        "windowed diarization needs ${WindowedDiarizer.SAMPLE_RATE} Hz, got ${event.chunk.sampleRate}"
                    }
                    event.chunk.samples
                }
            var windowStartMs = System.currentTimeMillis()
            val pass = diarizer.diarize(chunks, totalSamples) { done, total ->
                val nowMs = System.currentTimeMillis()
                Log.d(TAG, "Speaker labels: window $done/${total ?: "?"} took ${nowMs - windowStartMs}ms")
                windowStartMs = nowMs
                windowsDone = done
                windows = total
                onWindowProgress(done, total)
                report(0f)
            }
            // TASK-1084: carry the params out of the seam for the row's
            // speakerPassStats (the summary needs them; the stats alone
            // lost the hint line once already).
            WindowedDiarization(
                pass.segments, pass.centroids, pass.stats, pass.unlabeledSpans, paramsSummary)
        }

    /**
     * TASK-670 (GH #83): the cluster -> enrolled-name map, or empty. Runs
     * only when the speakerIdEnabled privacy gate is on AND at least one
     * identity is enrolled; anything else (flag off, empty store, extractor
     * load failure) yields empty and the labels stay generic, the honest
     * fallback. Re-extracts each cluster's embedding through the SAME
     * titanet model the diarizer used (the diarizer exposes cluster ids
     * only, not its embeddings).
     */
    private suspend fun speakerClusterNames(
        context: Context,
        segments: List<DiarizedSegment>,
        samples: FloatArray,
        sampleRate: Int,
        numThreads: Int,
    ): Map<Int, String> {
        val identities = namingIdentities()
        if (identities.isEmpty()) return emptyMap()
        // The models are already on disk: the speaker pass downloaded them
        // (or degraded before reaching here).
        if (!DiarizationModels.isDownloaded(context)) return emptyMap()
        return SpeakerEmbeddings.create(
            embeddingModel = DiarizationModels.embeddingFile(context),
            numThreads = numThreads,
        ).mapCatching { embeddings ->
            try {
                SpeakerNamer.nameClusters(
                    segments = segments,
                    samples = samples,
                    sampleRate = sampleRate,
                    identities = identities,
                    embed = embeddings::compute,
                )
            } finally {
                embeddings.release()
            }
        }.fold(
            onSuccess = { it },
            onFailure = { failure ->
                Log.w(TAG, "Speaker naming skipped: ${failure.message}")
                emptyMap()
            },
        )
    }

    /** TASK-670: the enrolled identities, empty unless the speakerIdEnabled privacy gate is on. */
    private suspend fun namingIdentities(): List<SpeakerIdentity> =
        if (preferencesManager.speakerIdEnabled.first()) speakerIdentityStore.list() else emptyList()

    /**
     * TASK-579: the phase-2 success arm of the dual fold. A refinement
     * that completed in a repetition loop (RepetitionLoopDetector) must
     * not replace the good first pass; it delivers through the same
     * F4/F5 funnel with the loop skip token. A clean refinement carries
     * the first pass alongside, as before. Extracted for the fold-arm
     * tests: the full success path needs a real phase-2 load.
     */
    internal fun refinementFoldSuccess(
        fastFirstPass: FirstPassOutcome,
        refined: TranscriptionResult,
    ): Result<TranscriptionResult> {
        // TASK-585: the scan either way; the acceptable-text maxima ride the
        // CLEAN row (a future false-positive report then arrives with the
        // acceptable distribution, not a bare threshold complaint).
        val scan = RepetitionLoopDetector.scan(refined.text)
        val loop = scan.detection
        val refineLoopMetrics = loop?.metrics()
        if (loop != null) {
            return recoverFirstPass(
                fastFirstPass,
                IllegalStateException("refinement repetition loop: ${loop.reason} $refineLoopMetrics"),
                DualRefinementPolicy.SKIP_REFINE_LOOP,
                loopMetrics = refineLoopMetrics,
            )
        }
        // TASK-581 (review F6): a non-blank SHORT collapse over a good first
        // pass used to ship as the final transcript; the first pass is the
        // better answer. The condensing exemption reads the RESULT's
        // finalPassApplied flag (set by applyFinalGenerativePass when the
        // custom prompt produced this text): deriving the fact from
        // ChunkPromptPolicy again here would re-own the routing decision and
        // disarm the guard for every non-condensing custom prompt too.
        if (!refined.finalPassApplied &&
            RepetitionLoopDetector.shortCollapseOverGoodFirstPass(fastFirstPass.text, refined.text)
        ) {
            return recoverFirstPass(
                fastFirstPass,
                IllegalStateException(
                    "refinement short collapse: ${refined.text.length} chars over a " +
                        "${fastFirstPass.text.length}-char first pass"),
                DualRefinementPolicy.SKIP_REFINE_COLLAPSED,
            )
        }
        return Result.success(refined.copy(
            firstPass = fastFirstPass,
            processing = refined.processing?.copy(refinementCleanMaxima = scan.cleanMaxima),
        ))
    }

    /**
     * F4/F5 and the TASK-579 loop arm: phase 2 is dead, or completed with
     * unusable (looping) output, while the first pass completed. Build the
     * first-pass result that flows the normal funnel (punctuation, summary,
     * one notification); Cancellation keeps its contract.
     */
    private fun recoverFirstPass(
        firstPass: FirstPassOutcome,
        failure: Throwable,
        skipToken: String,
        loopMetrics: String? = null,
    ): Result<TranscriptionResult> {
        if (failure is kotlinx.coroutines.CancellationException) {
            throw failure
        }
        Log.w(TAG, "Refinement failed; delivering first pass (${failure.message})")
        return Result.success(
            TranscriptionResult(
                text = firstPass.text,
                processing = firstPass.processing,
                confidence = firstPass.confidence,
                detectedLanguage = firstPass.detectedLanguage,
                segments = firstPass.segments,
                // A partially-decoded first pass is delivered as partial:
                // the notification title and logSuccess must not claim a
                // complete transcript (guard-review finding).
                isPartial = firstPass.isPartial,
                failedChunkCount = firstPass.failedChunkCount,
                firstPass = firstPass.copy(
                    skipOutcome = if (loopMetrics == null)
                        DualRefinementPolicy.SkipOutcome.plain(skipToken)
                    else
                        DualRefinementPolicy.SkipOutcome.loopOutcome(skipToken, loopMetrics),
                ),
            )
        )
    }

    /** The fast first-pass backend id (TASK-932: the streaming entry when
     *  installed, else the smallest installed catalog entry besides
     *  [excludeBackendId]), or null when no candidate resolves. TASK-603 F3:
     *  delegates to the shared owner (Settings derives the toggle's
     *  availability from the same probe). */
    private suspend fun installedFastBackendId(
        context: Context,
        excludeBackendId: String?,
        /** TASK-1409 B1 (A3 item 6.1 closed): the per-run language override
         *  joins the eligibility vocabulary (it decides the tinyasr arm):
         *  a forced single-run language must not be ignored by the smallest
         *  arm. Null (Settings preview, no override) keeps the preference. */
        languageOverride: String? = null,
    ): String? =
        SherpaModelManager.installedFastEntryId(
            context, excludeBackendId, preferencesManager, languageOverride)

    /** GH #43: nests the first pass's context and the skip verdict on the
     *  delivered row's (phase 2) context; a no-op for single-model runs. */
    private fun ProcessingContext?.withRefinement(
        refinedFrom: ProcessingContext?,
        skipOutcome: DualRefinementPolicy.SkipOutcome?,
    ): ProcessingContext? {
        if (this == null && refinedFrom == null && skipOutcome == null) return this
        return (this ?: ProcessingContext(decodePath = "unknown")).copy(
            refinementPhase = refinedFrom,
            refinementSkipReason = skipOutcome?.token,
            // TASK-584: loop-exclusivity is structural AT THE TYPE
            // ([DualRefinementPolicy.loopOutcome] is the only way metrics
            // enter a SkipOutcome); the two-token whitelist is gone.
            refinementLoopMetrics = skipOutcome?.loopMetrics,
        )
    }

    private fun availableMemoryBytes(context: Context): Long =
        MemoryReadings.availableRamBytes(context) ?: 0L

    private fun formatMb(bytes: Long): String = "${bytes / MB}MB"

    /** On-disk footprint of a model path: a single file (Gemma .litertlm) or a directory tree. */
    private fun modelSizeBytes(path: File): Long =
        if (path.isFile) path.length()
        else path.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    /**
     * Shared pre-flight + preference resolution + backend activation body.
     *
     * Validates the model directory, runs the OOM memory pre-flight gated by
     * the opt-in [memoryProtection] preference, resolves thread count and
     * inference provider, then calls
     * [backendManager.setActiveBackend] with the [configBlock] lambda.
     *
     * Shared by [configureSherpaBackend] (static sherpa-onnx backends) and
     * [loadExternalBackend] (imported external models).
     */
    private suspend fun configureBackend(
        backendId: String,
        label: String,
        modelDir: File,
        context: Context,
        configBlock: (threadCount: Int, provider: String) -> BackendConfig,
    ): Result<Unit> {
        if (!modelDir.exists() || !modelDir.isDirectory) {
            return Result.failure(IllegalStateException("$label model directory not found: ${modelDir.absolutePath}"))
        }

        // Pre-flight memory check: refuse to load if free memory is below the model size + headroom.
        // TASK-631: runs ONLY when the opt-in memoryProtection preference is on; off (the default)
        // the app always attempts the load and never refuses on its own (two healthy-device
        // misfires). availMem is a coarse predictor (lmkd uses PSI + oom_score_adj, not a literal
        // MemAvailable comparison); the headroom absorbs inference overhead and reclaimable-cache
        // noise.
        // TASK-575: A0 sampled unconditionally (the measurement is wanted even
        // when protection is off); provider/threads are
        // part of the measurement key (same model under NNAPI vs CPU is a
        // different footprint).
        val resolvedProviderPref = InferenceProvider.resolve(preferencesManager.inferenceProvider.first())
        val threadCountPref = preferencesManager.threadCount.first()
        val availBeforeLoad = availableMemoryBytes(context)
        val memoryProtectionOn = preferencesManager.memoryProtection.first()
        if (memoryProtectionOn) {
            val availBytes = availBeforeLoad
            // Fail open if we could not read available memory (e.g. no ActivityManager service in
            // a test/local context): blocking on an unknown value would regress those contexts and
            // offer no real protection. Only compute the model size and compare when we have a
            // concrete measurement. This also avoids touching the filesystem (walkTopDown) when the
            // measurement is unavailable.
            if (availBytes > 0) {
                // TASK-575 / GH #106: a measured record (from a previous
                // successful load on this device) replaces the disk-size
                // estimate: the #63 over-refusal was exactly this estimate
                // overshooting by ~1GB. The size walk runs only when the
                // estimate branch needs it.
                val measuredKey = memoryKey(backendId, modelDir, resolvedProviderPref, threadCountPref)
                val measured = preferencesManager.measuredModelMemory.first()[measuredKey]
                val requiredBytes = if (measured != null) {
                    val r = MeasuredModelMemory.requiredBytes(measured, MEMORY_HEADROOM_BYTES)
                    Log.i(TAG, "Pre-flight uses the measured footprint for $label: required=${r / MB}MB (loadDelta=${measured.maxLoadDeltaBytes / MB}MB over ${measured.runs} run(s))")
                    r
                } else {
                    modelSizeBytes(modelDir) + MEMORY_HEADROOM_BYTES
                }
                if (shouldRefuseForMemory(memoryProtectionOn, availBytes, requiredBytes)) {
                    Log.w(TAG, "Blocking $label load: avail=${availBytes / MB}MB < required=${requiredBytes / MB}MB (basis=${if (measured != null) "measured" else "size+headroom"}, headroom=${MEMORY_HEADROOM_BYTES / MB}MB)")
                    return Result.failure(TranscriptionException.InsufficientMemory(
                        context.getString(R.string.model_load_low_memory, formatMb(availBytes), formatMb(requiredBytes)),
                        // TASK-1364: name the refusing gate and the compared
                        // figure so the telemetry breadcrumb can say both.
                        refusalGate = MemoryRefusalGate.LOAD_PREFLIGHT,
                        requiredBytes = requiredBytes,
                    ))
                }
            }
        } else {
            // TASK-631 part 2: the default path never blocks, but a tight
            // margin warns once per model identity.
            maybeWarnTightMargin(context, label, backendId, modelDir, resolvedProviderPref, threadCountPref, availBeforeLoad)
        }
        Log.i(TAG, "Auto-loading $label model from: ${modelDir.absolutePath}")
        Log.i(TAG, "Inference provider: resolved=$resolvedProviderPref")
        // TASK-640: arm the crash marker around backendManager.setActiveBackend,
        // whose window includes both the PREVIOUS backend's native unload and the
        // new model's native init (an unload crash would over-quarantine the new
        // id: accepted, splitting unload from init is a manager-level change).
        // External ids only: that is the class CrashQuarantineCheck acts on.
        // The clear is NonCancellable: a task-swipe cancellation must still clear
        // the marker, or the next cold start would falsely quarantine a healthy
        // model. Scope: sherpa loads only; the LLM and benchmark loads are
        // unarmed by design (their quarantine is not specified).
        val armed = backendId.startsWith(ExternalModelRecord.BACKEND_ID_PREFIX)
        if (armed) preferencesManager.savePendingBackendLoad(backendId)
        val loadResult = try {
            backendManager.setActiveBackend(
                backendId = backendId,
                context = context,
                config = configBlock(threadCountPref, resolvedProviderPref),
            )
        } finally {
            if (armed) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                preferencesManager.savePendingBackendLoad(null)
            }
        }
        // TASK-575: record the measured footprint of a successful load so the
        // next pre-flight uses it instead of the disk-size estimate. Failures
        // here never fail the load itself. The merge runs inside the storage
        // transaction (concurrent loads must not lose the max) and warm
        // no-op loads (delta ~0, e.g. after a benchmark warmed the backend
        // singleton) never create or strengthen a record (review F1/F5).
        if (loadResult.isSuccess && availBeforeLoad > 0) {
            runCatching {
                val availAfter = availableMemoryBytes(context)
                if (availAfter > 0) {
                    preferencesManager.mergeMeasuredModelMemorySample(
                        key = memoryKey(backendId, modelDir, resolvedProviderPref, threadCountPref),
                        loadDeltaBytes = availBeforeLoad - availAfter,
                        modelSizeBytes = modelSizeBytes(modelDir),
                    )
                    pruneMeasuredMemoryRecords()
                    Log.i(TAG, "Measured $label footprint: loadDelta=${(availBeforeLoad - availAfter) / MB}MB")
                }
            }
        }
        return loadResult
    }

    /**
     * TASK-575 (review F3): drops records whose model dir is gone (versioned
     * catalog dirs are deleted on update; the record must not outlive them).
     */
    private suspend fun pruneMeasuredMemoryRecords() {
        val records = preferencesManager.measuredModelMemory.first()
        val valid = records.keys.filterTo(mutableSetOf()) { key ->
            MeasuredModelMemory.pathOfKey(key)?.let { File(it).exists() } == true
        }
        if (valid.size != records.size) {
            preferencesManager.pruneMeasuredModelMemory(valid)
        }
    }

    /**
     * TASK-575: the per-model key for the measured-footprint records. The
     * provider and thread count are part of the identity: the same model
     * under a different provider (NNAPI driver buffers vs CPU arena, issue
     * #26) has a different footprint (review F2).
     */

    /**
     * TASK-575: the per-model key for the measured-footprint records. The
     * provider and thread count are part of the identity: the same model
     * under a different provider (NNAPI driver buffers vs CPU arena, issue
     * #26) has a different footprint (review F2).
     */
    private fun memoryKey(backendId: String, modelDir: File, provider: String, threadCount: Int): String =
        backendId + '@' + provider + '@' + threadCount + '@' + modelDir.absolutePath

    /**
     * TASK-631 part 2: the default path's dismissable tight-margin warning.
     * Never blocks; posts ONCE per model identity per process (swiping the
     * notification away does not re-arm: the dedup key is the identity, not
     * the notification's lifetime). The measured footprint is preferred,
     * mirroring the opt-in branch; the size walk is a few stat() calls.
     */
    @androidx.annotation.VisibleForTesting
    internal suspend fun maybeWarnTightMargin(
        context: Context,
        label: String,
        backendId: String,
        modelDir: File,
        provider: String,
        threads: Int,
        availBytes: Long,
    ) {
        if (availBytes <= 0) return
        val key = memoryKey(backendId, modelDir, provider, threads)
        // Dedup first: a repeat load of the same identity skips both the
        // preference read and the size work entirely.
        if (key in warnedMarginKeys) return
        // Measured-basis ONLY (review finding): the disk-size estimate is the
        // figure this file documents as overshooting ~1GB (GH #63/#106); the
        // first load of an identity has no record yet and must not cry wolf
        // on healthy devices. After one successful load the record exists and
        // the warning speaks from measured data.
        val measured = preferencesManager.measuredModelMemory.first()[key] ?: return
        val requiredBytes = MeasuredModelMemory.requiredBytes(measured, MEMORY_HEADROOM_BYTES)
        if (availBytes < requiredBytes && warnedMarginKeys.add(key)) {
            Log.w(TAG, "Tight memory margin for $label (avail=${availBytes / MB}MB < required=${requiredBytes / MB}MB); posting the dismissable warning")
            runCatching {
                val nm = context.getSystemService(NotificationManager::class.java)
                nm.notify(
                    MEMORY_MARGIN_WARNING_ID,
                    // TASK-975: the warning names the memory-protection row;
                    // the settings-row deep link lands there. The factory is
                    // built inline twice (the notify argument list admits no
                    // local val); the constructor's channel-create is idempotent.
                    ResultNotificationFactory(context).alertNotification(
                        title = context.getString(R.string.memory_margin_warning_title),
                        text = context.getString(R.string.memory_margin_warning_body, label),
                        contentIntent = ResultNotificationFactory(context)
                            .settingsRowPendingIntent(AppNavigation.ROW_KEY_MEMORY_PROTECTION),
                    ))
            }.onFailure { Log.w(TAG, "Could not post the memory-margin warning", it) }
        }
    }

    /** TASK-631 part 2: one warning per model identity per process. */
    private val warnedMarginKeys: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * Sherpa-onnx backend loader: validates the model dir, delegates to the shared
     * [configureBackend] for memory pre-flight and preference resolution, and builds
     * a [BackendConfig.SherpaOnnxConfig].
     */
    private suspend fun configureSherpaBackend(
        backendId: String,
        modelPath: String,
        label: String,
        language: String = "",
        context: Context,
        modelType: String = "nemo_transducer"
    ): Result<Unit> {
        return configureBackend(
            backendId = backendId,
            label = label,
            modelDir = File(modelPath),
            context = context,
        ) { threadCount, provider ->
            BackendConfig.SherpaOnnxConfig(
                modelDir = modelPath,
                modelType = modelType,
                numThreads = threadCount,
                language = language,
                provider = provider,
            )
        }
    }

    /**
     * Loads an external (user-imported) model by resolving the record from the store.
     * The [backendId] must carry [ExternalModelRecord.BACKEND_ID_PREFIX] with the record UUID after it.
     */
    /** TASK-462: the request's language preference (sentinels pass through). */
    private suspend fun loadExternalBackend(
        context: Context,
        backendId: String,
        languageOverride: String? = null,
    ): Result<Unit> {
        val record = externalModelStore.byId(backendId.removePrefix(ExternalModelRecord.BACKEND_ID_PREFIX))
            ?: run {
                Log.w(TAG, "no external model record for $backendId")
                return Result.failure(TranscriptionException.ExternalModelUnavailable(backendId))
            }
        // TASK-462: the language preference rides the config the same way
        // it does for built-ins: a concrete pin overrides the record's own
        // option/default in the language-capable families, the sentinels and
        // "" mean detection (the family defaults apply unchanged).
        val resolvedLanguage = TranscriptionLanguagePolicy.externalOverride(
            record,
            preference = languageOverride ?: preferencesManager.transcriptionLanguage.first(),
            // Review: the SAME phone-language read the residency check uses,
            // so a PREF_PHONE pin resolves identically at load and at the
            // warmth check (a "" here vs "it" there reloaded every request).
            phoneLanguage = com.antivocale.app.util.LocaleManager.phoneLanguage(context),
        )
        return configureBackend(
            backendId = record.backendId,
            label = record.displayName,
            modelDir = File(record.dir),
            context = context,
        ) { threadCount, provider ->
            BackendConfig.ExternalConfig(
                record = record,
                numThreads = threadCount,
                provider = provider,
                languageOverride = resolvedLanguage,
            )
        }
    }

    // ---- Text Processing ----

    private suspend fun processTextRequest(prompt: String): Result<TranscriptionResult> {
        if (prompt.isEmpty()) {
            return Result.failure(IllegalArgumentException("Empty prompt provided"))
        }
        val backend = backendManager.getActiveBackend()
            ?: return Result.failure(IllegalStateException("No active backend"))
        if (!backend.supportsText) {
            return Result.failure(IllegalStateException(
                "Current backend (${backend.displayName}) does not support text generation. Switch to LLM backend in Settings."
            ))
        }
        return backend.generateText(prompt).map { text -> TranscriptionResult(text = text) }
    }

    // ---- Audio Processing ----

    private suspend fun resolvePrompt(prompt: String): String {
        val savedDefaultPrompt = preferencesManager.defaultPrompt.first()
        return prompt.ifEmpty {
            savedDefaultPrompt.ifEmpty { ChunkPromptPolicy.DEFAULT_AUDIO_PROMPT }
        }
    }

    /**
     * TASK-1111: the session-sticky chunk cap (the ratchet). A resumed
     * stint serves min(frozen, freshlyDerived) and persists the min back,
     * so the frozen value is always the smallest cap this session has ever
     * served and a resume continues the baseline's chunk grid whenever
     * memory allows; a fresh derivation SMALLER than frozen wins, because
     * memory safety keeps authority over grid consistency (an OOM kills
     * the stint and possibly the process, a cap divergence costs only the
     * lab property). Never widened mid-session.
     */
    private suspend fun ratchetSessionChunkCap(
        fresh: Int?,
        session: TranscriptionSessionEntity?,
    ): Int? {
        var capped = fresh
        session?.chunkCapSeconds?.let { frozen ->
            if (capped != null && frozen < capped) {
                Log.i(TAG, "Session chunk-cap ratchet: ${capped}s -> ${frozen}s (frozen)")
                capped = frozen
            }
            runCatching { sessionDao.updateChunkCapSeconds(session.taskId, capped!!) }
                .onFailure { Log.w(TAG, "Session chunk-cap ratchet persist failed", it) }
        }
        return capped
    }

    private suspend fun processAudioRequest(
        taskId: String,
        filePath: String?,
        prompt: String = "",
        queuePosition: Int,
        queueTotal: Int,
        context: Context,
        cacheDir: File,
        listener: TranscriptionListener,
        coroutineScope: CoroutineScope,
        /** GH #43: phase 2 of a two-pass run passes false so the accurate
         *  pass's growing partials never overwrite the complete first-pass
         *  text already on the row (design D6: the text never regresses). */
        emitInterim: Boolean = true,
        /** TASK-1108: the mid-stint NotInitialized self-heal seam, handed
         *  to the pipeline. Null in the legacy tests (the behavior then
         *  matches the pre-fix failure accounting exactly). */
        reEnsureBackend: (suspend () -> Result<Unit>)? = null,
        /** GH #83: when non-null, invoked once with the speaker-labeling
         *  pass's [SpeakerTimeline]. The streaming pipeline (fresh or
         *  resumed) and both whole-file arms invoke it: retained chunks
         *  within the memory budget, the TASK-1060.4 windowed arm beyond it,
         *  on a resumed session, or (TASK-1091) when VAD segmented the
         *  decode, whose gap-stripped cues rule the retained arm out. Only
         *  the TASK-681 offload arm never invokes it (nothing decodes on the
         *  phone) and the pass is skipped for it. */
        collectSamples: ((SpeakerTimeline) -> Unit)? = null,
        /** TASK-681: request-scoped language override, forwarded to the
         *  LAN-offload arm (its language is a request field, not engine
         *  config; local backends keep resolving it at load time). */
        languageOverride: String? = null,
        /** TASK-1037: a resumed stint's frozen session row (null = fresh
         *  run). Forces the pipelined path regardless of the current VAD
         *  toggle (the checkpointed chunks live on the pipeline's output-
         *  sample timeline; a VAD whole-file stint cannot resume an offset)
         *  and reaches the pipeline's prefill and checkpoint sink. */
        resumeSession: TranscriptionSessionEntity? = null,
        /** TASK-1037: the dispatch-time contiguous-prefix rows for
         *  [resumeSession] (the ONE chunk-store read of a resume request;
         *  the simplify round removed the pipeline's second read). */
        resumePrefixRows: List<SessionChunkEntity> = emptyList(),
        /** TASK-1077: the already-decoded rows PAST the contiguous prefix
         *  (the same ONE read), so a resumed stint banks their text instead
         *  of re-decoding the tail behind a failed (rowless) chunk. */
        resumeBankRows: List<SessionChunkEntity> = emptyList(),
        /** TASK-1037: the frozen identity for a fresh run's would-be
         *  session; non-null only when the request is session-eligible
         *  (long audio, in-app origin). Consumed at the pipeline's header
         *  event, where the decoded duration decides whether a session
         *  engages at all. */
        sessionRun: SessionRunContext? = null,
        /** TASK-1128: the would-be session for a fresh run whose READABLE
         *  duration claim sat under the engage floor (the GH #91 lying-tag
         *  class); the pipeline engages it on the decoded seconds crossing
         *  [AudioDurationPolicy.SESSION_MIN_SECONDS] mid-stream. */
        measuredSessionRun: SessionRunContext? = null,
        /** TASK-1037 (efficiency round): the session-eligibility probe's
         *  duration value when it ran, reused by the TASK-450 gate below so
         *  a session-candidate request pays one metadata open, not two. */
        probedDurationSeconds: Double? = null,
    ): Result<TranscriptionResult> {
        if (filePath.isNullOrEmpty()) {
            return Result.failure(IllegalArgumentException("No file path provided"))
        }

        // TASK-600 F11: ONE collector seam. Both decode arms record their
        // sample timeline here; the collector fires exactly once, at this
        // function's tail, instead of being re-plumbed per arm (the fixed
        // wiring bug was the recurrence proof).
        var sampleTimeline: SpeakerTimeline? = null

        fun fireCollector() {
            sampleTimeline?.let { collectSamples?.invoke(it) }
        }


        val backend = backendManager.getActiveBackend()
            ?: return Result.failure(IllegalStateException("No active backend"))

        if (!backend.isAudioSupported()) {
            return Result.failure(IllegalStateException(
                "${backend.displayName} does not support audio transcription"
            ))
        }

        // TASK-681: the whole-file offload arm. Everything below this point
        // exists to feed a phone-side decoder (decode, VAD, chunk seams); a
        // whole-container backend uploads the ORIGINAL file and the server
        // chunks internally, so no PCM is ever materialized on the phone.
        // That is also what lets this arm serve the multi-hour files the
        // whole-file path must refuse for RAM. The capability flag (not a
        // backend id) gates it, so a second whole-file backend reuses the
        // arm unchanged.
        if (backend.transcribesWholeContainer) {
            return processRemoteAudioRequest(
                taskId = taskId,
                filePath = filePath,
                backend = backend,
                languageOverride = languageOverride,
                context = context,
                listener = listener,
            )
        }

        // Read settings. TASK-370 forced VAD-aligned segmentation for the llm
        // backend (mid-word cuts garble Gemma chunks); TASK-408 moved the flag
        // onto the backend interface and canary sets it too (mid-speech cuts
        // make half its chunks decode empty, measured on desktop).
        // TASK-545: the raw toggle for the run's processing context (the
        // effective decision is decodePath; see ProcessingContext).
        val vadRequested = preferencesManager.vadEnabled.first()
        val vadEnabled = vadRequested || backend.requiresVadAlignedChunking
        val threadCount = preferencesManager.threadCount.first()
        val providerPref = preferencesManager.inferenceProvider.first()
        val resolvedProvider = InferenceProvider.resolve(providerPref)
        val progressiveEnabled = preferencesManager.progressiveTranscription.first()
        // TASK-186: early preview rides the pipelined path only, and only
        // when this run shows interims at all; one conjunction decided here,
        // the collector re-checks just the chunk-0 geometry.
        val earlyPreviewActive =
            preferencesManager.earlyPreviewEnabled.first() && emitInterim && progressiveEnabled

        // Resolve prompt: request → settings → fallback. TASK-370: multi-chunk
        // routing lives in ChunkPromptPolicy (plain instruction per chunk,
        // custom prompt once at the end).
        val resolvedPrompt = resolvePrompt(prompt)
        val promptPlan = ChunkPromptPolicy.plan(backend.id, resolvedPrompt)

        // Use streaming pipeline for multi-chunk non-VAD scenarios
        // TASK-406: the catalog cap is tightened to what free RAM can hold (attention
        // peak grows with the square of chunk length; both chunk paths below resolve
        // their sizes from this value).
        var maxChunkDuration = backend.maxChunkDurationSeconds?.let { cap ->
            // TASK-1339 (coordinator directive 2026-12-29, PUNTO 2): the
            // omni_runner lane is EXEMPT from the tightening. The policy's
            // premise prices the IN-PROCESS ONNX attention graph
            // (K_MIB_PER_S2 * T^2 materialized by this app's interpreter);
            // this lane decodes in a SUBPROCESS, so the quadratic term
            // prices memory this process never allocates, and on a
            // CONSTRAINED device the generic floor min(30, cap)
            // (TranscriptionMemoryPolicy.kt:125/:127) would hand the lane
            // 30-second chunks, one subprocess spawn and bundle load per
            // piece. The app-side per-chunk cost here is the PCM chunk in
            // the streaming heap (~37MB at 600s), not an attention graph;
            // the subprocess's own memory pressure surfaces as a chunk
            // failure (the runner's non-zero exit), which the pipeline's
            // partial handling already absorbs. The canServeMinimumChunk
            // refusal below is exempt with it: its bar prices the same
            // interpreter this lane does not run (the refusal stays live on
            // every in-process lane).
            if (runnerLaneExemptFromMemoryTightening(backend)) return@let cap
            // avail first: the model-size walk is skipped when memory is unreadable,
            // preserving the TASK-314 rule that the filesystem is not touched when
            // the measurement is unavailable.
            // TASK-909 (GH #118): the free-RAM read and the device-tier
            // derivation share ONE getMemoryInfo (availMem and totalMem
            // come from the same struct); the tier is STANDARD whenever
            // any input is unreadable (it scales a band, never refuses).
            val memorySnapshot = MemoryReadings.availableAndTotalRamBytes(context)
            val availBytes = memorySnapshot?.first ?: availableMemoryBytes(context)
            val deviceTier = DeviceTier.of(
                memorySnapshot?.second,
                MemoryReadings.coreCount(),
                MemoryReadings.mediaPerformanceClass())
            val modelSize = if (availBytes <= 0) 0L
                else modelPathForBackend(backend.id).takeIf { it.isNotBlank() }
                    ?.let { modelSizeBytes(File(it)) } ?: 0L
            // TASK-475: per-family overhead. The modelType signals the
            // architecture: whisper's cross-attention needs ~2320 MiB vs a
            // transducer's ~900 (both calibrated on device). Unknown types
            // keep the conservative transducer value.
            // Resolve from the BACKEND (not BundledCatalog: external imports
            // carry external: ids absent from the built-in catalog). Built-in
            // whisper backends are the known id; externals expose their family
            // through the ExternalSherpaBackend's configured family.
            val memoryFamily = when {
                backend.id == "whisper" -> TranscriptionMemoryPolicy.Family.WHISPER
                // MOONSHINE rides the whisper curve too (GH #89): an
                // encoder/decoder attention model with whisper-shaped memory
                // behavior, and the flat transducer baseline under-refused
                // exactly the light models the family exists for (a 953MB
                // moonshine passed a bar the whisper curve refuses). The
                // curve PRICES the 30s whisper window and moonshine chunks
                // at 30s too since sherpa 2.0.0 (TASK-621: the cap's reason
                // was sherpa's mask bug, fixed in our pin): no moonshine RAM
                // measurement exists, and the 600MB overhead floor dominates
                // the term anyway.
                backend is ExternalSherpaBackend && (
                    backend.memoryFamily == com.antivocale.app.data.ModelFamily.WHISPER ||
                        backend.memoryFamily == com.antivocale.app.data.ModelFamily.MOONSHINE) ->
                    TranscriptionMemoryPolicy.Family.WHISPER
                else -> TranscriptionMemoryPolicy.Family.TRANSDUCER
            }

            // TASK-472a: refuse instead of floor-clamping. When free RAM cannot
            // hold even the minimum-chunk baseline, the old path proceeded at
            // the floor and the process walked into an LMK/OEM kill with no
            // trace anywhere (the 4GB crash report, TASK-468). A clear error
            // beats a silent death; TASK-631 makes the refusal opt-in
            // (memoryProtection, mirroring the load pre-flight) so by default
            // the app attempts the transcription anyway. Returned (not thrown)
            // so the refusal rides the same failure path as every other
            // transcription refusal.
            // avail is read POST-load (the model is resident), so the
            // required figure is the decode-side bar only; the displayed
            // number is exactly the compared number.
            if (preferencesManager.memoryProtection.first() &&
                TranscriptionMemoryPolicy.canServeMinimumChunk(
                    availBytes, modelSize, memoryFamily, deviceTier) == false
            ) {
                // minimumDecodeBaselineBytes already carries the headroom:
                // this IS the compared bar, byte for byte.
                val requiredBytes = TranscriptionMemoryPolicy.minimumDecodeBaselineBytes(
                    memoryFamily, modelSize, deviceTier)
                Log.w(
                    TAG,
                    "Refusing ${backend.id}: post-load avail=${availBytes / MB}MB cannot hold " +
                        "the minimum-chunk decode baseline (required=${requiredBytes / MB}MB)",
                )
                return Result.failure(TranscriptionException.InsufficientMemory(
                    context.getString(
                        R.string.transcribe_low_memory, formatMb(availBytes), formatMb(requiredBytes)),
                    // TASK-1364: the decode-side bar refused; requiredBytes is
                    // exactly the compared bar (it already carries headroom).
                    refusalGate = MemoryRefusalGate.DECODE_BAR,
                    requiredBytes = requiredBytes,
                ))
            }
            val effective = TranscriptionMemoryPolicy.effectiveChunkSeconds(
                availBytes, modelSize, cap, memoryFamily, deviceTier)
            if (effective != cap) {
                Log.i(TAG, "Chunk cap tightened ${cap}s -> ${effective}s for ${backend.id} (RAM-derived)")
            }
            effective
        }
        // TASK-1111: the session-sticky chunk cap (the ratchet). A resumed
        // stint serves min(frozen, fresh) and persists the min back, so the
        // frozen value is always the smallest cap this session has ever
        // served and a resume continues the baseline's chunk grid whenever
        // memory allows; a fresh derivation SMALLER than frozen wins,
        // because memory safety keeps authority over grid consistency (an
        // OOM kills the stint, a cap divergence costs only the lab
        // property). Never widened mid-session.
        // TASK-1111: the ratchet's persist must survive the stint's
        // checkpoint upserts: the session entity handed downstream carries
        // the ratcheted cap, or every checkpoint would re-write the stale
        // frozen value over the persisted min.
        maxChunkDuration = ratchetSessionChunkCap(maxChunkDuration, resumeSession)
        val ratchetedSession = resumeSession?.let { session ->
            maxChunkDuration?.let { cap -> session.copy(chunkCapSeconds = cap) } ?: session
        } ?: resumeSession

        // streamingChunkSeconds is the single source of the usePipeline rule:
        // the chunk cap when this request streams, null when it decodes whole-file.
        // TASK-450: when the VAD preference routes a file the whole-file path
        // would refuse for this device's memory ceiling, and the backend can
        // stream, run this request on the streaming path instead of failing:
        // the user keeps the transcription and loses only silence stripping
        // on this file (the result notification says so). The two capability
        // guards sit BEFORE the duration probe so VAD-off and forced-VAD
        // requests (Gemma, Canary) never pay the metadata open.
        val canStreamWithoutVad = !backend.requiresVadAlignedChunking && maxChunkDuration != null
        // TASK-1037/1091: the metadata duration, opened at most once per
        // run. Laziness matters: the gate's && short-circuits, so VAD-off
        // and forced-VAD requests never pay the open, and the VAD synthesis
        // below reuses the SAME memo instead of a second one (one open per
        // labeled VAD run, total).
        var metadataDurationSeconds: Double? = null
        fun resolvedDurationSeconds(): Double =
            probedDurationSeconds ?: metadataDurationSeconds
                ?: audioPreprocessor.getAudioDuration(filePath)
                    .also { metadataDurationSeconds = it }
        val fellBackFromVad = vadEnabled && canStreamWithoutVad &&
            AudioDurationPolicy.shouldFallBackToStreaming(
                // TASK-1037: reuse the session probe's open when it ran.
                resolvedDurationSeconds(),
                AudioDurationPolicy.ceilingSeconds(
                    AudioDurationPolicy.DecodePath.WHOLE_FILE_PCM,
                    MemoryReadings.availableRamBytes(context),
                    MemoryReadings.maxHeapBytes()),
            )
        if (fellBackFromVad) {
            Log.i(TAG, "TASK-450: file exceeds this device's VAD-path ceiling; streaming without silence stripping (backend=${backend.id})")
        }
        val effectiveVad = vadEnabled && !fellBackFromVad
        // TASK-1037: a resumed stint ALWAYS rides the pipeline, whatever the
        // VAD toggle says today: the session's checkpointed chunks live on
        // the pipeline's contiguous output-sample timeline, which a VAD
        // whole-file stint cannot resume. A toggle flipped on between stints
        // is reported honestly through streamedWithoutVad (this run really
        // is streaming without silence stripping) instead of silently
        // re-decoding the file on a path the session store cannot resume.
        val resumeForcedStreaming = resumeSession != null && effectiveVad
        val pipelineVad = if (resumeSession != null) false else effectiveVad
        val pipelineChunkSeconds = AudioDurationPolicy.streamingChunkSeconds(pipelineVad, maxChunkDuration)
        val streamedWithoutVadForRun = fellBackFromVad || resumeForcedStreaming

        val totalStartMs = System.currentTimeMillis()

        if (pipelineChunkSeconds != null) {
            val pipelined = processPipelinedAudio(
                taskId = taskId,
                filePath = filePath,
                backend = backend,
                maxChunkDurationSeconds = pipelineChunkSeconds,
                streamedWithoutVad = streamedWithoutVadForRun,
                reEnsureBackend = reEnsureBackend,
                context = context,
                coroutineScope = coroutineScope,
                listener = listener,
                threadCount = threadCount,
                resolvedProvider = resolvedProvider,
                prompt = promptPlan.perChunk,
                progressiveEnabled = progressiveEnabled,
                earlyPreviewActive = earlyPreviewActive,
                emitInterim = emitInterim,
                // TASK-1037: the session identity (a frozen resume row, or
                // the would-be session for an eligible fresh run). Null on
                // every non-session run: the sink no-ops and the engage
                // never fires.
                resumeSession = ratchetedSession,
                resumePrefixRows = resumePrefixRows,
                resumeBankRows = resumeBankRows,
                sessionRun = sessionRun,
                measuredSessionRun = measuredSessionRun,
                // GH #83: the pipeline is the DEFAULT contiguous path
                // (Parakeet); without this the collector only reached
                // the whole-file branch and every default run skipped
                // labels (caught on the first real device trial).
                // TASK-600 F11: the arm only RECORDS the timeline; the
                // collector fires once at this function's tail.
                collectSamples = collectSamples?.let { { timeline -> sampleTimeline = timeline } }
            )
            fireCollector()
            return applyFinalGenerativePass(backend, promptPlan.finalPass, pipelined)
        }

        val preprocessStartMs = System.currentTimeMillis()
        // TASK-512: request-time RAM, shared by the prepare call and the
        // processing contexts written below.
        val availableRamBytes = runCatching {
            MemoryReadings.availableRamBytes(context)
        }.getOrNull()
        val preprocessingResult = try {
            audioPreprocessor.prepareAudioForMediaPipe(
                inputPath = filePath,
                cacheDir = cacheDir,
                // Tightened cap here too: the VAD merge limit derives from it
                // (GH #50 "derived from the same limit"), and external models
                // with large catalog caps need the RAM protection in VAD mode
                // as much as the pipeline path does.
                maxChunkDurationSeconds = maxChunkDuration,
                context = context,
                enableVad = effectiveVad,
                vadNumThreads = threadCount,
                vadProvider = resolvedProvider,
                availableRamBytes = availableRamBytes,
                maxHeapBytes = MemoryReadings.maxHeapBytes()
            )
        } catch (e: PreprocessingError) {
            // TASK-522: the failure writeback rule (DurationTooLong's
            // measured length, else the decoded seconds so far) lives in one
            // helper shared with the pipeline path's catches.
            failureWritebackSeconds(e)?.let { updateAudioDuration(taskId, it) }
            return Result.failure(e)
        } catch (e: Exception) {
            return Result.failure(IllegalStateException("Audio preprocessing failed: ${e.message}"))
        }

        // GH #83: hand the caller the preprocessed chunks while they are all
        // in hand, only when NO VAD preprocessing ran: VAD-segmented runs
        // carry gap-stripped cues on the original timeline, and even the
        // single-speech-span arm offsets cues by originMs while the
        // concatenation starts at the speech onset (code review F3).
        // TASK-1091: rather than mapping those offsets, the VAD branch hands
        // the pass the windowed arm, which re-decodes the ORIGINAL file with
        // VAD off; its segments and the cues are then both in original-file
        // coordinates, aligned by construction.
        // Nobody collects, nothing builds: the sole consumer is the
        // collector below, so a labels-off or fast-first-pass run pays none
        // of this (the /simplify hoist, review 2026-12-02).
        if (collectSamples != null) {
            if (!vadEnabled) {
                sampleTimeline = SpeakerTimeline.Retained(preprocessingResult.chunks, preprocessingResult.sampleRate)
            } else {
                // The 16 kHz length comes from the container metadata, not
                // the preprocess result: under VAD its totalDuration is the
                // SPEECH-stripped length, which would undercount the windows.
                // resolvedDurationSeconds() reuses the TASK-450 gate's open
                // when it read the metadata (every capped non-forced-VAD
                // backend); a backend that cannot stream without VAD (an
                // external Transducer) skipped the gate, so this IS its one
                // fresh open. Zero (a tagless container) means unknown, not
                // empty: the diarizer would never grow its window.
                sampleTimeline = SpeakerTimeline.Windowed(
                    SpeakerTimeline.Reason.VAD_SEGMENTED,
                    resolvedDurationSeconds().takeIf { it > 0.0 }?.let { (it * SESSION_SAMPLE_RATE).toLong() },
                    filePath)
            }
        }

        val chunkCount = preprocessingResult.chunkCount
        val audioDurationSeconds = preprocessingResult.totalDurationSeconds.toInt()
        val preprocessMs = System.currentTimeMillis() - preprocessStartMs
        Log.i(TAG, "PERF: preprocessing ${preprocessMs}ms for ${audioDurationSeconds}s audio, $chunkCount chunks, backend=${backend.id}, pipeline=false")

        updateAudioDuration(taskId, preprocessingResult.totalDurationSeconds)

        val transcriptionStartTime = System.currentTimeMillis()
        val chunkProcessingStartTime = System.currentTimeMillis()

        // Fast path: single chunk. Uses the streaming variant so streaming backends
        // (e.g. Nemotron) can emit progressive partials; non-streaming backends ignore
        // the callback via the default implementation in TranscriptionBackend.
        if (chunkCount == 1) {
            val t0 = System.currentTimeMillis()
            // TASK-602 F1: without a heartbeat the phase-2 boundary seed ages
            // past the staleness gate while the accurate model loads and
            // decodes, and reopening mid-run offers recovery for a LIVE run.
            // TASK-699 stage 2: the run-level span (processRequest) covers
            // this stretch and the ladder rungs alike; with emitInterim the
            // emitted partials refresh the seed themselves.
            // TASK-1132: the cancel-close fallback source for this arm (the
            // latest streaming partial is the whole-file text so far).
            // AtomicReference: the streaming callback may fire on the
            // backend's own thread, off-coroutine, while the cancel unwind
            // reads the source from the run's coroutine - the fence keeps
            // a late partial visible instead of a stale null (the plain
            // captured local had no happens-before edge).
            val latestStreamingPartial = java.util.concurrent.atomic.AtomicReference<String?>(null)
            publishRunAccumulatedText(taskId) { latestStreamingPartial.get() }
            suspend fun emitPartial(partial: String) {
                latestStreamingPartial.set(partial)
                if (emitInterim) {
                    updateInterimResult(taskId, partial)
                    listener.onInterimResult(
                        contentText = partial,
                        bigText = partial,
                        subText = "",
                        chunkIndex = 0,
                        chunkText = partial,
                        totalChunks = 1
                    )
                }
            }
            var result = backend.transcribeAudioStreaming(
                prompt = resolvedPrompt,
                samples = preprocessingResult.chunks.first(),
                sampleRate = preprocessingResult.sampleRate
            ) { partial -> emitPartial(partial) }
            // TASK-1409 B1: the per-call policy's typed refusal can be
            // served by ANOTHER installed pack. One switch attempt through
            // the existing load path, then the whole-chunk decode retries
            // under the switched pack; the download offer replaces the
            // refusal when only a non-installed pack covers the language.
            (result.exceptionOrNull() as? TranscriptionException.LanguageNotAvailable)
                ?.takeIf { backend.id == BuiltInBackendIds.TINYASR }
                ?.let { refusal ->
                    // The pack this run started on, remembered BEFORE the
                    // switch can move anything (rule 5).
                    val previousPack = rememberedTinyAsrPackDir(backend)
                    when (val switched = switchToCoveringPack(
                        context, refusal, rowSwitchStamp(taskId),
                        rowPackNameUpdater(taskId, context))) {
                        null -> {}
                        else -> switched.fold(
                            onSuccess = {
                                result = backend.transcribeAudioStreaming(
                                    prompt = resolvedPrompt,
                                    samples = preprocessingResult.chunks.first(),
                                    sampleRate = preprocessingResult.sampleRate,
                                ) { partial -> emitPartial(partial) }
                            },
                            onFailure = { switchError ->
                                // TASK-1409 close (review point 5): the
                                // maintainer retracted the decode-on-return
                                // instruction. A below-threshold switch whose
                                // load failed RESTORES the pack the run
                                // started on (residency only, the ONE rule
                                // on [switchFailureAllowsReturnToPreviousPack])
                                // and the note ends with the covering pack's
                                // typed load error; audio is never decoded
                                // under a language the user did not get.
                                if (switchFailureAllowsReturnToPreviousPack(switchError) &&
                                    refusal.belowThresholdVerdict
                                ) {
                                    returnToPreviousTinyAsrPack(
                                        context, previousPack, rowSwitchStamp(taskId),
                                        rowPackNameUpdater(taskId, context))
                                }
                                result = Result.failure(switchError)
                            })
                    }
                }
            val inferMs = System.currentTimeMillis() - t0
            Log.i(TAG, "Inference timing: ${inferMs}ms for ${audioDurationSeconds}s audio (backend=${backend.id}, provider=$resolvedProvider, threads=${threadCount}, chunks=$chunkCount)")
            fireCollector()
            // TASK-664 (GH #119): the single-chunk arm. A one-chunk clip has
            // no neighbors, so the ladder re-feeds with silence padding; a
            // blank that survives it stays the honest total loss it was
            // (the maintainer's scope note: a single-chunk voice note that
            // decodes empty loses everything today). The rung decodes use the
            // streaming variant, the one call streaming-family backends
            // implement and the same call as the first pass; the rung's
            // partial callback stays empty, so no interim is emitted for it.
            val ladderRan = needsEmptyChunkRecovery(result)
            val ladderRetried = if (ladderRan) 1 else null
            val ladderResult = if (ladderRan) recoverEmptyChunk(
                chunk = preprocessingResult.chunks.first(),
                sampleRate = preprocessingResult.sampleRate,
                previousChunk = null,
                nextChunk = null,
            ) { feed ->
                backend.transcribeAudioStreaming(
                    prompt = resolvedPrompt,
                    samples = feed,
                    sampleRate = preprocessingResult.sampleRate) {}
            } else null
            // Only a wedge escapes the ladder as a failure; a still-empty
            // chunk (null) falls through to the honest blank accounting.
            // TASK-691: wrap for the abort transport so retriedChunks rides
            // it like the other arms (persistFailureContext reads it there).
            ladderResult?.exceptionOrNull()?.let {
                return Result.failure(WedgeAbortException(it, ladderRetried))
            }
            // TASK-1105: the whole-file arm's verdict, shared by its
            // success-shaped and failure-shaped blank arms (same inputs,
            // one copy). A call, not a val, so the probe only runs on the
            // blank arms that reach it.
            suspend fun wholeFileNoSpeech(): Boolean =
                preprocessingResult.vadFoundNoSpeech ||
                    (!effectiveVad && isSpeechlessAfterBlankDecode(
                        context, preprocessingResult.chunks.first(), threadCount, resolvedProvider))
            return when {
                result.isSuccess -> {
                    val tr = ladderResult?.getOrNull() ?: result.getOrThrow()
                    if (tr.text.isNotBlank()) {
                        recordCalibration(context, backend, audioDurationSeconds, chunkProcessingStartTime)
                        val trimmed = tr.text.trim()
                        // GH #92: sentence cues when the backend supplied token
                        // timestamps, else the one positional cue for the one
                        // chunk; the preprocessor's ranges are aligned with chunks by
                        // construction, so no per-path offset arithmetic exists here.
                        val range = preprocessingResult.chunkRangesMs.firstOrNull()
                        val segments = if (range != null) {
                            cuesForChunk(
                                tr.tokens, trimmed, range.first, range.second,
                                preprocessingResult.chunkAnchorsMs.firstOrNull().orEmpty())
                        } else emptyList()
                        // Tokens are chunk-relative intermediates; the assembled result
                        // carries cues only, same convention as the other three paths.
                        // Review F3/F5: delivered text rehabilitates (statement
                        // before the block's result expression).
                        silentModelDemoter.onSuccessfulDecode(backend.id)
                        Result.success(tr.copy(
                            text = trimmed, segments = segments, tokens = emptyList(),
                            // TASK-512: the single-decode fast path (the most
                            // common run: the short voice message).
                            processing = ProcessingContext(
                                backendId = backend.id,
                                decodePath = "whole_file",
                                vadRequested = vadRequested,
                                // TASK-664: 1 when the ladder ran, the
                                // ENTRY convention of every other arm;
                                // blankChunks and the transcript itself
                                // already say whether it recovered.
                                retriedChunks = ladderRetried,
                                transcribedSeconds = audioDurationSeconds.toDouble().takeIf { it > 0.0 },
                                chunkCapSeconds = maxChunkDuration,
                                availableRamBytes = availableRamBytes,
                            )))
                    } else {
                        // TASK-675 signal 2 at this site: the post-preprocessing
                        // duration. On VAD runs it is the VAD-KEPT speech length,
                        // so > 0 means the VAD itself confirmed speech; on VAD-off
                        // runs it is the raw clip length, the weaker
                        // "audio content was present" signal (N=2 is the guard).
                        // TASK-622: whole-file blank (1 chunk); on the most
                        // common path silence and broken decode were
                        // indistinguishable on the ERROR row until this.
                        // Review F1: on VAD runs the kept duration IS the VAD's
                        // speech confirmation; VAD-off duration proves samples
                        // existed, not speech, so the weak signal never demotes.
                        // TASK-1409 A3: for a gated backend, PROVEN silence
                        // never counts toward demotion (the multi-group arms'
                        // rule). The speechConfirmed computation below reads
                        // true exactly when the VAD proved the contrary; that
                        // pre-A3 defect stays for the non-gated engines
                        // (reviewer directive: annotate, do not touch).
                        val noSpeech = wholeFileNoSpeech()
                        silentDecodeFailure(
                            backend, 1,
                            vadEnabled && preprocessingResult.totalDurationSeconds > 0.0,
                            // TASK-664: the ladder count rides the failure
                            // context too (the run reached here after it).
                            retriedChunks = ladderRetried,
                            noSpeech = noSpeech)
                    }
                }
                else -> {
                    // Review F2: a streaming-family external reports blank as a
                    // NoTranscriptionProduced FAILURE, not a blank success; the
                    // demotion aggregate must see that class too (same strong
                    // VAD rule as the success-shaped blank).
                    // TASK-1409 A2: the language-suspect failure joins the
                    // verdict probe: when the silence is already proven (the
                    // VAD found no speech, or the probe rules speech out), the
                    // honest verdict is no-speech, not the check-language
                    // message. Without proven silence the typed suspect
                    // stands unchanged.
                    val failure = result.exceptionOrNull()!!
                    when {
                        failure is TranscriptionException.NoTranscriptionProduced ->
                            silentDecodeFailure<TranscriptionResult>(
                                backend, failure.blankChunks ?: 1,
                                vadEnabled && preprocessingResult.totalDurationSeconds > 0.0,
                                noSpeech = wholeFileNoSpeech())
                        failure is TranscriptionException.EmptyTranscriptLanguageSuspect &&
                            wholeFileNoSpeech() ->
                            silentDecodeFailure<TranscriptionResult>(
                                backend, 1,
                                vadEnabled && preprocessingResult.totalDurationSeconds > 0.0,
                                // TASK-1409 A3: for a gated backend (only the
                                // TinyASR per-call policy throws the typed
                                // suspect) the language-suspect empty never
                                // counts toward demotion; the rule lives in
                                // silentDecodeFailure.
                                noSpeech = true)
                        else -> Result.failure(failure)
                    }
                }
            }
        }

        // Progressive path: VAD-segmented audio + progressive toggle enabled
        if (preprocessingResult.isVadSegmented && progressiveEnabled) {
            fireCollector()
            return applyFinalGenerativePass(
                backend, promptPlan.finalPass,
                processProgressiveSegments(
                    taskId = taskId,
                    context = context,
                    chunkCapSeconds = maxChunkDuration,
                    availableRamBytes = availableRamBytes,
                    vadRequested = vadRequested,
                    chunks = preprocessingResult.chunks,
                    sampleRate = preprocessingResult.sampleRate,
                    segmentRangesMs = preprocessingResult.chunkRangesMs,
                    segmentAnchorsMs = preprocessingResult.chunkAnchorsMs,
                    prompt = promptPlan.perChunk,
                    backend = backend,
                    audioDurationSeconds = audioDurationSeconds,
                    chunkProcessingStartTime = chunkProcessingStartTime,
                    listener = listener,
                    transcriptionStartTime = transcriptionStartTime,
                    emitInterim = emitInterim,
                    // TASK-1409 A2: the proven-silence verdict for the
                    // all-blank aggregate (the single-chunk arm's rule).
                    vadFoundNoSpeech = preprocessingResult.vadFoundNoSpeech,
                    // TASK-1409 A3: the language decision's NotInitialized heal.
                    reEnsureBackend = reEnsureBackend,
                ))
        }

        // Multi-chunk path: parallel processing with progress tracking.
        // TASK-600 F11: fire the collector at the single seam before the
        // result leaves this function (no-op when nothing was recorded).
        fireCollector()
        return applyFinalGenerativePass(
            backend, promptPlan.finalPass,
            processParallelChunks(
                taskId = taskId,
                context = context,
                reEnsureBackend = reEnsureBackend,
                chunkCapSeconds = maxChunkDuration,
                availableRamBytes = availableRamBytes,
                vadRequested = vadRequested,
                vadSegmented = preprocessingResult.isVadSegmented,
                vadFoundNoSpeech = preprocessingResult.vadFoundNoSpeech,
                chunks = preprocessingResult.chunks,
                sampleRate = preprocessingResult.sampleRate,
                segmentRangesMs = preprocessingResult.chunkRangesMs,
                segmentAnchorsMs = preprocessingResult.chunkAnchorsMs,
                prompt = promptPlan.perChunk,
                backend = backend,
                audioDurationSeconds = audioDurationSeconds,
                chunkProcessingStartTime = chunkProcessingStartTime,
                queuePosition = queuePosition,
                queueTotal = queueTotal,
                listener = listener,
                coroutineScope = coroutineScope,
                transcriptionStartTime = transcriptionStartTime,
                progressiveEnabled = progressiveEnabled,
                emitInterim = emitInterim
            ))
    }

    /**
     * TASK-681: the LAN-offload arm of [processAudioRequest]. No phone-side
     * decode: the original container is uploaded whole (the OmniVoice server
     * chunks internally). The metadata duration still feeds the row and the
     * calibration profile; cue timing is honestly absent (the json response
     * carries text only), and the wall-clock budget inside the backend is
     * the honest ceiling for a wedged or offline box.
     */
    private suspend fun processRemoteAudioRequest(
        taskId: String,
        filePath: String,
        backend: TranscriptionBackend,
        languageOverride: String?,
        context: Context,
        listener: TranscriptionListener,
    ): Result<TranscriptionResult> {
        val chunkProcessingStartTime = System.currentTimeMillis()
        // Metadata-only probe (the same read the long-audio gate uses); a
        // container without duration tags reports 0 and the row simply
        // carries no duration, which the Logs already tolerate.
        val durationSeconds = runCatching { audioPreprocessor.getAudioDuration(filePath) }.getOrNull() ?: 0.0
        if (durationSeconds > 0.0) {
            updateAudioDuration(taskId, durationSeconds)
        }
        listener.onStatusUpdate(context.getString(R.string.remote_offload_status))
        // The language pin is a REQUEST field here (the endpoint's optional
        // ISO-639-1): the untouched default stays model-side detection, an
        // explicit pin (or the phone-locale pin) passes through, the same
        // mapping the offline catalog entries use.
        val languagePref = languageOverride ?: preferencesManager.transcriptionLanguage.first()
        val language = TranscriptionLanguagePolicy.resolveOffline(
            languagePref, com.antivocale.app.util.LocaleManager.phoneLanguage(context))
        val result = backend.transcribeFile(filePath, language = language)
        if (durationSeconds > 0.0) {
            recordCalibration(context, backend, durationSeconds.toInt(), chunkProcessingStartTime)
        }
        return result.map { tr ->
            tr.copy(
                text = tr.text.trim(),
                processing = ProcessingContext(
                    backendId = backend.id,
                    decodePath = "remote_offload",
                    transcribedSeconds = durationSeconds.takeIf { it > 0.0 },
                    // No VAD decision and no RAM constraint applies: this run
                    // decoded nothing on the phone, so neither field claims one.
                    vadRequested = null,
                    availableRamBytes = null,
                ))
        }
    }

    /**
     * TASK-370: the single, final application of the user's generative prompt
     * over the concatenated multi-chunk transcript. Fail-open: if the pass
     * fails or returns blank, the raw transcript is delivered unchanged (the
     * transcription itself succeeded; post-processing must not lose it).
     */
    private suspend fun applyFinalGenerativePass(
        backend: TranscriptionBackend,
        generativePrompt: String?,
        result: Result<TranscriptionResult>
    ): Result<TranscriptionResult> {
        if (generativePrompt == null || result.isFailure) return result
        val transcript = result.getOrNull()?.text?.takeIf { it.isNotBlank() } ?: return result
        // Review R4: this is the third on-device LLM post-pass; it runs
        // under the SAME wall-clock owner (the custom-prompt final pass is
        // a single generation over the transcript, so the cleanup budget
        // shape fits). TASK-699 stage 2: the run-level span covers the
        // silent stretch.
        return LlmBudget.generateWithBudget(
            backend, ChunkPromptPolicy.finalPrompt(generativePrompt, transcript),
            LlmBudget.CLEANUP_BUDGET_MS, "final-generative")
            .fold(
                onSuccess = { processed ->
                    if (processed.isNotBlank()) {
                        result.map { it.copy(text = processed.trim(), finalPassApplied = true) }
                    } else {
                        result
                    }
                },
                onFailure = { error ->
                    Log.w(TAG, "Final generative pass failed; delivering raw transcript", error)
                    result
                })
    }

    /**
     * GH #92: the cue set for one decoded chunk: sentence cues from the
     * backend's token timestamps when it supplies them, else the chunk-level
     * cue built positionally from the chunk's range. A token-bearing chunk
     * whose cues all normalize blank yields no cue (the honest gap for a noise
     * decode). One owner keeps all four assembly paths in step.
     */
    /**
     * TASK-622: the one cause phrase for every blank-chunk diagnostic (log
     * lines and the all-blank error text share it so the wording cannot
     * drift). [silenceExpected] keys it on the path's relationship with
     * silence: the pipeline stream never strips silence (blanks are normal
     * there), VAD paths selected their chunks AS speech (a blank there is
     * the suspect signal).
     */
    private fun blankCause(silenceExpected: Boolean): String =
        "silence ${if (silenceExpected) "(expected on this path) " else ""}or swallowed decode failure"

    /**
     * TASK-675: the silent-model demotion hook. Signal 1 (the model decoded
     * empty) is the caller's situation: the caller sits on the
     * NoTranscriptionProduced / all-blank raise with blank chunks counted.
     * [speechPresent] is signal 2, honestly derived per path by the caller
     * (VAD-confirmed speech where the VAD ran, decoded-duration-only
     * otherwise). The demoter owns the N=2-within-a-session threshold, the
     * persisted set, and the remote/LLM exclusion; it never raises.
     */
    /**
     * Simplify F2: the three whole-clip-empty failure sites share this one
     * helper, making the invariant structural: a decode path cannot raise
     * NoTranscriptionProduced without the demotion having been considered.
     * The progressive site stays separate (its failure family is
     * BlankSegmentsException behind a three-way when).
     */
    private suspend fun <T> silentDecodeFailure(
        backend: TranscriptionBackend,
        blankChunks: Int,
        speechPresent: Boolean,
        noSpeech: Boolean,
        retriedChunks: Int? = null,
    ): Result<T> {
        // TASK-1409 A3: a gated backend's proven-silence and language-suspect
        // verdicts never count toward demotion, on every path; the verdict
        // was "the engine cannot hear this", not "the model is broken". The
        // rule lives HERE so the paths cannot diverge (the per-site flags
        // the simplify round removed had already grown three variants).
        val gated = backend.fileLanguageGate != null
        if (blankChunks > 0 && !(gated && noSpeech)) {
            recordSilentDecodeForDemotion(backend, speechPresent)
        }
        return Result.failure(TranscriptionException.NoTranscriptionProduced(
            blankChunks = blankChunks, retriedChunks = retriedChunks, noSpeech = noSpeech))
    }

    // Without VAD, only digital silence is conclusive. Nonzero PCM might contain speech.
    private fun FloatArray.isDigitalSilence(): Boolean = all { it == 0f }

    /**
     * TASK-1105: the pipeline's blank-decode probe. The VAD itself and its
     * failure tolerance live in [AudioPreprocessor.containsSpeech] (the one
     * speech-presence owner); this wrapper owns the verdict's polarity and
     * the cancellation check (a cancelled run must not pay for a VAD pass).
     */
    private suspend fun isSpeechlessAfterBlankDecode(
        context: Context,
        samples: FloatArray,
        threadCount: Int,
        onnxProvider: String,
    ): Boolean {
        if (samples.isEmpty()) return false
        if (samples.isDigitalSilence()) return true
        currentCoroutineContext().ensureActive()
        return !audioPreprocessor.containsSpeech(context, samples, threadCount, onnxProvider)
    }

    private suspend fun recordSilentDecodeForDemotion(
        backend: TranscriptionBackend,
        speechPresent: Boolean,
    ) {
        silentModelDemoter.recordSilentDecode(backend.id, speechPresent)
    }

        /**
         * TASK-1409 A2 (simplify): the ONE per-file language decision both
         * multi-group arms share, so the twins cannot diverge (the rule a
         * future change edits once). The typed failure inside is terminal
         * for the whole file; the caller folds it into an early return.
         *
         * TASK-1409 A3: the probe is the file's SPEECH head, the groups
         * concatenated from the start up to the ceiling the detector itself
         * accepts, never the first group alone (a one-second noise head
         * pinned the whole file wrong). A NotInitialized answer (the engine
         * unloaded during the bracket-free preprocessing) heals ONCE through
         * the same reEnsure the chunk decodes use, then re-decides through
         * the re-read gate (a heal can swap the gated instance).
         *
         * TASK-1409 B1-fix (review rule 7a): the post-heal re-decision goes
         * through the SAME switch-aware [decideWithPackSwitch] the first
         * attempt uses, so a heard language whose pack switch becomes
         * possible only after the heal is still served (the old second
         * decide answered the refusal raw).
         */
        private suspend fun decideFileLanguage(
            gate: TranscriptionBackend.FileLanguageGate,
            backend: TranscriptionBackend,
            probeSamples: FloatArray,
            sampleRate: Int,
            reEnsureBackend: (suspend () -> Result<Unit>)?,
            context: Context,
            /** TASK-1409 B1 (review): the current row's stamp for a
             *  mid-run pack switch. */
            onRowSwitch: (suspend () -> Unit)? = null,
            /** TASK-1409 B1-fix (review rule 4): the row's pack-name update
             *  for a mid-run switch. */
            onRowPackLoaded: (suspend (String) -> Unit)? = null,
        ): Result<String> {
            val decided =
                decideWithPackSwitch(gate, backend, probeSamples, sampleRate, context, onRowSwitch, onRowPackLoaded)
            val error = decided.exceptionOrNull() ?: return decided
            if (error !is TranscriptionException.NotInitialized || reEnsureBackend == null) {
                return decided
            }
            Log.i(TAG, "Per-file language decision hit NotInitialized; re-ensuring the backend")
            return reEnsureBackend().fold(
                onSuccess = {
                    Log.i(TAG, "Backend reloaded; retrying the per-file language decision")
                    // A heal can swap the gated instance; the re-decision
                    // walks the same switch-aware path through the CURRENT
                    // gate (a degenerate swap without one keeps the
                    // original refusal).
                    backend.fileLanguageGate?.let { reGate ->
                        decideWithPackSwitch(
                            reGate, backend, probeSamples, sampleRate, context, onRowSwitch, onRowPackLoaded)
                    } ?: decided
                },
                onFailure = { ensureError ->
                    Log.w(TAG, "Per-file language decision: re-ensure failed", ensureError)
                    decided
                },
            )
        }

        /**
         * TASK-1409 B1-fix (review rule 7a): the ONE decide-plus-switch
         * attempt both the first decision and the post-heal re-decision
         * share. A heard language ANOTHER installed pack covers is
         * servable: one switch attempt through the existing load path, then
         * the decision reruns on the reloaded pack (the heard language is
         * now the config identity, so the rerun needs no tinylid); the
         * typed download offer replaces the refusal when only a
         * non-installed pack covers the language.
         */
        private suspend fun decideWithPackSwitch(
            gate: TranscriptionBackend.FileLanguageGate,
            backend: TranscriptionBackend,
            probe: FloatArray,
            sampleRate: Int,
            context: Context,
            onRowSwitch: (suspend () -> Unit)?,
            onRowPackLoaded: (suspend (String) -> Unit)?,
        ): Result<String> {
            val first = gate.decide(probe, sampleRate)
            val error = first.exceptionOrNull() ?: return first
            if (error is TranscriptionException.LanguageNotAvailable &&
                backend.id == BuiltInBackendIds.TINYASR
            ) {
                // B1-fix3 (review rule 5): the pack this run started on,
                // remembered BEFORE any switch can move the saved path.
                val previousPack = rememberedTinyAsrPackDir(backend)
                return when (val switched =
                    switchToCoveringPack(context, error, onRowSwitch, onRowPackLoaded)) {
                    null -> first
                    else -> switched.fold(
                        onSuccess = {
                            // The singleton reloaded under the covering
                            // pack; the CURRENT gate decides again (a
                            // switch can swap the gated instance; the
                            // identity is auto, so the re-hear runs tinylid).
                            backend.fileLanguageGate?.decide(probe, sampleRate) ?: first
                        },
                        onFailure = { switchError ->
                            Log.w(TAG, "TinyASR pack switch failed", switchError)
                            // TASK-1409 close (review point 5): the
                            // maintainer retracted the decode-on-return
                            // instruction. A switch born from a
                            // below-threshold verdict that fails RESTORES
                            // the pack that worked (the ONE rule on
                            // [switchFailureAllowsReturnToPreviousPack])
                            // and the file ends with the covering pack's
                            // typed load error; a pin or confident hearing
                            // keeps its honest failure: decoding a
                            // certainly-wrong language is worse.
                            if (switchFailureAllowsReturnToPreviousPack(switchError) &&
                                error.belowThresholdVerdict
                            ) {
                                returnToPreviousTinyAsrPack(context, previousPack, onRowSwitch, onRowPackLoaded)
                            }
                            Result.failure(switchError)
                        })
                }
            }
            return first
        }

        /**
         * TASK-1409 B1-fix2 (review rule 3): the failed switch's return,
         * narrowed by the close round (review point 5) to a RESIDENCY
         * RESTORE: the pack the run started on is reloaded so the next
         * note stays warm, and NOTHING decodes under it (the maintainer
         * retracted the decode-on-return instruction: audio delivered in
         * the wrong language under a SUCCESS is worse than an honest
         * failure; the caller surfaces the switch's typed error).
         * B1-fix3 (review rule 5): the pack the run started on arrives as
         * [rememberedPackDir], captured BEFORE the switch attempt (see the
         * orchestrator's rememberedTinyAsrPackDir); there is deliberately
         * NO fallback re-read here: "previous" is what was captured, and
         * a missing or unhealthy one simply restores nothing.
         */
        private suspend fun returnToPreviousTinyAsrPack(
            context: Context,
            rememberedPackDir: String?,
            onRowSwitch: (suspend () -> Unit)?,
            onRowPackLoaded: (suspend (String) -> Unit)?,
        ) {
            val savedDir = rememberedPackDir ?: return
            if (!SherpaModelManager.of(BuiltInBackendIds.TINYASR).isValidModelPath(savedDir)) return
            Log.w(TAG, "TinyASR returning to the previous pack after a failed switch (residency only)")
            loadTinyAsrBackend(
                context, languageOverride = "", onSiblingSwitch = onRowSwitch,
                pinRefusal = null, resolvedPackDir = savedDir,
                // The return NEVER moves the saved path: the pack it loads
                // is the one the run started on, so any difference from
                // the saved slot is ANOTHER note's decision (a resumed
                // stint's frozen pack must not fight it; the code review's
                // important finding on rule 6).
                persistResolution = false,
            ).onSuccess { onRowPackLoaded?.invoke(savedDir) }
        }

        /**
         * TASK-1409 A3: the decision probe, the groups concatenated from the
         * start of the file up to [DECISION_PROBE_SECONDS] of audio; the
         * detector clamps its own input beyond that.
         */
        private fun decisionProbe(chunks: List<FloatArray>, sampleRate: Int): FloatArray {
            if (chunks.isEmpty()) return FloatArray(0)
            val ceiling = DECISION_PROBE_SECONDS * sampleRate
            val parts = mutableListOf<FloatArray>()
            var total = 0
            for (chunk in chunks) {
                if (total >= ceiling) break
                val take = minOf(chunk.size, ceiling - total)
                parts += if (take == chunk.size) chunk else chunk.copyOfRange(0, take)
                total += take
            }
            return concatFloatArrays(parts)
        }

    /**
     * TASK-1409 B1: the ONE per-file language preamble the THREE multi-group
     * arms share (progressive, parallel, pipeline; the two pre-B1 copies plus
     * the arm this tranche wires). The decision is resolved ONCE on the
     * probe built from the passed chunks ([decideFileLanguage]); a typed
     * refusal is the file's verdict and the arms return it before any timer
     * starts. The decoder closes over the decided language and re-reads the
     * CURRENT gate per feed (a heal or a pack switch can swap the gated
     * instance, the A3 rule), so the arms capture the plan, never the gate.
     * A gate-less backend (and the defensive empty-probe case) answers the
     * plain per-call decoder. TASK-1409 B1-fix (rule 7d): the probe copy is
     * computed only when a gate exists to hear it.
     */
    private class FileLanguagePlan(
        val fileLanguage: String?,
        val decode: suspend (FloatArray) -> Result<TranscriptionResult>,
    )

    private suspend fun planFileLanguageDecode(
        backend: TranscriptionBackend,
        chunks: List<FloatArray>,
        sampleRate: Int,
        prompt: String,
        reEnsureBackend: (suspend () -> Result<Unit>)?,
        context: Context,
        /** TASK-1409 B1 (review): the current row's stamp for a mid-run
         *  pack switch (see [switchToCoveringPack]). */
        onRowSwitch: (suspend () -> Unit)? = null,
        /** TASK-1409 B1-fix (review rule 4): the row's pack-name update for
         *  a mid-run switch. */
        onRowPackLoaded: (suspend (String) -> Unit)? = null,
    ): Result<FileLanguagePlan> {
        val gate = backend.fileLanguageGate
        // TASK-1409 B1-fix (review rule 7d): the probe (a copy of up to
        // DECISION_PROBE_SECONDS of audio) is computed ONLY when a gate
        // will hear it; a gate-less backend never pays the copy. One
        // fallback construction serves both no-gate arms (/simplify round).
        val probeSamples = gate?.let { decisionProbe(chunks, sampleRate) }
        if (gate == null || probeSamples == null || probeSamples.isEmpty()) {
            return Result.success(FileLanguagePlan(null) { feed ->
                backend.transcribeAudio(samples = feed, sampleRate = sampleRate, prompt = prompt)
            })
        }
        val language = decideFileLanguage(
            gate, backend, probeSamples, sampleRate, reEnsureBackend, context,
            onRowSwitch, onRowPackLoaded)
            .getOrElse { error ->
                Log.i(TAG, "Per-file language refused (${error.message}); aborting the run")
                return Result.failure(error)
            }
        return Result.success(FileLanguagePlan(language) { feed ->
            decodeFor(backend.fileLanguageGate, backend, language, sampleRate, prompt)(feed)
        })
    }

        /**
         * TASK-1409 A2 (simplify): the ONE gated-decode body both arms (and
         * their ladders and retries) share. With a gate, every feed decodes
         * under the file's decided language; without, the plain per-call
         * decode. Built ONCE per arm, capturing the decided language, so no
         * call site re-states the gate/else dispatch.
         */
        private fun decodeFor(
            gate: TranscriptionBackend.FileLanguageGate?,
            backend: TranscriptionBackend,
            decidedLanguage: String?,
            sampleRate: Int,
            prompt: String,
        ): suspend (FloatArray) -> Result<TranscriptionResult> {
            if (gate == null) {
                return { feed: FloatArray ->
                    backend.transcribeAudio(samples = feed, sampleRate = sampleRate, prompt = prompt)
                }
            }
            val language = decidedLanguage
                ?: throw IllegalStateException("gated decode without a decided language")
            return { feed: FloatArray ->
                gate.transcribeGroup(
                    samples = feed, sampleRate = sampleRate,
                    prompt = prompt, decidedLanguage = language)
            }
        }

        private fun cuesForChunk(
        tokens: List<TimedToken>,
        trimmedChunkText: String,
        startMs: Long,
        endMs: Long,
        // TASK-851: the chunk's VAD-merge anchors (empty = one unstripped
        // span, the flat shift SentenceCueBuilder applies then is exact).
        anchors: List<Pair<Long, Long>> = emptyList(),
    ): List<TimedSegment> =
        if (tokens.isNotEmpty()) {
            SentenceCueBuilder.build(tokens, startMs, endMs, trimmedChunkText, anchors)
        } else listOf(TimedSegment(startMs, endMs, trimmedChunkText))

    /**
     * TASK-673: the offline partials contract, VAD-segmented arm. Each
     * delivered interim costs EXACTLY the chunk decode that produced it: the
     * chunk text is appended to the accumulation and handed to the
     * row/notification surfaces as it completes, and nothing is ever
     * re-decoded to produce a partial. The per-partial cost is therefore
     * bounded by one chunk (at most [chunkCapSeconds] of audio), never the
     * whole file. The rejected alternative (re-decoding the still-open audio
     * on a timer) and the undecided tier-2 candidates for the open tail are
     * recorded in docs/research/2026-09-26_live-partials-and-demotion-design.md.
     */
    private suspend fun processProgressiveSegments(
        taskId: String,
        context: Context,
        chunkCapSeconds: Int?,
        availableRamBytes: Long?,
        vadRequested: Boolean,
        chunks: List<FloatArray>,
        sampleRate: Int,
        segmentRangesMs: List<Pair<Long, Long>>,
        segmentAnchorsMs: List<List<Pair<Long, Long>>> = emptyList(),
        prompt: String = "",
        backend: TranscriptionBackend,
        audioDurationSeconds: Int,
        chunkProcessingStartTime: Long,
        listener: TranscriptionListener,
        transcriptionStartTime: Long,
        emitInterim: Boolean = true,
        /** TASK-1409 A2: the preprocessing VAD verdict, for the proven-silence
         *  aggregate below (the same rule the single-chunk arm applies).
         *  Required: the one caller passes it, so a future caller cannot
         *  silently lose the proven-silence verdict to a default. */
        vadFoundNoSpeech: Boolean,
        /** TASK-1409 A3: the NotInitialized heal on the per-file language
         *  decision (the same lambda the chunk decodes use). */
        reEnsureBackend: (suspend () -> Result<Unit>)? = null,
    ): Result<TranscriptionResult> {
        val chunkCount = chunks.size
        Log.i(TAG, "VAD-segmented progressive path: $chunkCount segments")
        val accumulatedText = StringBuilder()
        // TASK-1132: the cancel-close fallback source (lazy; see the field).
        publishRunAccumulatedText(taskId) { accumulatedText.toString() }
        var failedSegments = 0
        var blankSegments = 0
        // TASK-664: segments that entered the empty-chunk ladder.
        var retriedSegments = 0
        var minConfidence: Float? = null
        var detectedLang: String? = null
        val segments = mutableListOf<TimedSegment>()
        // TASK-873: the same seam fusion as the pipeline arm (each VAD-merged
        // segment is its own transcribeAudio call, so a native-label producer
        // restarts its numbering per segment here too). Null on every
        // non-emitting backend: Gemma text passes through untouched.
        val seamFuser =
            if (backend.emitsNativeSpeakerLabels) NativeSpeakerLabelSeamFuser() else null

        // TASK-1409 A2 (review): the per-file language contract. The decision
        // is resolved ONCE on the first group and threaded to every group
        // decode (also the ladder rungs, through decodeFor), so groups of one
        // file cannot decode under different languages and the typed verdicts
        // survive the per-segment failure accounting. A blank group under a
        // decided language is a blank success (the gate answers it), never
        // the language-suspect failure.
        // TASK-1409 B1: the shared preamble (the probe keeps the file's
        // whole speech head through decisionProbe).
        val decodeGroup = planFileLanguageDecode(
            backend, chunks, sampleRate, prompt,
            reEnsureBackend, context, rowSwitchStamp(taskId),
            rowPackNameUpdater(taskId, context),
        ).getOrElse { error -> return Result.failure(error) }
        val fileLanguage = decodeGroup.fileLanguage
        val gate = backend.fileLanguageGate

        for (i in chunks.indices) {
            val segNumber = i + 1
            if (accumulatedText.isEmpty()) {
                if (emitInterim) listener.onStatusUpdate("Transcribing segment 1…")
            }

            // TASK-698: the chunk decode is a silent stretch (interims fire at
            // completion). TASK-699 stage 2: the run-level span covers it.
            val firstPass = decodeGroup.decode(chunks[i])
            val segResult = decodeWithEmptyChunkRecovery(
                backend = backend,
                firstPass = firstPass,
                chunks = chunks,
                index = i,
                sampleRate = sampleRate,
                prompt = prompt,
                onLadderEntry = { retriedSegments++ },
                decode = decodeGroup.decode,
            )
            segResult.fold(
                onSuccess = { tr ->
                    if (tr.text.isNotBlank()) {
                        // TASK-873: fused at the join seam, before the
                        // accumulator, the cue and the interim surfaces read
                        // it (numbers already shown never flip later).
                        val rawTrimmed = tr.text.trim()
                        val trimmed =
                            if (seamFuser != null) seamFuser.fuseChunk(rawTrimmed)
                            else rawTrimmed
                        if (accumulatedText.isNotEmpty()) accumulatedText.append(' ')
                        accumulatedText.append(trimmed)
                        // GH #92: a failed segment leaves no cue (honest gap).
                        segmentRangesMs.getOrNull(i)?.let { (startMs, endMs) ->
                            segments.addAll(cuesForChunk(
                                tr.tokens, trimmed, startMs, endMs,
                                segmentAnchorsMs.getOrNull(i).orEmpty()))
                        }
                        // TASK-602: the crash-recovery partial must refresh even
                        // when interim writes are suppressed (dual phase 2),
                        // or the seed ages past RECOVERY_STALE_THRESHOLD_MS and
                        // reopening mid-run offers recovery for a LIVE run;
                        // same writeRow idiom as the pipeline/windowed paths.
                        updateInterimResult(taskId, accumulatedText.toString(), writeRow = emitInterim)
                        if (emitInterim) {
                            Log.i(TAG, "Progressive preview: segment ${trimmed.length} chars, total ${accumulatedText.length} chars")
                            listener.onInterimResult(
                                contentText = trimmed,
                                bigText = trimmed,
                                subText = "Segment $segNumber/$chunkCount",
                                chunkIndex = i,
                                chunkText = trimmed,
                                totalChunks = chunkCount
                            )
                        }
                    } else {
                        blankSegments++
                    }
                    minConfidence = aggregateConfidence(minConfidence, tr.confidence)
                    if (detectedLang == null) detectedLang = tr.detectedLanguage
                },
                onFailure = { error ->
                    if (error is EngineWedgeTimeoutException) {
                        // TASK-606 F2: wedged engine; each remaining segment
                        // would burn a full generation ceiling for nothing.
                        Log.e(TAG, "Segment $segNumber/$chunkCount timed out; engine wedged, aborting the run")
                        return Result.failure(
                            WedgeAbortException(error, retriedSegments.takeIf { it > 0 }))
                    }
                    failedSegments++
                    Log.e(TAG, "Segment $segNumber/$chunkCount failed", error)
                }
            )
        }

        val totalMs = System.currentTimeMillis() - chunkProcessingStartTime
        Log.i(TAG, "PERF: progressive total ${totalMs}ms for ${audioDurationSeconds}s audio, $chunkCount segments, backend=${backend.id}")
        recordCalibration(context, backend, audioDurationSeconds, chunkProcessingStartTime)

        if (blankSegments > 0) {
            // TASK-622: a blank is silence by design (GH #96) but also the
            // signature of a swallowed decode failure; all-blank here is the
            // over-ceiling tell.
            Log.i(TAG, "Progressive: $blankSegments/$chunkCount segments decoded blank (${blankCause(false)})")
        }
        return if (accumulatedText.isEmpty()) {
            // TASK-675: zero text across the whole clip while the VAD heard
            // speech is the model-level aggregate (the TASK-664 chunk ladder
            // exhausted). Signal 2 here is the post-VAD speech total: these
            // chunks ARE the VAD-selected speech segments, so > 0 is the
            // VAD's own confirmation. The all-FAILED shape below is a decode
            // error, not a silent decode, and never counts.
            // TASK-1409 A3: the gated blank verdicts below (proven silence,
            // language-suspect empty) never count toward demotion, aligned
            // with the parallel and single-piece paths.
            val gatedBlankVerdict = gate != null && failedSegments == 0
            if (failedSegments < chunkCount && !gatedBlankVerdict) {
                // Review F1: the strong signal only; a VAD-off run's
                // duration proves samples, not speech.
                recordSilentDecodeForDemotion(backend, vadRequested && audioDurationSeconds > 0)
            }
            // TASK-622: the old message said "failed" even when every segment
            // SUCCEEDED empty, misdirecting the first debugging pass.
            when {
                // All genuinely failed: the historical message (tests pin it).
                failedSegments == chunkCount -> Result.failure(
                    IllegalStateException("All $chunkCount segments failed to transcribe"))
                // TASK-1409 A2: proven silence keeps the no-speech message
                // (the single-chunk arm's rule). TASK-1409 A3: a native error
                // among the blanks disqualifies the verdict (the parallel
                // arm's failedChunks == 0 rule), and the silence never
                // counts toward demotion.
                gate != null && failedSegments == 0 && vadFoundNoSpeech ->
                    silentDecodeFailure(backend, blankSegments,
                        vadRequested && audioDurationSeconds > 0,
                        retriedChunks = retriedSegments.takeIf { it > 0 },
                        noSpeech = true)
                // TASK-1409 A2: under the per-file gate every blank was a
                // blank success under a DECIDED language, so the wrong-language
                // question was settled before any decode; all-blank answers
                // the same typed verdict as the single-piece path. A3: the
                // verdict requires zero real failures, like the parallel arm.
                gate != null && failedSegments == 0 -> Result.failure(
                    TranscriptionException.EmptyTranscriptLanguageSuspect())
                // All succeeded empty: a swallowed decode failure looks exactly
                // like this (GH #96 semantics made it success); name it.
                failedSegments == 0 -> Result.failure(BlankSegmentsException(
                    blankSegments,
                    "All $chunkCount segments decoded blank (${blankCause(false)})",
                    retriedChunks = retriedSegments.takeIf { it > 0 }))
                else -> Result.failure(BlankSegmentsException(
                    blankSegments,
                    "All $chunkCount segments produced no text ($failedSegments failed, $blankSegments blank)",
                    retriedChunks = retriedSegments.takeIf { it > 0 }))
            }
        } else {
            if (failedSegments > 0) {
                Log.w(TAG, "Completed with $failedSegments/$chunkCount failed segments")
            }
            // Review F3/F5: a successful decode is the rehabilitation
            // signal (counter reset + persisted demotion cleared).
            silentModelDemoter.onSuccessfulDecode(backend.id)
            Result.success(TranscriptionResult(
                text = accumulatedText.toString(),
                confidence = minConfidence,
                detectedLanguage = detectedLang,
                isPartial = failedSegments > 0,
                failedChunkCount = failedSegments,
                segments = segments,
                processing = ProcessingContext(
                    backendId = backend.id,
                    decodePath = "vad_chunked",
                    vadRequested = vadRequested,
                    totalChunks = chunkCount,
                    failedChunks = failedSegments,
                    blankChunks = blankSegments.takeIf { it > 0 },
                    retriedChunks = retriedSegments.takeIf { it > 0 },
                    transcribedSeconds = audioDurationSeconds.toDouble().takeIf { it > 0.0 },
                    chunkCapSeconds = chunkCapSeconds,
                    availableRamBytes = availableRamBytes,
                )
            ))
        }
    }

    private suspend fun processParallelChunks(
        taskId: String,
        context: Context,
        /** TASK-1108 review: the parallel arm's chunks sit behind the whole
         *  file's bracket-free preprocessing, which can outlast the idle
         *  window; without the heal every deferred decode burns on the
         *  unloaded engine (the same class the sequential arm heals). */
        reEnsureBackend: (suspend () -> Result<Unit>)? = null,
        chunkCapSeconds: Int?,
        availableRamBytes: Long?,
        vadRequested: Boolean,
        vadSegmented: Boolean,
        vadFoundNoSpeech: Boolean,
        chunks: List<FloatArray>,
        sampleRate: Int,
        /** GH #92: per-chunk offsets aligned with the chunks; empty when no timing exists. */
        segmentRangesMs: List<Pair<Long, Long>>,
        /** TASK-851: the per-chunk VAD-merge anchors, same alignment. */
        segmentAnchorsMs: List<List<Pair<Long, Long>>> = emptyList(),
        prompt: String = "",
        backend: TranscriptionBackend,
        audioDurationSeconds: Int,
        chunkProcessingStartTime: Long,
        queuePosition: Int,
        queueTotal: Int,
        listener: TranscriptionListener,
        coroutineScope: CoroutineScope,
        transcriptionStartTime: Long,
        progressiveEnabled: Boolean = false,
        emitInterim: Boolean = true
    ): Result<TranscriptionResult> {
        val chunkCount = chunks.size
        val completedChunks = AtomicInteger(0)
        val results = arrayOfNulls<String>(chunkCount)
        val chunkConfidences = arrayOfNulls<Float>(chunkCount)
        val chunkLanguages = arrayOfNulls<String>(chunkCount)
        // GH #92: per-chunk token timestamps for the sentence cues; null when the
        // chunk failed or the backend supplies no token timing.
        val chunkTokens = arrayOfNulls<List<TimedToken>>(chunkCount)

        Log.i(TAG, "Processing $chunkCount chunks with up to $maxConcurrentChunks concurrent transcriptions")

        val backendId = backend.id
        val modelPath = modelPathForBackend(backendId)
        // TASK-442: the fallback label rides the shared derivation (the
        // estimate stays keyed by id+path: unchanged).
        val chunkDescriptor = backendRegistry.byBackendId(backendId)
        val modelDisplayName = variantAwareDisplayName(context, chunkDescriptor, modelPath)
            .ifBlank { backend.displayName }
        val calibrationProfile = transcriptionCalibrator.getEstimate(backendId, modelPath)
        val chunkDurationSeconds = (audioDurationSeconds.toDouble() / chunkCount).toLong()
        val estimatedChunkDurationMs = calibrationProfile?.let {
            if (it.hasEstimate) (it.msPerSecondOfAudio * chunkDurationSeconds).toLong() else null
        }
        val estimatedTotalMs = estimatedChunkDurationMs?.let { est ->
            val batches = ceilDiv(chunkCount, maxConcurrentChunks).toLong()
            batches * est
        }

        // TASK-1409 A2 (review): the per-file language decision, resolved
        // BEFORE any group dispatch (the parallel arm's decodes run
        // concurrently, so a per-chunk read would race the first group's
        // verdict; deciding here threads one language to every group). A
        // typed refusal is the whole file's verdict and lands before the
        // progress timer starts.
        // TASK-1409 B1: the shared preamble (the probe keeps the file's
        // whole speech head through decisionProbe).
        val decodeGroup = planFileLanguageDecode(
            backend, chunks, sampleRate, prompt,
            reEnsureBackend, context, rowSwitchStamp(taskId),
            rowPackNameUpdater(taskId, context),
        ).getOrElse { error -> return Result.failure(error) }
        val fileLanguage = decodeGroup.fileLanguage
        val gate = backend.fileLanguageGate

        val progressTimerJob = coroutineScope.launch {
            startGlobalProgressTimer(
                totalChunks = chunkCount,
                completedChunks = completedChunks,
                estimatedTotalMs = estimatedTotalMs,
                audioDurationSeconds = audioDurationSeconds,
                calibrationProfile = calibrationProfile,
                queuePosition = queuePosition,
                queueTotal = queueTotal,
                backendId = backendId,
                modelPath = modelPath,
                modelDisplayName = modelDisplayName,
                chunkDurationSeconds = chunkDurationSeconds,
                transcriptionStartTime = transcriptionStartTime,
                listener = listener
            )
        }

        var failedChunks = 0
        var blankChunks = 0
        // TASK-664: chunks that entered the empty-chunk ladder (incremented
        // inside the concurrent decodes, so atomic like completedChunks).
        val retriedChunks = AtomicInteger(0)

        // TASK-606 F1: the timer is cancelled in a FINALLY: a WedgeAbort (or
        // any throw) out of the scope below used to orphan the infinite
        // progress timer, and a live child kept the per-task job from
        // completing, deadlocking the service queue on taskJob.join().
        // TASK-606 (round 16): hoisted so the post-scope return can read them.
        var wedge: Throwable? = null
        var wedgeResult: Result<TranscriptionResult>? = null

        try {
        coroutineScope {
            val deferredResults = chunks.mapIndexed { index, chunk ->
                async {
                    chunkSemaphore.acquire()
                    try {
                        // TASK-698: silent stretch, same as the progressive arm.
                        // TASK-699 stage 2: the run-level span covers it (the
                        // run span lives in the caller's context; these async
                        // children are inside it).
                        val firstPass = decodeGroup.decode(chunk)
                        val chunkResult = decodeWithEmptyChunkRecovery(
                            backend = backend,
                            firstPass = firstPass,
                            chunks = chunks,
                            index = index,
                            sampleRate = sampleRate,
                            prompt = prompt,
                            onLadderEntry = { retriedChunks.incrementAndGet() },
                            decode = decodeGroup.decode,
                        )
                        completedChunks.incrementAndGet()
                        chunkResult
                    } finally {
                        chunkSemaphore.release()
                    }
                }
            }

            // TASK-602 F2: the seed must refresh on EVERY phase-2 chunk
            // completion, not only when the progressive builder exists:
            // with the toggle off the old site never ran and the boundary
            // seed went stale mid-run. Single-model runs with the toggle
            // off keep the old no-interim-writes behavior.
            val progressiveText = if (progressiveEnabled) StringBuilder() else null
            // TASK-1132: the cancel-close fallback source for this arm
            // (progressive mode accumulates; with the toggle off there is
            // no in-memory text to keep, the pre-existing behavior).
            publishRunAccumulatedText(taskId) { progressiveText?.toString() }
            var seedText = ""
            // TASK-873: the parallel arm emits per-chunk interim text too
            // (progressiveText), so the fusion runs HERE, at the land sites of
            // the await loop below, not as a post-pass on the joined result.
            // The awaits run in index order in this one coroutine, so the
            // fusion state walks the chunks in stream order; the interim
            // surfaces then carry the same fused form the row will deliver.
            // Null on every non-emitting backend: Gemma text passes through.
            val seamFuser =
                if (backend.emitsNativeSpeakerLabels) NativeSpeakerLabelSeamFuser() else null

            // TASK-606 (round 16): a wedge is recorded and the run RETURNs a
            // failure like the VAD twin (the old throw escaped
            // processAudioRequest, bypassed the dual-model recoverFirstPass
            // fold, and discarded every completed chunk). Remaining
            // iterations skip; the pending sibling chunks are cancelled
            // after the loop so none burns another ceiling.
            deferredResults.forEachIndexed { index, deferred ->
                if (wedge != null) return@forEachIndexed
                val chunkResult = deferred.await()
                chunkResult.fold(
                    onSuccess = { tr ->
                        if (tr.text.isNotBlank()) {
                            val rawTrimmed = tr.text.trim()
                            val trimmed =
                                if (seamFuser != null) seamFuser.fuseChunk(rawTrimmed)
                                else rawTrimmed
                            results[index] = trimmed
                            chunkTokens[index] = tr.tokens
                            chunkConfidences[index] = tr.confidence
                            chunkLanguages[index] = tr.detectedLanguage
                            if (progressiveText != null) {
                                if (progressiveText.isNotEmpty()) progressiveText.append(' ')
                                progressiveText.append(trimmed)
                            }
                            seedText = if (progressiveText != null) progressiveText.toString() else trimmed
                            if (progressiveText != null || !emitInterim) {
                                updateInterimResult(taskId, seedText, writeRow = emitInterim)
                            }
                            if (progressiveText != null && emitInterim) {
                                listener.onInterimResult(
                                    contentText = trimmed,
                                    bigText = trimmed,
                                    subText = "Chunk ${index + 1}/$chunkCount",
                                    chunkIndex = index,
                                    chunkText = trimmed,
                                    totalChunks = chunkCount
                                )
                            }
                        } else {
                            blankChunks++
                        }
                    },
                    onFailure = { error ->
                        if (error is EngineWedgeTimeoutException) {
                            // TASK-606 F2: wedged engine; retrying burns a
                            // second ceiling, continuing burns one per chunk.
                            Log.e(TAG, "Parallel chunk ${index + 1} timed out; engine wedged, aborting the run")
                            wedge = error
                            return@fold
                        }
                        Log.w(TAG, "Parallel chunk ${index + 1} failed, retrying with memory cleanup", error)
                        // TASK-1108 review: the same NotInitialized self-heal
                        // as the sequential pipeline (the whole file's
                        // preprocessing is bracket-free, so an idle unload
                        // during it would burn every deferred decode).
                        var retryBackend = backend
                        if (error is TranscriptionException.NotInitialized && reEnsureBackend != null) {
                            reEnsureBackend().fold(
                                onSuccess = {
                                    retryBackend = backendManager.getActiveBackend() ?: backend
                                    Log.i(TAG, "Parallel chunk ${index + 1}: backend reloaded after NotInitialized, retrying")
                                },
                                onFailure = { ensureError ->
                                    Log.w(TAG, "Parallel chunk ${index + 1}: backend re-ensure failed", ensureError)
                                })
                        }
                        val retried = retryChunkWithGc(retryBackend, chunks[index], sampleRate, prompt,
                            // A re-ensured backend must retry through ITS OWN
                            // gate (a non-singleton gated backend swaps the
                            // instance; the captured decodeGroup would keep
                            // calling the stale gate's unloaded engine).
                            decode = if (retryBackend !== backend)
                                decodeFor(retryBackend.fileLanguageGate, retryBackend,
                                    fileLanguage, sampleRate, prompt)
                            else decodeGroup.decode)
                        retried.fold(
                            onSuccess = { tr ->
                                Log.i(TAG, "Parallel chunk ${index + 1} retry succeeded")
                                if (tr.text.isNotBlank()) {
                                    val rawTrimmed = tr.text.trim()
                                    val trimmed =
                                        if (seamFuser != null) seamFuser.fuseChunk(rawTrimmed)
                                        else rawTrimmed
                                    results[index] = trimmed
                                    chunkTokens[index] = tr.tokens
                                    chunkConfidences[index] = tr.confidence
                                    chunkLanguages[index] = tr.detectedLanguage
                                } else {
                                    blankChunks++
                                }
                            },
                            onFailure = { retryError ->
                                failedChunks++
                                Log.e(TAG, "Parallel chunk ${index + 1} retry also failed", retryError)
                            }
                        )
                    }
                )
            }

            wedge?.let { w ->
                // Cancel the still-pending siblings so the scope can
                // complete (coroutineScope waits for every child) and none
                // burns another ceiling; the failure is RETURNED after the
                // scope (a non-local return is not allowed in this lambda).
                deferredResults.forEach { it.cancel() }
            }
            }
            // Built AFTER the scope: siblings are joined by then, so the
            // retried counter cannot move under the read (review: an
            // in-flight sibling between its ladder check and increment
            // could otherwise land after a read taken inside the scope).
            wedge?.let { w ->
                wedgeResult = Result.failure(
                    WedgeAbortException(w, retriedChunks.get().takeIf { it > 0 }))
            }
        } finally {
            progressTimerJob.cancel()
        }

        val abort: Result<TranscriptionResult>? = wedgeResult
        if (abort != null) {
            return abort
        }

        val combinedResult = results.filterNotNull().joinToString(" ")
        Log.i(TAG, "Audio transcription complete: ${combinedResult.length} chars from ${results.filterNotNull().size}/$chunkCount chunks")
        if (blankChunks > 0) {
            // TASK-622: silence by design (GH #96), but also the swallowed
            // decode-failure signature; the count is the tell.
            Log.i(TAG, "Parallel: $blankChunks/$chunkCount chunks decoded blank (${blankCause(false)})")
        }

        // GH #92: one positional rule for every origin of these chunks (VAD merged
        // segments, fixed windows, the stripped single span): the preprocessor's
        // ranges are aligned with the chunks BY CONSTRUCTION, so cue i is range i.
        // The size guard is defensive only; a failed chunk leaves no cue. Token
        // timestamps, when the backend supplied them, refine each chunk's cue
        // into sentence cues inside that range.
        val segmentRanges = segmentRangesMs.takeIf { it.size == chunkCount }
        val segments = if (segmentRanges != null) {
            results.mapIndexedNotNull { index, text ->
                text?.let {
                    cuesForChunk(chunkTokens[index].orEmpty(), it,
                        segmentRanges[index].first, segmentRanges[index].second,
                        segmentAnchorsMs.getOrNull(index).orEmpty())
                }
            }.flatten()
        } else emptyList()

        val totalMs = System.currentTimeMillis() - chunkProcessingStartTime
        Log.i(TAG, "PERF: parallel total ${totalMs}ms for ${audioDurationSeconds}s audio, $chunkCount chunks, backend=${backend.id}")

        recordCalibration(context, backend, audioDurationSeconds, chunkProcessingStartTime)

        // TASK-675: the aggregate is "the WHOLE clip decoded empty": a run
        // that delivered text anywhere is a working model and never counts,
        // and blankChunks > 0 keeps the all-FAILED aggregate out too (a
        // decode error is not a silent decode). Signal 2 at this site is
        // audioDurationSeconds: the post-VAD speech total when the chunks
        // were VAD-selected (the VAD confirmed speech), else the raw clip
        // length (the weaker duration-only signal).
        // TASK-622: all-blank IS the swallowed-decode signature; the count
        // rides to the ERROR row's FailureContext (and demotion is
        // considered before the raise, per the shared helper).
        return if (combinedResult.isBlank()) {
            // VAD-off runs never reach this arm with more than one chunk (a
            // chunk cap streams; no cap keeps one whole-file chunk), so only
            // the preprocessing VAD verdict can say "no speech" here.
            when {
                // TASK-1409 A2: under the per-file gate the language was
                // decided before any decode; proven silence keeps the
                // no-speech message, otherwise all-blank answers the same
                // typed verdict as the single-piece path.
                gate != null && failedChunks == 0 && vadFoundNoSpeech ->
                    silentDecodeFailure(backend, blankChunks,
                        vadSegmented && audioDurationSeconds > 0,
                        retriedChunks = retriedChunks.get().takeIf { it > 0 },
                        // TASK-1409 A3: proven silence never counts toward
                        // demotion (the rule lives in silentDecodeFailure).
                        noSpeech = true)
                gate != null && failedChunks == 0 ->
                    Result.failure(TranscriptionException.EmptyTranscriptLanguageSuspect())
                else -> silentDecodeFailure(backend, blankChunks,
                    vadSegmented && audioDurationSeconds > 0,
                    retriedChunks = retriedChunks.get().takeIf { it > 0 },
                    noSpeech = blankChunks > 0 && failedChunks == 0 && vadFoundNoSpeech)
            }
        } else {
            if (failedChunks > 0) {
                Log.w(TAG, "Parallel completed with $failedChunks/$chunkCount failed chunks")
            }
            val minConfidence = chunkConfidences.filterNotNull().minOrNull()
            val detectedLang = chunkLanguages.firstOrNull { it != null }
            Result.success(TranscriptionResult(
                text = combinedResult,
                confidence = minConfidence,
                detectedLanguage = detectedLang,
                isPartial = failedChunks > 0,
                failedChunkCount = failedChunks,
                segments = segments,
                processing = ProcessingContext(
                    backendId = backend.id,
                    // The label separates the two ways this shape arises:
                    // VAD-merged segments vs fixed-window splits of one long
                    // speech span (and the VAD-threw fallback): the chunk
                    // boundaries mean different things.
                    decodePath = if (vadSegmented) "vad_chunked" else "windowed",
                    vadRequested = vadRequested,
                    totalChunks = chunkCount,
                    failedChunks = failedChunks,
                    blankChunks = blankChunks.takeIf { it > 0 },
                    retriedChunks = retriedChunks.get().takeIf { it > 0 },
                    transcribedSeconds = audioDurationSeconds.toDouble().takeIf { it > 0.0 },
                    chunkCapSeconds = chunkCapSeconds,
                    availableRamBytes = availableRamBytes,
                )
            ))
        }
    }

    /**
     * Pipelined processing: transcribes chunks as they're decoded, overlapping
     * MediaCodec decoding with backend inference. Time-to-first-text improves
     * from ~3-5s to ~700ms for long audio.
     */
    /**
     * TASK-1075: what the extracted decode phase ([runPipelinedDecode])
     * hands its small caller. A cancellation is CARRIED here, never
     * rethrown from inside the phase and never converted to a success:
     * [processPipelinedAudio] rethrows it after the phase's own finally
     * (the pause-affordance disarm) has run, so a cancelled job never
     * unwinds a giant catch-handler chain on its way out of the pipeline
     * (the ART switch-interpreter corruption this class of abort rides).
     */
    private sealed interface PipelineDecodeOutcome {
        /** The stream drained with no park; the caller assembles the final result. */
        data object Completed : PipelineDecodeOutcome

        /** A terminal arm (honored pause, park, or failure) already holds the final result. */
        data class Terminal(val result: Result<TranscriptionResult>) : PipelineDecodeOutcome

        /** A CancellationException handed out for the small caller to
         *  rethrow; whether it SURFACES as the Cancelled rethrow or a
         *  failure close is the main frame's job-state discrimination
         *  (TASK-1337: a live-job CE there is an inner cancellation that
         *  closes the row). */
        class Cancelled(val exception: CancellationException) : PipelineDecodeOutcome
    }

    /**
     * TASK-1075: the streaming pipeline's run state, ONE object shared by
     * the extracted phases ([preparePipelinedRun], [runPipelinedDecode],
     * [assemblePipelinedResult]) and the chunk-delivery extensions below.
     * The phases wrap their bodies in `with(state)`, so the moved code
     * reads exactly as it did when these were locals; holding the mutable
     * locals in one object also collapses each phase's suspend state
     * machine to a single live reference instead of ~50 spilled registers
     * (the shape that blew the former single method up to 126,482 DEX
     * code units with 430 catch handlers, the pathological interpreter
     * shape a mid-ASR cancel unwound through).
     */
    private class PipelineRunState(
        val taskId: String,
        val filePath: String,
        val backend: TranscriptionBackend,
        val maxChunkDurationSeconds: Int,
        /** TASK-450: set when the request fell back from the refused VAD path. */
        val streamedWithoutVad: Boolean,
        val context: Context,
        val coroutineScope: CoroutineScope,
        val listener: TranscriptionListener,
        /** The blank-chunk speech probe's VAD settings (the run's thread count and provider). */
        val threadCount: Int,
        val resolvedProvider: String,
        val resolvedPrompt: String,
        /** TASK-1108: the mid-stint NotInitialized re-ensure seam ([processPipelinedAudio]'s
         *  reEnsureBackend KDoc is the contract). */
        val reEnsureBackend: (suspend () -> Result<Unit>)?,
        val progressiveEnabled: Boolean,
        /** TASK-186: the conjoined preview gate (flag plus interim emission). */
        val earlyPreviewActive: Boolean,
        val emitInterim: Boolean,
        /** GH #83: the speaker pass's timeline collector, fired once at
         *  [assemblePipelinedResult]. */
        val collectSamples: ((SpeakerTimeline) -> Unit)?,
        /** TASK-1037 (GH #190) phase 3: a resumed stint's frozen session row,
         *  or null on a fresh run. Non-null arms the checkpoint sink, seeds
         *  the accumulator from the chunk rows (the prefill), and starts the
         *  decode at the store's contiguous-prefix end via phase 1's
         *  startOffsetSamples. */
        val resumeSession: TranscriptionSessionEntity?,
        /** TASK-1037: the resume request's ONE chunk-store read (the
         *  dispatch-time contiguous-prefix rows), reused as the prefill so
         *  the pipeline does not read the table again. */
        val resumePrefixRows: List<SessionChunkEntity>,
        /** TASK-1077: the past-prefix rows of the same ONE read; the bank
         *  arm replays their text past a failed chunk instead of decoding. */
        val resumeBankRows: List<SessionChunkEntity>,
        /** TASK-1037: the frozen identity for a fresh run's would-be session
         *  (null when ineligible); consumed at the header event, where the
         *  decoded duration decides whether a session engages. */
        val sessionRun: SessionRunContext?,
        /** TASK-1128: the same identity for a run whose readable duration
         *  claim sat under the engage floor; consumed at the first chunk
         *  boundary where the DECODED seconds cross it. */
        val measuredSessionRun: SessionRunContext?,
    ) {
        /** GH #83: the retained-chunks list the [SpeakerTimeline.Retained]
         *  state references (one carrier so the TASK-728 guard can drop the
         *  state and release the chunks through the same object). */
        val speakerRetainedChunks = mutableListOf<FloatArray>()
        var speakerTimeline: SpeakerTimeline? = null
        var speakerRetentionBudgetBytes = 0L
        var speakerRetainedBytes = 0L
        var speakerSampleRate = 16000

        var pipelineStartMs = 0L
        var chunkProcessingStartTime = 0L
        val accumulatedText = StringBuilder()
        var totalDurationSeconds = 0.0
        /** Actual decoded duration: replaces the header's metadata-derived value
         *  at the summary sites, repairing the metadata-less-container case (0s
         *  Logs row, silently dropped calibration sample; code review 2026-09-04 F6). */
        var decodedSeconds = 0.0
        var expectedChunkCount = 0
        var processedChunks = 0
        /** "Every blank chunk so far was conclusively speechless": digital
         *  silence, or the VAD probe found no speech in it. Only consulted at
         *  the all-blank raise, where every counted chunk is blank. */
        var blankChunksSpeechless = true
        /** How many blanks THIS stint actually probed: the latch starts true,
         *  so without a probe witness the raise would assert the verdict on
         *  evidence that never ran (a resumed stint seeds blankChunks from
         *  the prefix without its PCM, and a stint with no blanks at all
         *  must stay vacuous). */
        var probedBlankChunks = 0
        var firstChunkDecodeMs = 0L
        var firstChunkInferStartMs = 0L
        var failedChunks = 0
        var blankChunks = 0
        /** TASK-1077 counter law: the UNRESOLVED missing-chunk count at last
         *  write. Fresh runs seed 0 and every failure outside a seed gap is
         *  new, so the value stays bit-identical to failedChunks there. A
         *  resumed stint seeds it from the store; only a HEAL (an exact
         *  seed-gap chunk landing) or a NEW failure moves it, so re-fails of
         *  inherited gaps and banked tails never inflate it again. */
        var unresolvedFailures = 0
        /** TASK-1077: the resume's inherited MISSING ranges past the prefix,
         *  derived from the banked tail's row breaks. */
        val seedGapRanges = mutableListOf<SeedGap>()
        /** TASK-1077 blank law: the tail's blank rows this stint has NOT yet
         *  consumed (banked or re-decoded). */
        val pendingTailBlanks = mutableListOf<Pair<Long, Long>>()
        var minConfidence: Float? = null
        var detectedLang: String? = null
        /** GH #92: cue boundaries from the running decoded total. */
        val segments = mutableListOf<TimedSegment>()
        /** TASK-664 (GH #119): the previous chunk's samples, retained for
         *  one-sided overlap; and the held empty first decode. */
        var previousSamples: FloatArray? = null
        var heldEmpty: HeldEmptyChunk? = null
        /** TASK-1409 B1: the per-file language plan, null until the first
         * decoded chunk resolves it (the A2-deferred pipeline gate). */
        var filePlan: FileLanguagePlan? = null
        var retriedChunks = 0

        /** TASK-1037 phase 3: the live session row (null until an engage). */
        var activeSession: TranscriptionSessionEntity? = null
        /** The global sample cursor, seeded with the resume offset. */
        var decodedSamplesGlobal = 0L
        /** THIS stint's own decoded audio, the calibration dividend. */
        var stintDecodedSamples = 0L
        var sessionBaseComputeMs = 0L
        var resumeOffsetSamples = 0L
        /** TASK-1065: blanks inside the prefix have rows now; capped at the
         *  stored blank count. */
        var prefixBlankRows = 0
        /** TASK-1105 review: true when this stint continued a paused run. */
        var resumedStint = false
        /** TASK-873: the seam-fusion state for a native-label producer. */
        var seamFuser: NativeSpeakerLabelSeamFuser? = null
        /** TASK-1043: the stint view of the chunk counters (captured bases). */
        var stintProcessedBase = 0
        var stintFailedBase = 0
        /** TASK-1044: tombstones this stint wrote (permanent skips). */
        var stintTombstonedChunks = 0
        var stintBlankBase = 0
        var stintRetriedBase = 0
        /** TASK-512: RAM at REQUEST time. */
        var availableRamBytes: Long? = null
        /** TASK-1077: the bankable tail, keyed by the CURRENT grid's chunk start. */
        var bankable: Map<Long, SessionChunkEntity> = emptyMap()
        /** Phase 4: the pause boundary's captured sentinel (see the
         *  boundary site for the escape mechanism). */
        var pauseSentinel: SessionPaused? = null
    }

    /** TASK-1409 B1: the pipeline's typed per-file refusal escape (see the
     *  chunk loop; [cause] is the typed error the arms return directly). */
    private class FileLanguageRefused(val refusal: Throwable) :
        Exception("pipeline per-file language refused", refusal)

    private suspend fun processPipelinedAudio(
        taskId: String,
        filePath: String,
        backend: TranscriptionBackend,
        maxChunkDurationSeconds: Int,
        /** TASK-450: set when the request fell back from the refused VAD path. */
        streamedWithoutVad: Boolean,
        context: Context,
        coroutineScope: CoroutineScope,
        listener: TranscriptionListener,
        /** The blank-chunk speech probe's VAD settings (the run's thread count and provider). */
        threadCount: Int,
        resolvedProvider: String,
        prompt: String = "",
        /** TASK-1108: invoked once per chunk that fails NotInitialized
         *  mid-stint. The idle timer can unload the engine during the
         *  bracket-free pre-transcript phase of a resumed run (the cold
         *  2-minute window an idle unload re-arms), and nothing re-ensures
         *  per chunk otherwise: the whole stint would burn as instant
         *  failures. The closure re-ensures THIS run's backend; the retry
         *  then rides the reloaded engine (the manager's per-id singleton,
         *  so the captured backend reference stays valid after re-init). */
        reEnsureBackend: (suspend () -> Result<Unit>)? = null,
        progressiveEnabled: Boolean = false,
        /** TASK-186: the conjoined preview gate (flag plus interim emission);
         *  the collector re-checks only the chunk-0 geometry. */
        earlyPreviewActive: Boolean = false,
        emitInterim: Boolean = true,
        /** GH #83: when non-null, invoked once after the stream completes
         *  with the speaker pass's timeline: the decoded chunks when they fit
         *  the memory budget (the stream never strips silence and cue times
         *  derive from the same accumulated decoded seconds, so the
         *  timelines match by construction), else the TASK-1060.4 windowed
         *  arm with its reason. */
        collectSamples: ((SpeakerTimeline) -> Unit)? = null,
        /** TASK-1037 (GH #190) phase 3: a resumed stint's frozen session row,
         *  or null on a fresh run. Non-null arms the checkpoint sink, seeds
         *  the accumulator from the chunk rows (the prefill), and starts the
         *  decode at the store's contiguous-prefix end via phase 1's
         *  startOffsetSamples. */
        resumeSession: TranscriptionSessionEntity? = null,
        /** TASK-1037: the resume request's ONE chunk-store read (the
         *  dispatch-time contiguous-prefix rows), reused as the prefill so
         *  the pipeline does not read the table again. */
        resumePrefixRows: List<SessionChunkEntity> = emptyList(),
        /** TASK-1077: the past-prefix rows of the same ONE read; the bank
         *  arm replays their text past a failed chunk instead of decoding. */
        resumeBankRows: List<SessionChunkEntity> = emptyList(),
        /** TASK-1037: the frozen identity for a fresh run's would-be session
         *  (null when ineligible); consumed at the header event, where the
         *  decoded duration decides whether a session engages. */
        sessionRun: SessionRunContext? = null,
        /** TASK-1128: the same identity for a run whose readable duration
         *  claim sat under the engage floor; consumed at the first chunk
         *  boundary where the DECODED seconds cross it. */
        measuredSessionRun: SessionRunContext? = null,
    ): Result<TranscriptionResult> {
        // TASK-1075: this method is deliberately a SMALL dispatcher. Its
        // former body compiled to 126,482 DEX code units with 430 catch
        // handlers, and a CancellationException unwinding that handler
        // chain corrupted ART's switch interpreter on debuggable builds
        // (TASK-1075/TASK-1172: 6/6 aborts across 3 dex layouts, API 34
        // throw_dex_pc guard, API 36 SEGV in ExecuteSwitchImplCpp). The
        // extracted phases return outcomes; cancellation is rethrown HERE,
        // from a frame with no pathological handler chain, after the
        // phases' own cleanup has run.
        val state = PipelineRunState(
            taskId = taskId,
            filePath = filePath,
            backend = backend,
            maxChunkDurationSeconds = maxChunkDurationSeconds,
            streamedWithoutVad = streamedWithoutVad,
            context = context,
            coroutineScope = coroutineScope,
            listener = listener,
            threadCount = threadCount,
            resolvedProvider = resolvedProvider,
            resolvedPrompt = resolvePrompt(prompt),
            reEnsureBackend = reEnsureBackend,
            progressiveEnabled = progressiveEnabled,
            earlyPreviewActive = earlyPreviewActive,
            emitInterim = emitInterim,
            collectSamples = collectSamples,
            resumeSession = resumeSession,
            resumePrefixRows = resumePrefixRows,
            resumeBankRows = resumeBankRows,
            sessionRun = sessionRun,
            measuredSessionRun = measuredSessionRun,
        )
        preparePipelinedRun(state)
        // TASK-1363: the ONE owner of the runner compile cache's lifetime:
        // this request scope already brackets every runner chunk
        // (runPipelinedDecode invokes the backend per chunk), so the lease
        // armed here lets chunks 2..N reuse the cache chunk 1 wrote, and
        // the finally below removes it on every arm of the request
        // (success, failure, cancellation, timeout). runMutex in
        // processRequest serializes requests, so a queued second request
        // can never hold the lease this finally closes. The bracket is a
        // no-op on every other lane (the lease opens null); the whole-file
        // arm serves the runner as ONE invocation and keeps the per-call
        // temp dir instead.
        val runnerRequestCache = (backend as? LlmTranscriptionBackend)?.openRunnerRequestCache()
        try {
            return when (val outcome = runPipelinedDecode(state)) {
                is PipelineDecodeOutcome.Cancelled -> throw outcome.exception
                is PipelineDecodeOutcome.Terminal -> outcome.result
                is PipelineDecodeOutcome.Completed -> assemblePipelinedResult(state)
            }
        } finally {
            runnerRequestCache?.close()
        }
    }

    /** TASK-1075: the pipeline's setup phase: the speaker-timeline gate,
     *  the counters, the resume prefill, the crash-loop tombstone and the
     *  bankable tail. Statement order is exactly the former single
     *  method's; the phase is a regular (non-inline) suspend function so
     *  its code lives in its own DEX method. */
    private suspend fun preparePipelinedRun(state: PipelineRunState) {
        with(state) {
            // TASK-597: the streaming path's sample retention has no memory
            // budget of its own (it refuses no duration, TASK-1122 increment 4,
            // while the whole-file arm gates on min(ram/4, heap/2)); with
            // speaker labels on, every decoded
            // chunk is pinned for the whole run (64KiB/s: 115MB at 30min) and
            // applySpeakerLabels' merge allocates a second copy. Apply the SAME
            // budget: estimate the retention cost from the source duration, and
            // when it exceeds the memory-derived ceiling retain nothing; the
            // speaker pass then takes the TASK-1060.4 windowed arm, which
            // re-decodes the file. A resumed session never retains either: its
            // earlier stints' audio is gone.
            // One state var carries the arm: Retained while the chunks stay in
            // memory, replaced wholesale by Windowed at either gate, null when
            // this decode collects nothing.
            speakerTimeline = when {
                collectSamples == null -> null
                resumeSession != null -> SpeakerTimeline.Windowed(
                    SpeakerTimeline.Reason.RESUMED_SESSION, totalSamples = null, filePath)
                else -> {
                    // Both budgets derive from the same reads; taken INSIDE the
                    // branch so labels-off runs (the default) pay nothing.
                    val speakerCeilingSec = AudioDurationPolicy.ceilingSeconds(
                        AudioDurationPolicy.DecodePath.WHOLE_FILE_PCM,
                        availableMemoryBytes(context).takeIf { it > 0 },
                        MemoryReadings.maxHeapBytes().takeIf { it > 0 })
                    val sourceDurationSec = runCatching {
                        audioPreprocessor.getAudioDuration(filePath)
                    }.getOrNull()
                    if (AudioDurationPolicy.speakerPass(sourceDurationSec, speakerCeilingSec) ==
                        AudioDurationPolicy.SpeakerPass.WINDOWED
                    ) {
                        Log.i(TAG, "Speaker labels: windowed pass, audio ${sourceDurationSec?.toInt()}s exceeds the " +
                            "memory budget ${speakerCeilingSec}s (TASK-597 gate)")
                        SpeakerTimeline.Windowed(
                            SpeakerTimeline.Reason.OVER_BUDGET, totalSamples = null, filePath)
                    } else SpeakerTimeline.Retained(speakerRetainedChunks, 16000)
                }
            }
            // TASK-728: the TASK-597 gate above is metadata-based and fail-opens
            // when the container duration is unreadable; the 1.13.2 OOM crash
            // class (Moto G55, 256MB heap) dies mid-stream at the per-chunk
            // allocation. The runtime guard at the add site measures what is
            // ACTUALLY retained and drops the collection at the raw byte budget
            // (replacing the state with the windowed arm).
            // /PCM_PEAK_COPIES: the same divisor the whole-file ceiling applies,
            // so the guard trips at the same effective point as the metadata gate.
            val speakerRetentionBudgetBytes = if (speakerTimeline is SpeakerTimeline.Retained)
                AudioDurationPolicy.retentionBudgetBytes(
                    availableMemoryBytes(context).takeIf { it > 0 },
                    MemoryReadings.maxHeapBytes().takeIf { it > 0 }) / AudioDurationPolicy.PCM_PEAK_COPIES
            else 0L
            this.speakerRetentionBudgetBytes = speakerRetentionBudgetBytes

            pipelineStartMs = System.currentTimeMillis()
            chunkProcessingStartTime = System.currentTimeMillis()
            // TASK-1132: the cancel-close fallback source (lazy; see the field).
            // Covers the marathon default path AND the resumed-stint prefill
            // (the builder seeds from the prefix rows, so a cancelled resume
            // keeps the stitched whole, not just this stint's tail).
            publishRunAccumulatedText(taskId) { state.accumulatedText.toString() }

            // ---- TASK-1037 (GH #190) phase 3: the resumable-session state ----
            // One nullable row reference is the whole switch: null (every short
            // run, and every ineligible origin) keeps this function on its
            // former path; a row turns the delivery helper into the checkpoint
            // sink, seeds the accumulators from the store (the prefill), and
            // starts the decode at the contiguous-prefix end via phase 1's
            // startOffsetSamples.
            activeSession = resumeSession
            if (activeSession != null) runIsSessionRun = true
            // The global sample cursor: seeded with the resume offset so cue
            // times are global by construction (the plan's "nearly free"
            // stitching: seeding decodedSeconds makes the cues global without
            // any join arithmetic) and advanced per chunk below. decodedSeconds
            // above stays the global seconds view of the same cursor.
            // THIS stint's own decoded audio, the calibration dividend: a
            // resumed stint must never divide its compute time by the whole
            // file's audio (the per-stint calibration rule).
            sessionBaseComputeMs = resumeSession?.accumulatedComputeMs ?: 0L
            // The prefix rows the resumed stint prefills from (empty on a fresh
            // run). Passed DOWN from the dispatch site: ONE chunk-store read per
            // resume request feeds the completeness decision, the prefill content
            // and the offset (the walk rule lives once, in
            // [SessionDao.contiguousPrefixRows]; the simplify round removed the
            // orchestrator's second copy and the duplicate read it caused).
            // TASK-1065: blanks inside the prefix have rows now, so the resume
            // never re-runs them; they stay in the reported stint counts below.
            // A crash-loop tombstone is an empty row too and cannot be told
            // apart, hence the cap at the stored blank count.
            // TASK-1105 review: true when this stint continued a paused run
            // (prefix PCM gone, its blanks unprobed here).
            resumedStint = resumeSession != null
            // TASK-873: the seam-fusion state for a native-label producer
            // (VibeVoice's literal "Speaker N:" lines restart at every chunk seam,
            // one Conversation per transcribeAudio call). Null on every
            // non-emitting backend: Gemma text passes through untouched. The gate
            // reads the RUN's backend once per stint (the producer of every chunk
            // this arm lands; the loaded path cannot change mid-stream, the same
            // stability the TASK-872 post-pass gate leans on).
            seamFuser =
                if (backend.emitsNativeSpeakerLabels) NativeSpeakerLabelSeamFuser() else null
            if (resumeSession != null) {
                val prefillRows = resumePrefixRows
                val prefixEnd = prefillRows.lastOrNull()?.endSample ?: 0L
                resumeOffsetSamples = prefixEnd
                prefillRows.forEach { row ->
                    val text = row.text.trim()
                    // TASK-873: prefix rows are checkpointed in the fused form; the
                    // stint rebuilds the fusion MAPPING from them (the rank rule)
                    // so the first live chunk's seam decision matches the
                    // uninterrupted run's numbering for the continuation rule.
                    // The uniform-restart guard's state is NOT rebuildable from
                    // fused text (the fuser's KDoc states the divergence and the
                    // escape); the resumed stint re-locks the cast after one
                    // repeated restart.
                    seamFuser?.advanceFromFused(text)
                    if (text.isNotEmpty()) {
                        if (accumulatedText.isNotEmpty()) accumulatedText.append(' ')
                        accumulatedText.append(text)
                    }
                    row.cuesJson?.let { segments.addAll(TimedSegmentsConverter.fromJson(it)) }
                    row.confidence?.let { minConfidence = aggregateConfidence(minConfidence, it.toFloat()) }
                    if (detectedLang == null) detectedLang = row.detectedLanguage
                }
                processedChunks += prefillRows.size
                failedChunks += resumeSession.failedChunkCount
                // TASK-1077 counter law seeding: the stored failed count IS the
                // unresolved missing-chunk count at last write (checkpointChunk
                // writes exactly this value), and the banked tail's blank rows
                // are real TASK-1065 blanks this stint will bank and count, so
                // they leave the seed (tombstones are always inside the prefix,
                // never in the tail).
                unresolvedFailures = resumeSession.failedChunkCount
                // TASK-1077: the seed gaps past the prefix, read off the banked
                // tail's own row breaks: [prefixEnd, firstBankRow.start) plus
                // (row[i].end, row[i+1].start) at each break. A chunk attempt
                // inside a gap is a heal-or-refail of INHERITED missing content,
                // never a new failure; a gap the grid never reproduces exactly
                // stays unresolved (the conservative branch). The same single
                // pass over the sorted tail collects the blank rows into
                // pendingTailBlanks.
                // The DAO returns chunk rows ORDER BY startSample ASC (the fake
                // in tests keeps the same contract), so no defensive sort here.
                var gapCursor = prefixEnd
                resumeBankRows.forEach { row ->
                    if (row.startSample > gapCursor) seedGapRanges.add(SeedGap(gapCursor, row.startSample, 0))
                    if (row.endSample > gapCursor) gapCursor = row.endSample
                    if (row.text.isBlank()) pendingTailBlanks.add(row.startSample to row.endSample)
                }
                distributeFailureShares(seedGapRanges, resumeSession.failedChunkCount)
                // TASK-1077 blank law (code review 2026-12-07): the seed removes
                // the tail's blank rows (this stint re-counts each one it banks),
                // and the CHECKPOINT adds back the ones still unconsumed, so a
                // stint that parks before reaching the tail persists the stored
                // count unchanged instead of compounding the subtraction. The
                // count is taken AFTER the single pass above populated the list
                // (a capture before it read 0 and silently dropped the term).
                blankChunks += resumeSession.blankChunkCount - pendingTailBlanks.size
                prefixBlankRows = minOf(prefillRows.count { it.text.isBlank() }, resumeSession.blankChunkCount)
                retriedChunks += resumeSession.retriedChunkCount
                decodedSamplesGlobal = prefixEnd
                decodedSeconds = prefixEnd / SESSION_SAMPLE_RATE.toDouble()
                // The state machine's "PAUSED_* + Resume -> ACTIVE": re-entering
                // work rewrites the row state before any chunk decodes, so a
                // death during THIS stint is classifiable as in-flight again.
                activeSession = resumeSession.copy(
                    state = TranscriptionSessionEntity.STATE_ACTIVE,
                    updatedAtMs = System.currentTimeMillis())
                runCatching { sessionDao.upsertSession(activeSession!!) }
                // Phase 4: this stint is pausable from its first boundary.
                setActiveSessionTaskId(taskId)
                Log.i(TAG, "Session resume: taskId=$taskId offset=$prefixEnd samples " +
                    "(${prefillRows.size} prefilled chunks, ${accumulatedText.length} chars)")
            }
            // TASK-1043: the stint view of the chunk counters, derived (the
            // same captured-base idiom as sessionBaseComputeMs above) rather
            // than carried as a second lockstep pair. The majority-failed park
            // guard at stream end divides the stint view, not the cumulative
            // pair: inherited failures lie after the contiguous prefix, so a
            // healthy resumed stint re-runs and succeeds them, and a cumulative
            // ratio could never clear once inherited failures passed half the
            // file (a clean resume would park forever). The success funnel
            // reports the stint views for the same reason: ranges the resume
            // re-runs (failures, blanks, retries) must not double-count against
            // their seeded inherited totals.
            // TASK-1044: tombstones this stint wrote (permanent skips). They
            // count as UNRESOLVED content at delivery (a skipped range is
            // missing audio) but never in the majority-failed park ratio: a
            // tombstone is a deliberate skip, not engine poisoning.
            stintProcessedBase = processedChunks
            stintFailedBase = failedChunks
            stintBlankBase = blankChunks - prefixBlankRows
            stintRetriedBase = retriedChunks

            // TASK-1075: the chunk-delivery helpers (consumeTailBlankOverlap,
            // checkpointChunk, probeBlankChunk, recordBlankChunk,
            // deliverDecodedChunk, popHeldEmpty) are member extensions on
            // [PipelineRunState] now, declared below beside the phases; their
            // bodies moved verbatim.

            // TASK-512: RAM at REQUEST time (a completion-time read would report
            // the post-run state, not the constraint the path ran under).
            availableRamBytes = runCatching {
                MemoryReadings.availableRamBytes(context)
            }.getOrNull()

            // TASK-1037: the crash-loop guard, BEFORE the decode call because its
            // outcome IS the decode's start offset. Two consecutive native-crash
            // deaths WITHOUT a landing chunk (the counter's meaning: the recovery
            // pass increments on a native-crash verdict, the checkpoint sink
            // resets on progress) mean the chunk at the current prefix end kills
            // the engine every time (the issue #26 NNAPI class). Skip that chunk's
            // range: a tombstone chunk row (empty text, counted as failed) records
            // the skip, keeps the contiguous-prefix walk intact, and the decode
            // starts past it. The skip is chunk-cap-sized, the same range the
            // stint that kept crashing would have fed the engine.
            if ((resumeSession?.crashAtOffsetCount ?: 0) >= CRASH_LOOP_SKIP_THRESHOLD) {
                val chunkSamples = maxChunkDurationSeconds.toLong() * SESSION_SAMPLE_RATE
                val totalSamples = runCatching { audioPreprocessor.getAudioDuration(filePath) }
                    .getOrNull()?.let { (it * SESSION_SAMPLE_RATE).toLong() }
                    ?: resumeSession!!.totalOutputSamples
                    ?: Long.MAX_VALUE
                // TASK-1128 review F6: a measured-engage session's stored total
                // is the tag's under-reporting claim (GH #91 class), and the
                // live duration read above can throw or lie the same way.
                // Parked PAST the claim, the subtraction goes non-positive and
                // the old zero-floor wrote a zero-width tombstone, leaving the
                // decode retrying the same engine-poisoned offset forever.
                // Floor the collapsed case at one chunk-cap; a positive
                // remaining (every honest total) keeps its exact skip.
                val diff = totalSamples - resumeOffsetSamples
                val remaining = if (diff > 0L) diff else chunkSamples
                val skipSamples = minOf(chunkSamples, remaining)
                val tombstoneEnd = resumeOffsetSamples + skipSamples
                runCatching {
                    sessionDao.insertChunk(SessionChunkEntity(
                        taskId = taskId,
                        startSample = resumeOffsetSamples,
                        endSample = tombstoneEnd,
                        text = "",
                    ))
                    activeSession = activeSession!!.copy(
                        // TASK-1077 counter law: the tombstone is a NEW unresolved
                        // range (unresolvedFailures + 1), never the cumulative
                        // failedChunks the stint-local park ratio rides.
                        failedChunkCount = unresolvedFailures + 1,
                        crashAtOffsetCount = 0,
                        updatedAtMs = System.currentTimeMillis(),
                    )
                    sessionDao.upsertSession(activeSession!!)
                }.onFailureRethrowingCancel {
                    Log.w(TAG, "Crash-loop tombstone write failed; decoding from the crash offset anyway", it)
                }
                // TASK-1044 single-writer rule: the row write above is the
                // immediate view; the LOCAL cumulative is the durable one (the
                // checkpoint sink rides it onto every later row write, so the
                // +1 survives instead of being reverted by the first
                // checkpoint's stale seed). The tombstone marker rides the
                // count's sidecar so the park ratio can exclude it.
                failedChunks++
                unresolvedFailures++
                stintTombstonedChunks++
                Log.w(TAG, "Crash-loop guard: skipping engine-poisoned chunk at $resumeOffsetSamples " +
                    "($skipSamples samples, tombstone written); decode resumes at $tombstoneEnd")
                resumeOffsetSamples = tombstoneEnd
                decodedSamplesGlobal = tombstoneEnd
                decodedSeconds = tombstoneEnd / SESSION_SAMPLE_RATE.toDouble()
            }

            // TASK-1077: the bankable tail, keyed by the CURRENT grid's chunk
            // start. Built AFTER the crash-loop tombstone arm above: the
            // tombstone row starts at the OLD prefix end and must never bank.
            bankable = resumeBankRows
                .filter { it.startSample >= resumeOffsetSamples }
                .associateBy { it.startSample }
        }
    }

    /**
     * TASK-1043 simplify round: the ONE construction of the park sentinel's
     * snapshot fields (previously three verbatim copies: boundary pause,
     * decode shortfall, majority failed). Reads the run state at call time,
     * which is what every park site wants. TASK-1075: a member extension on
     * [PipelineRunState], so every call site below reads unchanged.
     */
    private fun PipelineRunState.sessionPausedNow() = SessionPaused(
        accumulatedText = accumulatedText.toString(),
        decodedSeconds = decodedSeconds,
        totalDurationSeconds = totalDurationSeconds,
    )

    /**
     * TASK-1077 blank law: consumes the pending blank tail rows a
     * resolved chunk range overlaps (a banked blank consumes its own row
     * at the bank arm; a re-decoded blank consumes via recordBlankChunk;
     * text over a stored blank consumes here). Failures never consume.
     * TASK-1075: a former local of [processPipelinedAudio], promoted to a
     * member extension on [PipelineRunState]; body unchanged.
     */
    private fun PipelineRunState.consumeTailBlankOverlap(startSample: Long, endSample: Long) {
        pendingTailBlanks.removeIf { blank ->
            blank.first < endSample && blank.second > startSample
        }
    }

    /** TASK-1037: one chunk-row insert plus the session counters IS the checkpoint. */
    private suspend fun PipelineRunState.checkpointChunk(row: SessionChunkEntity) {
        val session = activeSession ?: return
        runCatching {
            sessionDao.insertChunk(row)
            val now = System.currentTimeMillis()
            sessionDao.upsertSession(session.copy(
                state = TranscriptionSessionEntity.STATE_ACTIVE,
                totalOutputSamples = session.totalOutputSamples ?: row.endSample,
                accumulatedComputeMs = sessionBaseComputeMs + (now - pipelineStartMs),
                // TASK-1077 counter law: the store carries the UNRESOLVED
                // missing-chunk count at last write, not the cumulative
                // failedChunks (healed gaps and banked tails must not
                // keep failing forward across resumes).
                failedChunkCount = unresolvedFailures,
                blankChunkCount = blankChunks + pendingTailBlanks.size,
                retriedChunkCount = retriedChunks,
                crashAtOffsetCount = 0,
                updatedAtMs = now,
            ).also { activeSession = it })
        }.onFailureRethrowingCancel {
            // A failed checkpoint degrades to today's behavior (the
            // chunk is in memory; the final result is unaffected; a
            // later resume simply re-decodes this chunk's range).
            Log.w(TAG, "Session checkpoint failed for chunk starting at ${row.startSample}", it)
        }
    }

    /**
     * TASK-1105 (Daniel-OS01 c6f68716): probes [samples] (this chunk's
     * own PCM, alive here, decoded inline on this collector) for speech,
     * while the run is still all-blank. Probing stops once a blank chunk
     * may hold speech or any chunk produced text: either way the run can
     * no longer end as "No speech detected".
     */
    private suspend fun PipelineRunState.probeBlankChunk(samples: FloatArray) {
        if (blankChunksSpeechless && accumulatedText.isEmpty()) {
            blankChunksSpeechless = isSpeechlessAfterBlankDecode(
                context, samples, threadCount, resolvedProvider)
            probedBlankChunks++
        }
    }

    /**
     * TASK-1065 + TASK-1105: the blank chunk is counted, checkpointed
     * with an empty row (the crash-loop tombstone shape, so the
     * contiguous-prefix walk continues past it), and fed to the
     * speechless probe, so the two blank bookkeepings cannot drift.
     */
    private suspend fun PipelineRunState.recordBlankChunk(
        startSample: Long,
        endSample: Long,
        samples: FloatArray,
        tr: TranscriptionResult? = null,
    ) {
        // TASK-1077 blank law (simplify round): a blank landing over a
        // stored blank tail row re-counts what the seed subtracted, so
        // the overlapped row is consumed HERE (resolved outcome), never
        // upfront: a failed decode keeps the row pending and the stored
        // count unchanged.
        consumeTailBlankOverlap(startSample, endSample)
        blankChunks++
        checkpointChunk(SessionChunkEntity(
            taskId = taskId, startSample = startSample, endSample = endSample, text = "",
            confidence = tr?.confidence?.toDouble(), detectedLanguage = tr?.detectedLanguage))
        probeBlankChunk(samples)
    }

    /**
     * The one delivery of a decoded non-blank chunk into the stream
     * state (TASK-673's pipeline arm of the offline partials contract;
     * see processProgressiveSegments' KDoc): accumulated text, cues, the
     * interim row write, and the interim emission. [interimSubText] null
     * suppresses the emission: the ladder-recovered held chunk lands one
     * stream event late, after the chunk that followed it already
     * emitted, so it only refreshes the row. Confidence/language
     * aggregation stays at the fold sites, which aggregate blanks too.
     */
    private suspend fun PipelineRunState.deliverDecodedChunk(
        tr: TranscriptionResult,
        chunkIndex: Int,
        startMs: Long,
        endMs: Long,
        startSample: Long,
        endSample: Long,
        interimSubText: String?,
    ) {
        // TASK-1077 (simplify round): the heal and the blank-overlap
        // consumption live HERE, before the checkpoint below, so every
        // text-delivery site (the direct arm, the retry arm, and the
        // TASK-664 ladder's recovered held chunk) resolves inherited
        // missing content identically and the counters never persist a
        // chunk stale.
        unresolvedFailures -= consumeSeedGapHeal(seedGapRanges, startSample, endSample)
        consumeTailBlankOverlap(startSample, endSample)
        val rawTrimmed = tr.text.trim()
        // TASK-873: the fusion lands HERE, at the one join seam, before
        // anything downstream reads the text: the accumulated text, the
        // cue, the checkpoint row and the interim surfaces all carry the
        // same globally numbered form, so numbers already shown mid-run
        // never flip later (the streaming placement's reason; a
        // final-text pass would rewrite text the PROCESSING row already
        // displayed). A null fuser is a non-emitting backend: untouched.
        val trimmed = seamFuser?.fuseChunk(rawTrimmed) ?: rawTrimmed
        if (accumulatedText.isNotEmpty()) accumulatedText.append(' ')
        accumulatedText.append(trimmed)
        // TASK-851 invariant: NO anchors here, deliberately. This arm
        // hardcodes enableVad=false (below), so its chunks are
        // contiguous decoded windows and the flat shift from the
        // accumulated decoded seconds is exact; if VAD ever runs on
        // this stream, the chunks arrive silence-STRIPPED and this site
        // must learn anchors before its cues can stay on the timeline.
        val chunkCues = cuesForChunk(tr.tokens, trimmed, startMs, endMs)
        segments.addAll(chunkCues)
        // TASK-1037: the checkpoint sink. One chunk-row insert IS the
        // checkpoint (the resume offset is the contiguous prefix's end,
        // so text and offset cannot drift apart); the session upsert
        // rides the counters and compute time so a death right after
        // this line loses nothing the resume would need. The crash-at-
        // offset counter RESETS on any checkpointed chunk: progress at
        // the offset proves the offset is not engine-poisoned (the
        // counter counts consecutive deaths without a landing chunk,
        // which is exactly "deaths at the same contiguousPrefixEnd").
        checkpointChunk(SessionChunkEntity(
            taskId = taskId,
            startSample = startSample,
            endSample = endSample,
            text = trimmed,
            cuesJson = chunkCues.takeIf { it.isNotEmpty() }
                ?.let { TimedSegmentsConverter.toJson(it) },
            confidence = tr.confidence?.toDouble(),
            detectedLanguage = tr.detectedLanguage,
        ))
        updateInterimResult(taskId, accumulatedText.toString(), writeRow = emitInterim)
        if (interimSubText != null && progressiveEnabled && emitInterim) {
            listener.onInterimResult(
                contentText = trimmed,
                bigText = trimmed,
                subText = interimSubText,
                chunkIndex = chunkIndex,
                chunkText = trimmed,
                totalChunks = expectedChunkCount
            )
        }
    }

    /**
     * Resolves and clears the held empty chunk (if any) against
     * [nextChunk]'s head overlap; the clear-and-resolve pair is stated
     * here once, so no call site can resolve a held chunk without
     * clearing it (or vice versa). A spent ladder leaves the chunk an
     * honest blank; only a wedge throws.
     */
    private suspend fun PipelineRunState.popHeldEmpty(
        nextChunk: FloatArray?,
        /** TASK-1409 B1: the pipeline's per-file decode (the rungs decode
         *  under the file's decided language); null = the plain per-call
         *  decode (the pre-B1 shape, non-gated backends). */
        decode: (suspend (FloatArray) -> Result<TranscriptionResult>)? = null,
    ) {
        val held = heldEmpty ?: return
        heldEmpty = null
        retriedChunks++
        // TASK-696: routed through recoverEmptyChunk so this ladder
        // shares the one Outcome-to-Result mapping (the direct
        // EmptyChunkRecovery.recover call here was the fourth ladder site
        // the wrapper-only grep missed).
        val outcome = recoverEmptyChunk(
            chunk = held.samples,
            sampleRate = held.sampleRate,
            previousChunk = held.previousSamples,
            nextChunk = nextChunk,
        ) { feed ->
            decode?.invoke(feed)
                ?: backend.transcribeAudio(samples = feed, sampleRate = held.sampleRate, prompt = resolvedPrompt)
        }
        val tr = outcome?.getOrNull()
        if (tr != null) {
            deliverDecodedChunk(tr, held.index, held.startMs, held.endMs, held.startSample, held.endSample, interimSubText = null)
            minConfidence = aggregateConfidence(minConfidence, tr.confidence)
            if (detectedLang == null) detectedLang = tr.detectedLanguage
            Log.i(TAG, "Pipeline chunk ${held.index + 1} recovered by the empty-chunk ladder (${tr.text.trim().length} chars)")
            return
        }
        outcome?.exceptionOrNull()?.let { throw WedgeAbortException(it, retriedChunks) }
        recordBlankChunk(held.startSample, held.endSample, held.samples)
        Log.i(TAG, "Pipeline chunk ${held.index + 1} stayed empty after the recovery ladder")
    }


    /**
     * TASK-1075: the pipeline's decode phase: the stream, the collect loop
     * and the two post-stream parks, wrapped in exactly the former
     * try/catch shape. The catches convert to [PipelineDecodeOutcome]:
     * cancellation is carried out, never rethrown from here (the small
     * caller rethrows), and the pause-affordance disarm finally covers
     * every exit exactly as before.
     */
    private suspend fun runPipelinedDecode(state: PipelineRunState): PipelineDecodeOutcome {
        try {
            with(state) {
                // TASK-1041: on a resume (offset > 0) the remaining input is
                // remuxed into packet-level segments and each decodes from its
                // own zero with a bounded overlap+discard head (O(remaining +
                // ~30s), replacing the O(offset) decode-and-discard); the
                // wrapper emits the same one-header stream shape, so the
                // checkpoint ledger, the cursor bookkeeping and the crash-loop
                // tombstone (which already adjusted resumeOffsetSamples above)
                // see no change. A zero offset (every fresh run) keeps the
                // direct prepareAudioStream call: the segmented arm has nothing
                // to offer it, and the call shape stays the one every existing
                // consumer and test knows.
                val decodedStream = if (resumeOffsetSamples > 0) {
                    audioPreprocessor.prepareSessionResumedStream(
                        inputPath = filePath,
                        maxChunkDurationSeconds = maxChunkDurationSeconds,
                        resumeOffsetSamples = resumeOffsetSamples,
                        context = context,
                        availableRamBytes = availableRamBytes,
                        maxHeapBytes = MemoryReadings.maxHeapBytes(),
                    )
                } else {
                    audioPreprocessor.prepareAudioStream(
                        inputPath = filePath,
                        maxChunkDurationSeconds = maxChunkDurationSeconds,
                        context = context,
                        enableVad = false,
                        availableRamBytes = availableRamBytes,
                        maxHeapBytes = MemoryReadings.maxHeapBytes(),
                    )
                }
                decodedStream.collect { event ->
                    when (event) {
                        is AudioPreprocessor.StreamEvent.Header -> {
                            totalDurationSeconds = event.header.totalDurationSeconds
                            expectedChunkCount = event.header.expectedChunkCount
                            updateAudioDuration(taskId, event.header.totalDurationSeconds)
                            // TASK-1037: the session ENGAGE (fresh runs only; a
                            // resumed stint has its row already). A pipelined run
                            // at least SESSION_MIN_SECONDS long, from an eligible
                            // origin, freezes its identity into a session row
                            // BEFORE any chunk decodes, so a kill from the very
                            // first chunk on is recoverable. The probe decided
                            // eligibility from the same metadata; the header is
                            // the decoded-value authority but can only CONFIRM
                            // candidacy (the dispatch's sessionRun), never
                            // create it: a failed probe means no session.
                            if (activeSession == null && sessionRun != null &&
                                event.header.totalDurationSeconds >= AudioDurationPolicy.SESSION_MIN_SECONDS &&
                                sessionStoreHasFreeSpace(context)
                            ) {
                                activeSession = engageEntity(
                                    identity = sessionRun,
                                    taskId = taskId,
                                    filePath = filePath,
                                    // Simplify review F2: the RESOLVED prompt is
                                    // frozen at the engage, so a resumed stint runs
                                    // under the first stint's prompt, never the
                                    // current settings prompt (the frozen-identity
                                    // invariant the plan demands).
                                    prompt = resolvedPrompt,
                                    backendId = backend.id,
                                    modelPath = modelPathForBackend(backend.id),
                                    chunkCapSeconds = maxChunkDurationSeconds,
                                    totalOutputSamples =
                                        (event.header.totalDurationSeconds * SESSION_SAMPLE_RATE).toLong()
                                            .takeIf { it > 0L },
                                    computeMs = 0,
                                )
                                runCatching { sessionDao.upsertSession(activeSession!!) }
                                // The seed disarm flips HERE, not only at resume
                                // entry (simplify round: the fresh-engage path
                                // missed it, so a first-stint session run armed
                                // the interrupted-run dialog's seed, the exact
                                // TASK-602 class the plan's correction 1 bans).
                                runIsSessionRun = true
                                // Phase 4: same-site pausable tracking (the
                                // engage and the gate must not disagree).
                                setActiveSessionTaskId(taskId)
                                Log.i(TAG, "Session engaged: taskId=$taskId backend=${backend.id} " +
                                    "total=${event.header.totalDurationSeconds}s")
                            }
                            Log.i(TAG, if (expectedChunkCount > 0)
                                "Pipeline: expecting $expectedChunkCount chunks, ${event.header.totalDurationSeconds}s"
                            else
                                "Pipeline: unknown chunk count (no duration metadata), ${event.header.totalDurationSeconds}s")
                        }
                        is AudioPreprocessor.StreamEvent.Chunk -> {
                            val chunk = event.chunk
                            // TASK-1037: the cooperative-pause boundary. A native
                            // decode cannot be interrupted, so the flag is
                            // honored BETWEEN chunks (phase 4's UI shows
                            // "Pausing..." until the in-flight chunk lands; the
                            // TEST_SPI op in phase 3 writes the same flag). The
                            // sentinel is consumed at ONE site in
                            // processRequestInner, before any error surface.
                            if (activeSession != null && sessionPauseRequested.remove(taskId)) {
                                // A lying tag (GH #91 class) puts the header's
                                // claim UNDER the decoded count; "decoded 1850s
                                // of 1200s" reads as nonsense, so the over-claim
                                // case prints the decoded value alone.
                                val pauseProgress = if (decodedSeconds > totalDurationSeconds)
                                    "decoded at least ${decodedSeconds}s"
                                else
                                    "decoded ${decodedSeconds}s of ${totalDurationSeconds}s"
                                Log.i(TAG, "Session pause honored at chunk boundary ($pauseProgress)")
                                // Phase 4 device proof: the sentinel must NOT be
                                // thrown directly out of the collect lambda: the
                                // decode stream's consumer block wraps any
                                // non-cancellation Exception into
                                // ConversionFailed (the first device round
                                // misreported the pause as "Pipeline failed:
                                // Conversion failed: transcription session
                                // paused"). Escape with a CancellationException
                                // (which the stream rethrows unwrapped) and hand
                                // the real sentinel over through the local; the
                                // dedicated catch below converts it back.
                                pauseSentinel = sessionPausedNow()
                                throw CancellationException("session-pause-boundary")
                            }
                            if (speakerTimeline is SpeakerTimeline.Retained) {
                                // TASK-728 runtime guard: drop the collection at
                                // the budget instead of OOM-ing mid-stream; the
                                // pass takes the windowed arm (same as the
                                // metadata gate, but measured, so unreadable
                                // durations are covered too).
                                val chunkBytes = chunk.samples.size * Float.SIZE_BYTES.toLong()
                                if (speakerRetainedBytes + chunkBytes > speakerRetentionBudgetBytes) {
                                    speakerTimeline = SpeakerTimeline.Windowed(
                                        SpeakerTimeline.Reason.RETENTION_ABANDONED,
                                        totalSamples = null, filePath)
                                    Log.i(TAG, "Speaker labels: windowed pass, retention dropped at ${speakerRetainedBytes / MB}MB: " +
                                        "over the ${speakerRetentionBudgetBytes / MB}MB memory budget (TASK-728 guard)")
                                    // The list outlives the state swap (the
                                    // collect lambda captures it): release the
                                    // chunks here, or the guard frees nothing.
                                    speakerRetainedChunks.clear()
                                    speakerRetainedBytes = 0L
                                } else {
                                    speakerRetainedChunks.add(chunk.samples)
                                    speakerRetainedBytes += chunkBytes
                                    speakerSampleRate = chunk.sampleRate
                                }
                            }
                            processedChunks++
                            // TASK-1037: the sample cursor advances first (the
                            // chunk's range), then the seconds view derives from
                            // it, so cue times and checkpoint sample offsets are
                            // two views of one counter and cannot drift.
                            val chunkStartSample = decodedSamplesGlobal
                            val chunkStartMs = (decodedSeconds * 1000).toLong()
                            decodedSamplesGlobal += chunk.samples.size.toLong()
                            decodedSeconds = decodedSamplesGlobal.toDouble() / chunk.sampleRate
                            val chunkEndMs = (decodedSeconds * 1000).toLong()
                            val chunkEndSample = decodedSamplesGlobal
                            val chunkReceiveMs = System.currentTimeMillis() - pipelineStartMs
                            // TASK-1128 (GH #91 class): the MEASURED engage. The
                            // dispatch probe and the header read the container
                            // through different code paths, so a tag that
                            // under-reports can leave the header arm declining
                            // a marathon run; the decoded sample counter crosses
                            // the threshold the claim denied, and the session
                            // engages HERE. The !runIsSessionRun gate makes this
                            // the FALLBACK only: a header engage that already
                            // fired leaves this arm inert. The
                            // ledger then starts at this boundary, not sample 0,
                            // so a later resume's contiguous-prefix walk finds
                            // the head gap and re-decodes from the start
                            // (correct text; the pre-engage compute spent
                            // twice). The armed recovery seed is cleared at the
                            // engage: from here the park surface owns recovery,
                            // and a killed session must not also raise the
                            // interrupted-run dialog (the TASK-602 class the
                            // header arm's ordering rule bans).
                            if (activeSession == null && !runIsSessionRun &&
                                measuredSessionRun != null &&
                                decodedSeconds >= AudioDurationPolicy.SESSION_MIN_SECONDS &&
                                sessionStoreHasFreeSpace(context)
                            ) {
                                val now = System.currentTimeMillis()
                                activeSession = engageEntity(
                                    identity = measuredSessionRun,
                                    taskId = taskId,
                                    filePath = filePath,
                                    prompt = resolvedPrompt,
                                    backendId = backend.id,
                                    modelPath = modelPathForBackend(backend.id),
                                    chunkCapSeconds = maxChunkDurationSeconds,
                                    // The claim the lie made, inert by
                                    // construction: the decode is already past
                                    // it, so the equality-keyed completing arm
                                    // can never match it, and the sink only
                                    // writes a null total. The COMPLETING
                                    // transition rewrites the actual total.
                                    totalOutputSamples = (totalDurationSeconds * SESSION_SAMPLE_RATE).toLong()
                                        .takeIf { it > 0L },
                                    computeMs = now - pipelineStartMs,
                                )
                                runCatching { sessionDao.upsertSession(activeSession!!) }
                                runIsSessionRun = true
                                setActiveSessionTaskId(taskId)
                                clearRecoverySeed(taskId)
                                Log.i(TAG, "Session engaged at measured ${decodedSeconds}s " +
                                    "(claimed ${totalDurationSeconds}s): taskId=$taskId backend=${backend.id}")
                            }
                            // TASK-1037: the chunk-0 logic keys on the GLOBAL
                            // offset being zero, not the stint-local index: a
                            // resumed stint's chunk 0 is mid-file (the early
                            // preview would regress the row's accumulated text
                            // to a tail fragment, and the TTFT line would lie).
                            val isGlobalChunkZero = chunk.chunkIndex == 0 && chunkStartSample == 0L
                            if (isGlobalChunkZero) {
                                firstChunkDecodeMs = chunkReceiveMs
                                firstChunkInferStartMs = System.currentTimeMillis()
                                Log.i(TAG, "PERF: pipeline first chunk decoded in ${firstChunkDecodeMs}ms")
                            }
                            Log.d(TAG, "Pipeline: transcribing chunk ${chunk.chunkIndex} (${chunk.samples.size} samples)")
                            // One label for both the success and retry emissions; the
                            // suffix helper hides the total once the decoded stream
                            // passes the metadata-derived estimate (TASK-449).
                            val chunkLabel = "Chunk ${chunk.chunkIndex + 1}${AudioPreprocessor.chunkTotalSuffix(expectedChunkCount, chunk.chunkIndex)}"

                            // TASK-664: resolve the held chunk now that this
                            // chunk's head can serve as its next-neighbor overlap,
                            // BEFORE this chunk decodes so transcript order
                            // survives.
                            // TASK-1409 B1 (simplify): the plan resolves FIRST,
                            // so popHeldEmpty and every decode below read a
                            // non-null plan on every chunk (the old order
                            // relied on heldEmpty being null before chunk 0).
                            if (filePlan == null) {
                                filePlan = planFileLanguageDecode(
                                    backend, listOf(chunk.samples), chunk.sampleRate, resolvedPrompt,
                                    reEnsureBackend, context, rowSwitchStamp(taskId),
                                    { dir ->
                                        rowPackNameUpdater(taskId, context)(dir)
                                        // TASK-1409 B1-fix2 (review rule 4): an
                                        // engaged session's frozen model path
                                        // FOLLOWS the pack that decodes. The
                                        // header engage froze the saved path
                                        // before this plan ran, and a switch
                                        // moves the saved path: an unmoved
                                        // freeze refused every later resume
                                        // with "no longer available at its
                                        // frozen path".
                                        activeSession = activeSession?.copy(modelPath = dir)
                                        runCatching {
                                            sessionDao.updateModelPath(
                                                taskId, dir, System.currentTimeMillis())
                                        }.onFailureRethrowingCancel()
                                    },
                                ).getOrElse { error -> throw FileLanguageRefused(error) }
                            }
                            popHeldEmpty(nextChunk = chunk.samples, decode = filePlan?.decode)

                            // TASK-186: early preview. Before the full chunk 0
                            // decodes (the slowest single decode of the run),
                            // transcribe a short head of it and surface the text
                            // as a labeled interim. Strictly read-only for the
                            // run: no accumulatedText, no cues, no chunk
                            // accounting, no chunk-nav state; the preview is not
                            // a chunk and nothing below renumbers. The real
                            // chunk 0 delivery replaces every surface the
                            // preview touches.
                            // TASK-1409 B1: the preview rides the file's language
                            // plan like every other decode of the run.
                            if (isGlobalChunkZero) {
                                EarlyPreviewPolicy.previewSeconds(
                                    enabled = earlyPreviewActive,
                                    pipelineChunkSeconds = maxChunkDurationSeconds,
                                    expectedChunkCount = expectedChunkCount,
                                    chunk0Samples = chunk.samples.size,
                                    chunk0SampleRate = chunk.sampleRate,
                                )?.let { previewSeconds ->
                                    val headSamples = chunk.sampleRate * previewSeconds
                                    filePlan!!.decode(chunk.samples.copyOf(headSamples))
                                        .map { tr ->
                                            tr.text.trim().takeIf { text -> text.isNotEmpty() }
                                        }.onFailureRethrowingCancel {
                                            // A non-cancel failure just skips the
                                            // preview, never the run, matching the
                                            // unguarded main decode beside it.
                                        }.getOrNull()?.let { previewText ->
                                            updateInterimResult(taskId, previewText, advanceThrottle = false)
                                            listener.onPreviewResult(previewText)
                                        }
                                }
                            }

                            val bankedRow = bankable[chunkStartSample]
                                ?.takeIf { it.endSample == chunkEndSample }
                            if (bankedRow != null) {
                                val bankedText = bankedRow.text.trim()
                                // TASK-873: the banked row was checkpointed fused;
                                // only the fusion state advances (the text already
                                // carries global numbers), so the next decoded
                                // chunk's seam decision compares against it.
                                seamFuser?.advanceFromFused(bankedText)
                                if (bankedText.isNotEmpty()) {
                                    if (accumulatedText.isNotEmpty()) accumulatedText.append(' ')
                                    accumulatedText.append(bankedText)
                                } else {
                                    blankChunks++
                                    pendingTailBlanks.removeIf { it.first == chunkStartSample }
                                }
                                bankedRow.cuesJson?.let {
                                    segments.addAll(TimedSegmentsConverter.fromJson(it))
                                }
                                bankedRow.confidence?.let {
                                    minConfidence = aggregateConfidence(minConfidence, it.toFloat())
                                }
                                if (detectedLang == null) detectedLang = bankedRow.detectedLanguage
                                updateInterimResult(taskId, accumulatedText.toString(), writeRow = emitInterim)
                            } else {
                                // TASK-1077 (code review): the calibration dividend
                                // counts DECODED audio only; a banked chunk (the
                                // arm above) never reaches here, so a stint that
                                // banks most of the tail cannot record a multiple
                                // of the backend's real throughput.
                                stintDecodedSamples += chunk.samples.size.toLong()
                            // TASK-698: silent stretch like the other arms' chunk
                            // decodes (partials fire between chunks, not within).
                            // TASK-699 stage 2: the run-level span covers it.
                            val chunkResult = filePlan!!.decode(chunk.samples)
                            chunkResult.fold(
                                onSuccess = { tr ->
                                    if (tr.text.isNotBlank()) {
                                        deliverDecodedChunk(tr, chunk.chunkIndex, chunkStartMs, chunkEndMs, chunkStartSample, chunkEndSample, chunkLabel)
                                    } else if (emptyChunkRecoveryEnabled && chunk.samples.isNotEmpty()) {
                                        // TASK-664: hold the empty chunk one
                                        // stream event; its ladder runs once the
                                        // next chunk's head exists. The previous
                                        // neighbor is captured NOW: by resolution
                                        // time previousSamples has moved on (and
                                        // for a single-chunk stream it would be
                                        // the held chunk itself).
                                        heldEmpty = HeldEmptyChunk(
                                            previousSamples = previousSamples,
                                            samples = chunk.samples,
                                            sampleRate = chunk.sampleRate,
                                            startMs = chunkStartMs,
                                            endMs = chunkEndMs,
                                            index = chunk.chunkIndex,
                                            startSample = chunkStartSample,
                                            endSample = chunkEndSample)
                                    } else {
                                        recordBlankChunk(chunkStartSample, chunkEndSample, chunk.samples, tr)
                                    }
                                    minConfidence = aggregateConfidence(minConfidence, tr.confidence)
                                    if (detectedLang == null) detectedLang = tr.detectedLanguage
                                },
                                onFailure = { error ->
                                    if (error is EngineWedgeTimeoutException) {
                                        // TASK-606 F2: wedged engine; abort the
                                        // stream instead of a second ceiling.
                                        Log.e(TAG, "Pipeline chunk ${chunk.chunkIndex} timed out; engine wedged, aborting the run")
                                        throw WedgeAbortException(error, retriedChunks)
                                    }
                                    Log.w(TAG, "Pipeline chunk ${chunk.chunkIndex} failed, retrying with memory cleanup", error)
                                    // TASK-1108: NotInitialized mid-stint means the
                                    // idle timer dropped the engine (the resumed
                                    // pre-transcript phase holds no work brackets).
                                    // One bounded re-ensure; the retry rides the
                                    // reloaded singleton.
                                    var retryBackend = backend
                                    if (error is TranscriptionException.NotInitialized && reEnsureBackend != null) {
                                        reEnsureBackend().onSuccess {
                                            retryBackend = backendManager.getActiveBackend() ?: backend
                                            Log.i(TAG, "Pipeline chunk ${chunk.chunkIndex}: backend reloaded after NotInitialized, retrying")
                                        }
                                    }
                                    // TASK-1409 B1: the retry's decoder is rebuilt
                                    // from the RETRY backend's CURRENT gate (the A2
                                    // retry rule): a heal can swap the gated instance.
                                    val retried = retryChunkWithGc(
                                        retryBackend, chunk.samples, chunk.sampleRate, resolvedPrompt,
                                        decode = filePlan?.fileLanguage?.let { language ->
                                            decodeFor(
                                                retryBackend.fileLanguageGate, retryBackend,
                                                language, chunk.sampleRate, resolvedPrompt)
                                        })
                                    retried.fold(
                                        onSuccess = { tr ->
                                            Log.i(TAG, "Pipeline chunk ${chunk.chunkIndex} retry succeeded")
                                            if (tr.text.isNotBlank()) {
                                                deliverDecodedChunk(tr, chunk.chunkIndex, chunkStartMs, chunkEndMs, chunkStartSample, chunkEndSample, "$chunkLabel (retry)")
                                            } else {
                                                // Blank only after a FAILED first decode: a
                                                // degraded engine, not proven silence. No row,
                                                // like a failure, so a resume re-decodes the
                                                // range with a fresh engine (TASK-1065 review).
                                                // TASK-1105: still probed, because a retry that
                                                // stays blank on speechless PCM is evidence too.
                                                blankChunks++
                                                probeBlankChunk(chunk.samples)
                                            }
                                            minConfidence = aggregateConfidence(minConfidence, tr.confidence)
                                            if (detectedLang == null) detectedLang = tr.detectedLanguage
                                        },
                                        onFailure = { retryError ->
                                            failedChunks++
                                            // TASK-1077 counter law: a failure whose
                                            // exact [start,end) range falls inside a
                                            // seed gap is a RE-FAIL of inherited
                                            // missing content the store already
                                            // counts (no increment); any other
                                            // failure is NEW missing content.
                                            if (seedGapRanges.none { gap ->
                                                    chunkStartSample >= gap.start &&
                                                        chunkEndSample <= gap.endExclusive
                                                }) {
                                                unresolvedFailures++
                                            }
                                            Log.e(TAG, "Pipeline chunk ${chunk.chunkIndex} retry also failed", retryError)
                                        }
                                    )
                                }
                            )
                            }

                            if (isGlobalChunkZero && accumulatedText.isNotEmpty()) {
                                val ttft = System.currentTimeMillis() - firstChunkInferStartMs
                                Log.i(TAG, "PERF: pipeline time-to-first-text = ${System.currentTimeMillis() - pipelineStartMs}ms (decode=${firstChunkDecodeMs}ms + infer=${ttft}ms)")
                                if (!progressiveEnabled) {
                                    if (emitInterim) listener.onStatusUpdate("Transcribing…")
                                }
                            }

                            // TASK-664: this chunk is now the next one's previous
                            // neighbor.
                            previousSamples = chunk.samples
                        }
                    }
                }

                // TASK-664: the stream's last empty chunk has no next neighbor;
                // its ladder runs with the previous tail alone (inside the try so
                // a wedge abort keeps the pipelineFailed shape below).
                popHeldEmpty(nextChunk = null, decode = filePlan?.decode)

                // TASK-1037 phase 6 device-leg finding: the decode may END
                // EARLY on very long files (the 3h05 proof's resumed stint
                // delivered ~41.6M of 178M samples and the old code completed
                // SUCCESS with 23% of the file). A session run whose decode
                // falls short of the recorded total by more than the drift
                // tolerance PARKS for resume instead: the text is kept, the
                // position line is honest, and a repeated truncation is a
                // visible paused loop the user can cancel, never silent loss.
                // The tolerance covers metadata-tag drift (the TASK-449
                // class) and resampler tail fuzz; drift beyond it now parks
                // too, a deliberate stance change for SESSION runs only (a
                // pausable session claiming 40 minutes owes 40 minutes).
                if (activeSession != null) {
                    val expectedTotal = activeSession!!.totalOutputSamples
                    if (expectedTotal != null &&
                        expectedTotal - decodedSamplesGlobal > DECODE_SHORTFALL_TOLERANCE_SAMPLES) {
                        Log.e(TAG, "Session decode ended early: decoded $decodedSamplesGlobal of " +
                            "$expectedTotal samples (${decodedSamplesGlobal / SESSION_SAMPLE_RATE}s of " +
                            "${expectedTotal / SESSION_SAMPLE_RATE}s); parking for resume, not success")
                        // TASK-1046: a stint that advanced NOTHING past the
                        // prefix it started from cannot be out-run by another
                        // resume (the recorded total overstates the real
                        // content). Stamp the session so the resume gate closes
                        // it as kept-text partial instead of looping.
                        if (decodedSamplesGlobal <= resumeOffsetSamples) {
                            runCatching {
                                sessionDao.upsertSession(
                                    activeSession!!.copy(
                                        noProgressParkCount = activeSession!!.noProgressParkCount + 1,
                                        updatedAtMs = System.currentTimeMillis()).also {
                                        activeSession = it
                                    })
                            }.onFailureRethrowingCancel {
                                Log.w(TAG, "No-progress park counter write failed", it)
                            }
                            Log.e(TAG, "Session stalled: this resume advanced 0 samples toward the " +
                                "${(expectedTotal - resumeOffsetSamples) / SESSION_SAMPLE_RATE}s " +
                                "recorded shortfall (the file's duration tag overstates its content)")
                        }
                        throw sessionPausedNow()
                    }
                }

                // TASK-1043 (3h05 pause-leg finding): the decode can be COMPLETE
                // while the inference engine fails most chunks. After a pause +
                // freezer-suspension cycle the resumed stint decoded all 186
                // chunks but the engine failed every post-offset call (133/186,
                // each retried and failed again), and per-chunk non-fatal
                // handling completed the run as a partial SUCCESS at ~30% of
                // the content. A stint whose OWN chunks mostly fail parks for
                // resume instead, exactly like the decode-truncation arm above:
                // a resume reloads the backend fresh (the healing the codec
                // probe established), the text is kept, and a persistently
                // poisoned engine is a visible cancellable loop. The ratio is
                // stint-local on purpose (see the capture above); the log
                // carries both views for device diagnosis.
                val stintProcessed = processedChunks - stintProcessedBase
                val stintFailed = failedChunks - stintFailedBase - stintTombstonedChunks
                if (activeSession != null && stintProcessed > 0 &&
                    stintFailed * SESSION_MAJORITY_PARK_NUMERATOR > stintProcessed) {
                    Log.e(TAG, "Session inference failed the majority of chunks: " +
                        "$stintFailed/$stintProcessed this stint " +
                        "(${failedChunks}/${processedChunks} cumulative); " +
                        "parking for resume, not partial success")
                    throw sessionPausedNow()
                }
            }
            return PipelineDecodeOutcome.Completed
        } catch (e: CancellationException) {
            // Phase 4: the pause boundary's escape vehicle. A sentinel in
            // the state means THIS is the cooperative pause: convert back
            // to the sentinel Result the interception site parks. Without
            // one the CE rides out for the small caller to rethrow (never
            // rethrown from inside this phase): a job cancel, a service
            // stop, or an inner CE alike; the MAIN FRAME discriminates
            // those by job state (TASK-1337).
            // TASK-1049: a sentinel alone is not proof of a pause when the
            // JOB is also cancelled (the service's user-cancel marks and
            // cancels; a Pause honored in the same chunk window leaves the
            // sentinel armed when the cancel's CancellationException
            // arrives). Preferring the sentinel there parks explicitly
            // cancelled work as PAUSED_USER; the cancelled job is the
            // stronger signal, and rethrowing lets the service's marker
            // delete the session instead.
            if (currentCoroutineContext().isActive) {
                state.pauseSentinel?.let {
                    return PipelineDecodeOutcome.Terminal(Result.failure(it))
                }
            }
            return PipelineDecodeOutcome.Cancelled(e)
        } catch (e: SessionPaused) {
            // TASK-1037: the parked stint. BEFORE the PreprocessingError and
            // Exception catches (which would turn the pause into
            // pipelineFailed): no salvaged-text failure writeback (the
            // sentinel's text reaches the row through the park site), no
            // failure context, no calibration. The session rows stay exactly
            // as the last checkpoint left them.
            return PipelineDecodeOutcome.Terminal(Result.failure(e))
        } catch (e: FileLanguageRefused) {
            // TASK-1409 B1: the pipeline's per-file refusal is the TYPED
            // verdict itself (the arms' contract), never the generic
            // pipeline-failure wrap.
            return PipelineDecodeOutcome.Terminal(Result.failure(e.refusal))
        } catch (e: PreprocessingError) {
            // TASK-664: a stream cut short leaves a held chunk that ran no
            // ladder; it counts as the blank it is.
            if (state.heldEmpty != null) state.blankChunks++
            return PipelineDecodeOutcome.Terminal(
                pipelineFailed(state.taskId, e, state.accumulatedText.toString(), state.decodedSeconds, state.totalDurationSeconds, state.processedChunks, state.failedChunks, state.blankChunks, state.context, state.backend.id, retriedChunks = state.retriedChunks))
        } catch (e: Exception) {
            if (state.heldEmpty != null) state.blankChunks++
            return PipelineDecodeOutcome.Terminal(
                pipelineFailed(state.taskId, e, state.accumulatedText.toString(), state.decodedSeconds, state.totalDurationSeconds, state.processedChunks, state.failedChunks, state.blankChunks, state.context, state.backend.id, retriedChunks = state.retriedChunks))
        } finally {
            // TASK-1037 phase 4: stint-scoped lifecycle clear, tracker
            // first and flag second. A Pause tap racing the stint's tail
            // can at worst be DROPPED (the gate sees the tracker null, or
            // this finally removes a just-armed flag whose boundary never
            // came); it can never be carried into the next stint of the
            // same task id, where it would park at the first boundary.
            // Covers every pipeline exit: the honored pause (the flag was
            // consumed at the boundary; both clears are no-ops), the
            // failure arms, and completion. The post-passes after the try
            // run with the tracker already null: they have no chunk
            // boundary, so there is nothing left to pause. The ONE
            // exception is the windowed speaker pass (TASK-1068): it has
            // its own window-boundary check and re-arms the tracker for
            // its own span, with the same residue discipline in its
            // finally.
            disarmSessionPauseAffordance(state.taskId)
        }
    }

    /**
     * TASK-1075: the pipeline's success assembly (the former method's tail):
     * the decoded-duration writeback, the COMPLETING transition,
     * calibration, the speaker-timeline handoff and the final Result
     * construction. Reached only when [runPipelinedDecode] reported
     * [PipelineDecodeOutcome.Completed]; every statement is the former
     * single method's, in its former order.
     */
    private suspend fun assemblePipelinedResult(state: PipelineRunState): Result<TranscriptionResult> {
        with(state) {
            val combinedResult = accumulatedText.toString()
            // The decoded length beats the metadata value at the summary sites: it
            // is the ground truth (also when the container's duration tag lies or
            // is absent, where totalDurationSeconds is 0.0).
            if (decodedSeconds > 0.0) {
                totalDurationSeconds = decodedSeconds
                updateAudioDuration(taskId, decodedSeconds)
            }
            // TASK-1037: per-stint calibration AND the COMPLETING transition. The
            // calibration divides THIS stint's compute time by THIS stint's audio
            // (never the whole file's audio by one stint's wall time, the
            // calibration-poisoning gap; a fresh session stint decoded the whole
            // file so its number is unchanged). COMPLETING is entered when the
            // last chunk is checkpointed and the post-passes begin: a death
            // during them parks the session, and the resume derives
            // "nothing left to decode" from totalOutputSamples having been
            // rewritten to the ACTUAL decoded total here (the prefix end equals
            // it exactly, so the derivation survives the recovery's state
            // rewrite and any metadata drift).
            if (activeSession != null) {
                val now = System.currentTimeMillis()
                runCatching {
                    activeSession = activeSession!!.copy(
                        state = TranscriptionSessionEntity.STATE_COMPLETING,
                        totalOutputSamples = decodedSamplesGlobal.takeIf { it > 0L }
                            ?: activeSession!!.totalOutputSamples,
                        accumulatedComputeMs = sessionBaseComputeMs + (now - pipelineStartMs),
                        updatedAtMs = now,
                    )
                    sessionDao.upsertSession(activeSession!!)
                }.onFailureRethrowingCancel {
                    Log.w(TAG, "Session COMPLETING transition write failed", it)
                }
            }
            recordCalibration(context, backend, (stintDecodedSamples / SESSION_SAMPLE_RATE.toDouble()).toInt(), chunkProcessingStartTime)

            val totalMs = System.currentTimeMillis() - pipelineStartMs
            Log.i(TAG, "PERF: pipeline total ${totalMs}ms for ${totalDurationSeconds}s audio, $processedChunks chunks (expected $expectedChunkCount), backend=${backend.id}, ttft_decode=${firstChunkDecodeMs}ms")

            // GH #83: hand the caller's speaker-labeling pass its timeline. By
            // construction the pipeline never strips silence and cue times
            // derive from the same accumulated decoded seconds, so the timelines
            // match; chunks are references, the concatenated copy is built
            // lazily inside the pass. The windowed arm gets the exact decoded
            // length (the whole file's, resumed prefix included).
            if (collectSamples != null) {
                when (val timeline = speakerTimeline) {
                    is SpeakerTimeline.Retained ->
                        collectSamples(SpeakerTimeline.Retained(timeline.chunks, speakerSampleRate))
                    is SpeakerTimeline.Windowed ->
                        collectSamples(
                            SpeakerTimeline.Windowed(timeline.reason, decodedSamplesGlobal, filePath))
                    null -> {}
                }
            }

            // TASK-622: logged BEFORE the blank fail-fast so an all-blank run
            // (the swallowed-decode signature) still leaves the tell in logcat;
            // the pipeline stream never strips silence, so blanks here are
            // expected-quiet first, suspect second (contrast the VAD paths).
            if (blankChunks > 0) {
                Log.i(TAG, "Pipeline: $blankChunks/$processedChunks chunks decoded blank (${blankCause(true)})")
            }
            // TASK-675: same whole-clip-empty aggregate as the parallel path
            // (text anywhere means a working model), and this path never runs VAD
            // (decode overlaps inference), so the only honest signal-2 here is
            // decodedSeconds > 0: PCM actually reached the model (the header's
            // metadata duration can lie, the decoded sample count cannot).
            // TASK-622: all-blank IS the swallowed-decode signature; the count
            // rides to the ERROR row's FailureContext.
            return if (combinedResult.isBlank()) {
                // Review F1: this path never runs VAD; decodedSeconds proves PCM
                // reached the model, not that speech was in it. The design note's
                // confirm-gate rule wins over coverage: no demotion here.
                silentDecodeFailure(backend, blankChunks, false,
                    retriedChunks = retriedChunks.takeIf { it > 0 },
                    // TASK-1105 review: the verdict needs THIS stint's probe
                    // evidence. blankChunks is seeded from the prefix on a
                    // resume (its PCM is gone), so a resumed all-blank run
                    // keeps the generic failure rather than claim no speech
                    // over chunks it never probed here.
                    noSpeech = !resumedStint &&
                        probedBlankChunks > 0 && failedChunks == 0 && blankChunksSpeechless)
            } else {
                // TASK-1043: the reported counts describe what the FINAL pass
                // delivered. A resumed stint re-runs every chunk past the
                // contiguous prefix (inherited failures, blanks and retries
                // included), so at completion only THIS stint's failures are
                // still missing content; the cumulative counters would keep
                // marking ghost failures the resume already healed and
                // double-count the re-run blanks and retries. Identical to them
                // on every non-resumed run (the prefill is the only seeding
                // site).
                val unresolvedFailedChunks = failedChunks - stintFailedBase
                if (failedChunks > 0) {
                    Log.w(TAG, "Pipeline completed with $failedChunks/$processedChunks failed chunks " +
                        "($unresolvedFailedChunks unresolved)")
                }
                silentModelDemoter.onSuccessfulDecode(backend.id)
                Result.success(TranscriptionResult(
                    text = combinedResult,
                    confidence = minConfidence,
                    detectedLanguage = detectedLang,
                    isPartial = unresolvedFailedChunks > 0,
                    failedChunkCount = unresolvedFailedChunks,
                    streamedWithoutVad = streamedWithoutVad,
                    segments = segments,
                    processing = ProcessingContext(
                        backendId = backend.id,
                        decodePath = if (streamedWithoutVad) "streamed_no_vad" else "pipeline",
                        // Counted, not the metadata estimate: the estimate
                        // under-reports on lying duration tags (TASK-449), which
                        // would inflate the rendered failure rate against the
                        // counted failedChunks numerator.
                        totalChunks = processedChunks,
                        failedChunks = unresolvedFailedChunks,
                        blankChunks = (blankChunks - stintBlankBase).takeIf { it > 0 },
                        retriedChunks = (retriedChunks - stintRetriedBase).takeIf { it > 0 },
                        transcribedSeconds = totalDurationSeconds.takeIf { it > 0.0 },
                        chunkCapSeconds = maxChunkDurationSeconds,
                        availableRamBytes = availableRamBytes,
                        // The pipeline never runs VAD (decode overlaps inference);
                        // the toggle still records what the user asked for.
                        vadRequested = preferencesManager.vadEnabled.first(),
                    )
                ))
            }
        }
    }

    // ---- TASK-1037: resumable-session surface ----

    /**
     * The park site for a stint that honored the cooperative-pause flag at a
     * chunk boundary (the [SessionPaused] sentinel's ONE consumer, reached
     * before every error surface in [processRequestInner]), and since
     * TASK-1068 for a pause honored inside the windowed speaker pass (the
     * [SpeakerPassPaused] catch, same interception contract). Writes the
     * assembled text onto the row unthrottled (the boundary write inside the
     * sink may be up to one throttle window stale), flips the session to
     * PAUSED_USER and the row to PAUSED, and posts the paused notification.
     * A kill between the sentinel and this write is harmless: the session
     * row is still ACTIVE and the cold-start recovery parks it as
     * PAUSED_SYSTEM, the same observable state.
     */
    private suspend fun parkSessionAtBoundary(
        taskId: String,
        accumulatedText: String,
        context: Context,
    ) {
        // Phase 4 review: the park is a run-terminal arm for this stint
        // and skips logSuccess/logError (whose clears are unconditional),
        // so the seed gets the same terminal clear here: a parked session
        // with an armed seed would raise the interrupted-run dialog
        // beside the paused notification (runs are serialized; the slot
        // is this run's, the logError discipline). TASK-1132: the clear
        // runs BEFORE the abortable landing, so a mid-landing
        // cancellation cannot leave the armed seed beside the parked
        // session.
        clearRecoverySeed(taskId)
        runCatching { transcriptTextStore.landFullInterim(taskId, accumulatedText) }
            .onFailureRethrowingCancel {
                // TASK-1132: an aborted park leaves the ACTIVE row to the
                // cold-start recovery.
                Log.w(TAG, "Paused-stint text writeback failed for $taskId", it)
            }
        val session = runCatching { sessionDao.getSession(taskId) }.getOrNull()
        if (session == null) {
            Log.w(TAG, "SessionPaused without a session row for $taskId; only the row was parked")
        } else {
            runCatching {
                sessionDao.upsertSession(session.copy(
                    state = TranscriptionSessionEntity.STATE_PAUSED_USER,
                    updatedAtMs = System.currentTimeMillis()))
            }.onFailure { Log.w(TAG, "Session PAUSED_USER write failed for $taskId", it) }
            runCatching { logDao.parkProcessingAsPaused(taskId, errorMessage = null) }
                .onFailure { Log.w(TAG, "Row park write failed for $taskId", it) }
        }
        runCatching { PausedSessionNotifier.post(context, sessionDao) }
    }

    /**
     * TASK-1037 phase 4 review: History's row delete must not orphan a
     * parked session behind the deleted row (the paused notification
     * would outlive its data and the Resume tap would silently discard).
     * Deletes the task's session when present and settles the paused
     * notification; a no-op for session-less rows.
     */
    suspend fun discardSession(taskId: String, context: Context) {
        runCatching {
            if (sessionDao.getSession(taskId) != null) {
                deleteSessionQuietly(taskId, "history-delete")
            }
            com.antivocale.app.service.PausedSessionNotifier.post(context, sessionDao)
        }
    }

    /** The clear-all arm: every session (parked or live) goes with the
     *  history wipe, then the notification settles. */
    suspend fun discardAllSessions(context: Context) {
        runCatching {
            (sessionDao.getActiveSessions() + sessionDao.getPausedSessions())
                .forEach { deleteSessionQuietly(it.taskId, "history-clear") }
            com.antivocale.app.service.PausedSessionNotifier.post(context, sessionDao)
        }
    }

    /**
     * TASK-1074: the caller-side user-cancel settle, the replacement for
     * the markUserCancel marker channel. The caller that DECIDED on the
     * user cancel (the service's handleCancelTask/handleCancelRequest, the
     * Open Transcribe client-cancel arms) calls this from ITS live scope
     * AFTER cancelAndJoin on the cancelled run: with the run's mutations
     * stopped, everything settles without the marker and without any
     * Room write racing the cancelled coroutine. The [withContext] keeps
     * the whole settle alive even if the caller's own scope is cancelled
     * mid-settle (onDestroy racing the join, the TASK-1138 abort class).
     *
     * TASK-1037 invariant: ONLY this entry point deletes the session. A
     * scope teardown performs no settle at all, so the session stays
     * ACTIVE for SuspendedRunRecovery.
     *
     * Idempotent: the row close ([failNonTerminal]) no-ops on terminal
     * rows, the text landing is guarded by [CANCEL_TEXT_STATUSES] and the
     * extendsRow provenance guard, the session delete and the seed clear
     * are no-ops when already done. TASK-1142: the seed clear is
     * ownership-keyed ([clearRecoverySeed]), so a settling taskId that
     * never armed the seed (an Open Transcribe client cancel) can no
     * longer wipe a concurrent live run's offer; the caller-policed
     * clearSeed boolean this once needed is gone.
     */
    suspend fun settleUserCancel(
        taskId: String,
        errorMessage: String,
        durationMs: Long,
        /** Settles the paused notification after the settle; the Open
         *  Transcribe arms pass null (that origin is session-ineligible). */
        context: Context? = null,
    ) {
        lastInterimRoomWriteMs.remove(taskId)
        withContext(NonCancellable) {
            val sessionText = assembledSessionTextOf(taskId)
            // TASK-1132: the landing runs BEFORE every destructive clear
            // (the session delete, the seed clear). The upgrade guard's
            // two sources, in order: the SESSION text (an honest ledger's
            // assembly, the pre-existing upgrade path), then the run's
            // in-memory accumulator (the fallback for the shapes the
            // session text cannot cover: a sessionless run has no ledger
            // at all, and a measured-engage run's ledger starts at the
            // engage boundary so the contiguous-prefix walk correctly
            // refuses it). Without the fallback, increment 3's preview
            // thinning turned those cancels into preview-only survivors
            // while clearRecoverySeed dropped the seed that held the
            // only other full copy. TASK-1074: the accumulator is read
            // HERE, after the caller's cancelAndJoin: the run's mutations
            // have stopped (join), and the finally's clear skipped this
            // exit (the cancelled coroutine's context is inactive, so the
            // finally skipped the clear), so the publication is still live.
            runCatching {
                val row = logDao.getByTaskId(taskId)
                val rowText = row?.result.orEmpty().trim()
                if (row?.status in CANCEL_TEXT_STATUSES) {
                    val memoryText = runAccumulatedTextSource
                        ?.let { published ->
                            if (published.taskId == taskId) published.source()
                            else {
                                Log.w(TAG, "Discarding accumulated text published for " +
                                    "${published.taskId}, not this run ($taskId)")
                                null
                            }
                        }
                        ?.trim().orEmpty()
                    // The guard passes on a thinned preview row too: the
                    // row's stored head is a verbatim prefix of the session
                    // text's assembly (the same trimmed chunks, the same
                    // single-space join, contiguous-prefix order), so
                    // length> and startsWith still hold; see landPreview's
                    // prefix contract. Same provenance discipline for the
                    // accumulator: it must EXTEND the row's stored head,
                    // never replace text of another origin.
                    val extendsRow: (String) -> Boolean = { candidate ->
                        candidate.length > rowText.length && candidate.startsWith(rowText)
                    }
                    val fullText = when {
                        extendsRow(sessionText) -> sessionText
                        extendsRow(memoryText) -> memoryText
                        else -> null
                    }
                    fullText?.let { transcriptTextStore.landFullInterim(taskId, it) }
                }
            }.onFailure {
                // TASK-1137 review: no CE rethrow here; the whole block
                // runs under withContext(NonCancellable) above, so a
                // cancellation cannot arise (the documented exclusion
                // beside degradeTo).
                Log.w(TAG, "Cancel text landing failed for $taskId", it)
            }
            // Release this run's accumulator now that the settle consumed
            // it (the finally skipped the clear on this exit); the taskId
            // guard never drops a newer run's publication.
            runAccumulatedTextSource?.takeIf { it.taskId == taskId }?.let {
                runAccumulatedTextSource = null
            }
            // Session first: a death between the writes leaves a PROCESSING
            // row for the cold-start sweep, never a resumable cancelled run.
            deleteSessionQuietly(taskId, "cancel")
            clearRecoverySeed(taskId)
            runCatching {
                logDao.failNonTerminal(taskId, errorMessage, durationMs)
            }.onFailure { Log.w(TAG, "Cancel row close failed for $taskId", it) }
            if (context != null) {
                runCatching { PausedSessionNotifier.post(context, sessionDao) }
            }
        }
    }

    /**
     * TASK-1074: the live-scope close for a run that ended in a NON-cancel
     * failure (the Open Transcribe unexpected-throw arm). The old
     * [cancelIfPending]'s teardown arm closed the row only when the
     * caller's context was still active; this entry point is called FROM a
     * live scope by construction, so the close always runs. No session and
     * no seed work: that origin is session-ineligible and never arms a
     * seed.
     */
    suspend fun abandonRun(taskId: String, errorMessage: String, durationMs: Long) {
        lastInterimRoomWriteMs.remove(taskId)
        runCatching { logDao.failNonTerminal(taskId, errorMessage, durationMs) }
            .onFailure { Log.w(TAG, "Row close failed for $taskId", it) }
    }

    /**
     * TASK-1037 phase 4: request the cooperative pause of a session's
     * stint. Armed only when [activeSessionTaskId] names THIS task (a live
     * stint with chunk boundaries remaining, or since TASK-1068 the same
     * session's windowed speaker pass running post-stint, re-armed by
     * [applyWindowedSpeakerLabels]); every other caller (a tap
     * between stints, after completion, on a non-session task) gets false
     * and nothing is armed, so the flag can never ambush a later stint.
     * The service's ACTION_PAUSE_TASK delivery is the
     * caller. Consumed at the next chunk boundary by
     * [processPipelinedAudio], or at the next window boundary by the
     * speaker pass; the owning finally removes any residue
     * the boundary never reached (the late-tap race).
     */
    /**
     * The ONE residue discipline every pausable span's finally applies
     * (simplify round 2026-12-07: the pass and the pipeline each spelled
     * it inline): tracker FIRST, flag second, so a boundary the flag never
     * reached and a span exit of any kind both leave nothing for a later
     * stint of the same task id to park on.
     */
    private fun disarmSessionPauseAffordance(taskId: String) {
        setActiveSessionTaskId(null)
        sessionPauseRequested.remove(taskId)
    }

    fun requestSessionPause(taskId: String): Boolean {
        if (activeSessionTaskId != taskId) return false
        sessionPauseRequested.add(taskId)
        return true
    }

    /**
     * Settles the paused notification from the session table's current state
     * (re-renders the remaining paused session, clears the notification when
     * none is left). The service's ONE entry point for the notification
     * (the simplify round: it reached for the session store directly at two
     * sites, beside the orchestrator-owned cancel arm).
     */
    suspend fun settlePausedNotification(context: Context) {
        runCatching { PausedSessionNotifier.post(context, sessionDao) }
    }

    /**
     * The service's cancel-of-paused arm: closes the session as partial with
     * its assembled text kept (the state machine's Cancel row) when the task
     * owns one, a no-op otherwise. One entry point so the service never
     * probes the session store itself.
     */
    suspend fun cancelSessionTask(taskId: String, context: Context) {
        // TASK-1138 review: the ownership probe sits INSIDE the
        // NonCancellable with the close; outside it, a cancellation at the
        // Room dispatcher switch would be swallowed by the runCatching and
        // read as "no session", silently skipping the close (the same
        // stranding class the close's own protection targets).
        runCatching {
            withContext(NonCancellable) {
                val ownsSession = sessionDao.getSession(taskId) != null
                if (ownsSession) {
                    closeSessionAsPartial(taskId, "Cancelled", context)
                }
            }
        }.onFailure { Log.w(TAG, "Session close on cancel failed for $taskId", it) }
    }

    /**
     * The resume arm's gate, called by the service drain BEFORE any work
     * starts on a resume request. Validates the frozen identity against the
     * world (file fingerprint, model path) and answers either the fields the
     * request needs (the intent itself carried only the task id) or a close:
     * a mismatch closes the session as partial ERROR with the stated reason
     * (the plan's resume-refusal row), because stitching stints transcribed
     * under different conditions would produce a mixed-model transcript (the
     * TASK-545 misattribution class).
     *
     * Notably the language pin is NOT validated but RESTORED: the frozen pin
     * becomes the resumed stint's request override, so the engine hears what
     * the frozen stint heard regardless of a Settings change in between.
     */
    suspend fun prepareSessionResume(taskId: String, context: Context): SessionResumePlan {
        val session = runCatching { sessionDao.getSession(taskId) }.getOrNull()
            ?: return SessionResumePlan.NoSession
        // The History row must exist: deleting a row does not touch session
        // rows (no LogEntity column, per the plan's data model), so a parked
        // session whose row the user deleted has no surface to deliver to.
        val row = runCatching { logDao.getByTaskId(taskId) }.getOrNull()
        if (row == null) {
            Log.w(TAG, "Resume refused for $taskId: the History row was deleted; session discarded")
            deleteSessionQuietly(taskId, "resume-no-row")
            return SessionResumePlan.NoSession
        }
        val file = File(session.filePath)
        if (!file.exists()) {
            // One literal per refusal (simplify round): the row write and the
            // plan's answer must carry the same stated reason, verbatim.
            val reason = "Resume refused: the source audio file is gone"
            closeSessionAsPartial(taskId, reason, context)
            return SessionResumePlan.Closed(reason)
        }
        if (file.length() != session.fileSizeBytes || file.lastModified() != session.fileMtimeMs) {
            val reason = "Resume refused: the source audio file changed since the session was paused"
            closeSessionAsPartial(taskId, reason, context)
            return SessionResumePlan.Closed(reason)
        }
        // The frozen model: the CURRENT saved path for the frozen backend id
        // must be the frozen path AND the file must exist. A variant switch,
        // a heal to a sibling, or a deleted model all refuse (resuming under
        // a different model is out of the plan's scope by design).
        // TASK-1409 B1-fix3 (review rule 6): TinyASR is the exception: its
        // saved path moves with OTHER notes' per-file language decisions,
        // so the global path is not this session's identity. The FROZEN
        // pack alone decides (installed on disk means resumable), and the
        // stint reloads THE FROZEN PACK (tinyasrPackDir below), never the
        // pack another note left in the saved slot.
        val tinyasrFrozen = session.backendId == BuiltInBackendIds.TINYASR
        val modelMissing = if (tinyasrFrozen) {
            // The structural installed-check every other installed-check
            // uses (a partially wiped pack must REFUSE here, not pass the
            // gate and die mid-stint; the code review's nit on rule 6).
            !SherpaModelManager.of(BuiltInBackendIds.TINYASR).isValidModelPath(session.modelPath)
        } else {
            val currentModelPath = runCatching {
                modelPathForBackend(session.backendId)
            }.getOrDefault("")
            currentModelPath.isBlank() || currentModelPath != session.modelPath ||
                !File(session.modelPath).exists()
        }
        if (modelMissing) {
            val reason = "Resume refused: the session's model is no longer available at its frozen path"
            closeSessionAsPartial(taskId, reason, context)
            return SessionResumePlan.Closed(reason)
        }
        return SessionResumePlan.Ready(
            filePath = session.filePath,
            prompt = session.prompt,
            source = session.source.takeIf { it.isNotBlank() },
            sourcePackage = session.sourcePackage,
            senderName = session.senderName,
            backendOverride = session.backendId,
            languageOverride = session.languagePin,
            tinyasrPackDir = session.modelPath.takeIf { tinyasrFrozen },
        )
    }

    /**
     * The assembled text of a session's contiguous-prefix rows, the ONE
     * derivation (the simplify round collapsed the close-arm and
     * completing-arm copies). Prefix rows, never all rows: stale
     * non-contiguous rows from an older stint's different chunk boundaries
     * must never double-count text.
     */
    private fun assembledSessionText(rows: List<SessionChunkEntity>): String =
        rows.mapNotNull { it.text.trim().takeIf { t -> t.isNotEmpty() } }.joinToString(" ")

    /** [assembledSessionText] of the stored prefix; empty when the store read fails. */
    /**
     * TASK-1409 B2-fix (/simplify round): the ONE decode-completeness
     * verdict both set-aside arms read (the same equality the completing
     * resume derives at the decode dispatch): the contiguous prefix's
     * last endSample equals the session's recorded total. Through
     * [SessionDao.contiguousPrefixEnd], the existing owner, so the arms
     * cannot drift from the resume machinery.
     */
    private suspend fun sessionDecodeIsComplete(
        taskId: String,
        session: com.antivocale.app.data.local.TranscriptionSessionEntity,
    ): Boolean = session.totalOutputSamples
        ?.let { total ->
            runCatching { sessionDao.contiguousPrefixEnd(taskId) }.getOrDefault(0L) == total
        } == true

    /**
     * TASK-1409 B2-fix2 (rule C): the partial landing the funnel's rerun
     * performs for a tinyasr-frozen session. The saved text reaches the
     * row FIRST (nothing saved is thrown away); the session goes only
     * when the landing held it (a failed landing keeps the session for a
     * later manual Resume, exactly the nothing-thrown-away rule); the
     * rerun is born on a NEW task id (a same-id rerun's first interim
     * overwrote the landed text, so the user lost the partial they were
     * promised); the old row closes as ERROR with the localized note
     * saying the transcription restarted from the beginning on another
     * engine; and the listener is told about the id change so the
     * service's reply bookkeeping follows the row that will deliver.
     */
    private suspend fun landPartialThenRerun(
        state: RequestRunState,
        candidates: List<String>,
    ): RequestMainOutcome.Restart {
        with(state) {
            val partialText = assembledSessionTextOf(taskId)
            val landed = if (partialText.isEmpty()) {
                true
            } else {
                runCatching { transcriptTextStore.landFullInterim(taskId, partialText) }.isSuccess
            }
            if (landed) {
                deleteSessionQuietly(taskId, "engine-fallback-rerun")
            } else {
                Log.w(TAG, "Partial landing failed for $taskId; the session stays restorable")
            }
            val rerunTaskId = FALLBACK_RERUN_ID_PREFIX +
                "${System.currentTimeMillis()}_" +
                java.util.UUID.randomUUID().toString().take(8)
            // Code-review round (important): the rerun's row inherits the
            // OLD row's intake hash and origin moments, so the duplicate
            // guard's fallback leg can still match a re-share of this
            // note and the History row keeps the source's attribution
            // (a row without them silently dropped both).
            val oldRow = runCatching { logDao.getByTaskId(taskId) }.getOrNull()
            runCatching {
                logQueued(
                    taskId = rerunTaskId,
                    requestType = requestType,
                    prompt = prompt,
                    filePath = filePath,
                    sourcePackageName = sourcePackage,
                    senderName = senderName,
                    contentHash = oldRow?.contentHash,
                    originTimestampMs = oldRow?.originTimestampMs,
                    originDayOnly = oldRow?.originDayOnly == true,
                )
                markProcessing(rerunTaskId)
            }.onFailure { Log.w(TAG, "Failed to create the fallback rerun's row", it) }
            runCatching {
                logDao.failNonTerminal(
                    taskId, context.getString(R.string.fallback_rerun_restarted_row),
                    System.currentTimeMillis() - startTime)
            }.onFailure { Log.w(TAG, "Failed to close $taskId with the restart note", it) }
            listener.onTaskIdReassigned(taskId, rerunTaskId)
            Log.w(TAG, "Session $taskId's saved text landed; the note re-runs from the " +
                "beginning as $rerunTaskId on ${candidates.first()}")
            return RequestMainOutcome.Restart(
                candidates.first(), BuiltInBackendIds.TINYASR, candidates.drop(1), rerunTaskId)
        }
    }

    private suspend fun assembledSessionTextOf(taskId: String): String =
        assembledSessionText(runCatching { sessionDao.contiguousPrefixRows(taskId) }.getOrDefault(emptyList()))

    /**
     * TASK-1142: the terminal recovery-seed clear every close site shares,
     * ownership-checked. A LIVE foreign owner's offer is protected (an
     * Open Transcribe client cancel racing a live run leaves it exactly
     * as its owner holds it), so the race the [settleUserCancel]
     * clearSeed boolean used to police by caller discipline is
     * structurally impossible; a NULL owner clears unconditionally (the
     * legacy semantics, the TASK-692 no-resurrection class). Internal for
     * the TASK-1142 ownership tests; every production caller arrives with
     * its own taskId.
     */
    internal suspend fun clearRecoverySeed(taskId: String) {
        seedSaveMutex.withLock {
            // A NULL owner is clearable by anyone: it means no live run
            // holds the offer (nothing ever armed, or a newer run's entry
            // reset released a dead run's armed seed), so the legacy
            // unconditional wipe is the correct semantics there and the
            // TASK-692 no-resurrection class keeps holding. Only a LIVE
            // foreign owner is protected.
            if (seedOwnerTaskId != null && seedOwnerTaskId != taskId) {
                Log.i(TAG, "Recovery-seed clear skipped for $taskId: owned by $seedOwnerTaskId")
                return
            }
            // TASK-1133: the store half first (a torn clear leaves a fresh
            // timestamp with no text, which the probe reads as no offer).
            transcriptTextStore.clearSeed()
            preferencesManager.clearPartialTranscriptionState()
            seedOwnerTaskId = null
        }
        lastPartialSaveMs = 0L
    }

    /**
     * TASK-1133: the seed's ONE arming shape (the first-pass site and the
     * interim tick): the text spills to the parts store, the timestamp to
     * a tiny prefs edit (a multi-MB text in DataStore made every refresh
     * rewrite the whole preferences file). Store first: a torn save leaves
     * fresher text under a stale timestamp, which reads as recovery
     * offered for a dead run, the correct outcome.
     *
     * TASK-1142: the arm records [taskId] as the seed's owner, and the
     * whole shape is serialized under [seedSaveMutex] so an owner read and
     * a clear can never interleave. A second LIVE run arming while a
     * different taskId owns the seed is REFUSED with a log line, never a
     * silent overwrite of the first owner's recovery offer (the chosen
     * behavior: the first offer survives, the refusing run simply does not
     * seed itself; the same-taskId re-arm of a run refreshing its own
     * partial save proceeds). Internal for the TASK-1142 ownership tests.
     */
    internal suspend fun armRecoverySeed(taskId: String, text: String) {
        seedSaveMutex.withLock {
            val owner = seedOwnerTaskId
            if (owner != null && owner != taskId) {
                Log.w(TAG, "Recovery-seed arm refused for $taskId: owned by live run $owner")
                return
            }
            seedOwnerTaskId = taskId
            transcriptTextStore.saveSeed(text)
            preferencesManager.refreshPartialTranscriptionTimestamp()
        }
    }

    /**
     * The one terminal session-cleanup write shared by every close site
     * (success, error, cancel, close-as-partial): contained, and a no-op
     * DELETE when the task never owned a session.
     */
    private suspend fun deleteSessionQuietly(taskId: String, site: String) {
        runCatching { sessionDao.deleteSession(taskId) }
            .onFailure { Log.w(TAG, "Session cleanup failed at $site for $taskId", it) }
    }

    /**
     * The one close-as-partial writer (the state machine's refusal arm and
     * the service's cancel-of-paused arm share it): the assembled text from
     * the chunk rows (the row's interim column can be one throttle window
     * stale), the row closed as ERROR isPartial with the stated reason, and
     * the session rows deleted.
     *
     * TASK-1132 scope note: every caller arrives with no live pipeline, so
     * the run's in-memory accumulator is gone by construction (a hard kill
     * took it). A hard-killed MEASURED-ENGAGE session lands here with an
     * unanchored ledger ([SessionDao.contiguousPrefixRows] correctly
     * refuses rows that do not cover the file from sample 0), so its
     * assembly is empty and the row keeps its preview: the pre-engage head
     * was never checkpointed anywhere, and stitching the preview onto the
     * ledger tail would silently elide the gap. The honest recovery for
     * that shape is the resume surface (which re-decodes from the start);
     * do not "upgrade" this arm into a stitch.
     */
    suspend fun closeSessionAsPartial(taskId: String, reason: String, context: Context? = null) {
        // Phase 4 review: same terminal seed clear as logError (this arm
        // also bypasses it; a closed-as-partial session must not leave a
        // recovery offer behind).
        clearRecoverySeed(taskId)
        val text = assembledSessionTextOf(taskId)
        runCatching {
            if (text.isNotEmpty()) transcriptTextStore.landFullInterim(taskId, text)
            logDao.closePausedAsError(taskId, reason)
        }.onFailureRethrowingCancel {
            // TASK-1132: same narrowing as the park arm; no sweep touches
            // a PAUSED row, so the aborted close leaves it to the user's
            // Resume or Cancel tap.
            Log.w(TAG, "Close-as-partial row write failed for $taskId", it)
        }
        deleteSessionQuietly(taskId, "close-as-partial")
        if (context != null) {
            runCatching { PausedSessionNotifier.post(context, sessionDao) }
        }
        Log.w(TAG, "Session closed as partial: taskId=$taskId reason=$reason")
    }

    /**
     * The completing-session resume: rebuild the full [TranscriptionResult]
     * from the dispatch-time prefix rows and run ONLY the pipeline-tail
     * generative pass (the same shape processAudioRequest's pipeline arm
     * ends with); the shared post-pass chain (collapse, punctuation,
     * summary) runs once at this true end in processRequestInner, exactly as
     * it would have on the stint that died during the post-passes. The decode
     * path string honestly says "pipeline": whether the frozen stint was the
     * TASK-450 fallback is not recorded in the session row, and the claim it
     * would make (streamedWithoutVad) stays false rather than asserted.
     */
    private suspend fun completedSessionFromStore(
        taskId: String,
        session: TranscriptionSessionEntity,
        prefixRows: List<SessionChunkEntity>,
        context: Context,
    ): Result<TranscriptionResult> {
        // TASK-1065: blank chunks now checkpoint, so an all-blank file can
        // reach this path; it fails like the live all-blank arm, before any
        // backend load (nothing left to decode). The live stint usually did
        // not reach the silent-model demoter (it died between the COMPLETING
        // write and its verdict); skipping it here is safe because the
        // pipeline arm passes speechPresent = false, which never demotes.
        if (assembledSessionText(prefixRows).isBlank()) {
            return Result.failure(TranscriptionException.NoTranscriptionProduced(
                blankChunks = session.blankChunkCount,
                retriedChunks = session.retriedChunkCount.takeIf { it > 0 }))
        }
        // TASK-1048: the session's FROZEN backend, never the ambient active
        // one. The transcript text in the store came from the frozen model;
        // the user may have switched the active backend between the stint
        // and this resume, and labeling the completed run (and running its
        // final pass) with the new model is the TASK-545 misattribution
        // class. Same override+language pair the Ready plan hands the
        // normal resumed stint; the load is skipped when the frozen backend
        // is already the active one (the common resume, no gratuitous
        // reload).
        val backend: TranscriptionBackend
        if (backendManager.getActiveBackend()?.id == session.backendId) {
            backend = backendManager.getActiveBackend()!!
        } else {
            ensureBackendLoaded(
                context,
                session.backendId,
                languageOverride = session.languagePin,
            ).onFailure {
                return Result.failure(IllegalStateException(
                    "Could not load the session's frozen backend ${session.backendId} " +
                        "for the completing resume of $taskId", it))
            }
            backend = backendManager.getActiveBackend()
                ?: return Result.failure(IllegalStateException(
                    "No active backend for the completing-session resume of $taskId"))
        }
        // TASK-1358 (AC4, reason on the task): NO drift consume here. The
        // session freezes the ENGINE id (backend.id, "llm" for Cohere stints
        // too), while the flag is keyed on ENTRY ids: keying the consume on
        // the frozen engine id would spend a GEMMA drift flag stamping a
        // Cohere-sourced row. The flag stays armed and the entry's next
        // audio-lane transcription (whose phase-2 id is the true entry id)
        // stamps it there.
        val chunks = prefixRows
        val text = assembledSessionText(chunks)
        val cues = chunks.flatMap { chunk ->
            chunk.cuesJson?.let { TimedSegmentsConverter.fromJson(it) } ?: emptyList()
        }
        var confidence: Float? = null
        for (chunk in chunks) {
            chunk.confidence?.let { confidence = aggregateConfidence(confidence, it.toFloat()) }
        }
        val language = chunks.firstOrNull { it.detectedLanguage != null }?.detectedLanguage
        val plan = ChunkPromptPolicy.plan(backend.id, resolvePrompt(session.prompt))
        Log.i(TAG, "Completing-session resume: taskId=$taskId ${chunks.size} chunks, " +
            "${text.length} chars from the store; decode skipped, post-passes rerun")
        return applyFinalGenerativePass(backend, plan.finalPass, Result.success(TranscriptionResult(
            text = text,
            confidence = confidence,
            detectedLanguage = language,
            isPartial = session.failedChunkCount > 0,
            failedChunkCount = session.failedChunkCount,
            segments = cues,
            processing = ProcessingContext(
                backendId = backend.id,
                decodePath = "pipeline",
                totalChunks = chunks.size,
                failedChunks = session.failedChunkCount.takeIf { it > 0 },
                blankChunks = session.blankChunkCount.takeIf { it > 0 },
                retriedChunks = session.retriedChunkCount.takeIf { it > 0 },
                transcribedSeconds = session.totalOutputSamples
                    ?.takeIf { it > 0 }?.let { it / SESSION_SAMPLE_RATE.toDouble() },
            ),
        )))
    }

    // ---- Progress Timer ----

    private fun CoroutineScope.startGlobalProgressTimer(
        totalChunks: Int,
        completedChunks: AtomicInteger,
        estimatedTotalMs: Long?,
        audioDurationSeconds: Int,
        calibrationProfile: TranscriptionCalibrator.CalibrationProfile?,
        queuePosition: Int,
        queueTotal: Int,
        backendId: String,
        modelPath: String,
        modelDisplayName: String,
        chunkDurationSeconds: Long,
        transcriptionStartTime: Long,
        listener: TranscriptionListener
    ): Job {
        val startTime = System.currentTimeMillis()
        var lastProgressPercent = -1


        var lastBatchCompletedCount = 0
        var lastBatchElapsedMs: Long? = null
        var measuredAvgBatchMs: Long? = null
        var firstBatchRecorded = false

        return launch {
            while (isActive) {
                delay(200)

                val now = System.currentTimeMillis()
                val elapsedMs = now - startTime
                val completed = completedChunks.get()

                // Feedback loop: detect batch completions and measure actual throughput
                val completedBatches = completed / maxConcurrentChunks
                if (completedBatches > lastBatchCompletedCount) {
                    val prevBatchElapsed = lastBatchElapsedMs
                    measuredAvgBatchMs = if (prevBatchElapsed != null) {
                        elapsedMs - prevBatchElapsed
                    } else {
                        elapsedMs
                    }
                    lastBatchElapsedMs = elapsedMs
                    lastBatchCompletedCount = completedBatches

                    if (!firstBatchRecorded && backendId.isNotEmpty()) {
                        firstBatchRecorded = true
                        val batchAudioSeconds = chunkDurationSeconds * maxConcurrentChunks
                        val batchMs = measuredAvgBatchMs!!
                        launch {
                            try {
                                transcriptionCalibrator.record(
                                    backendId = backendId,
                                    modelPath = modelPath,
                                    displayName = modelDisplayName,
                                    audioDurationSeconds = batchAudioSeconds,
                                    processingTimeMs = batchMs
                                )
                            } catch (e: Exception) {
                                Log.w(TAG, "Failed mid-transcription calibration", e)
                            }
                        }
                    }
                }

                val hardPercent = completed * 100 / totalChunks

                val adaptiveEtaMs: Long? = if (measuredAvgBatchMs != null) {
                    val remainingBatches = ceilDiv(totalChunks - completed, maxConcurrentChunks).toLong()
                    remainingBatches * measuredAvgBatchMs
                } else if (estimatedTotalMs != null) {
                    maxOf(0L, estimatedTotalMs - elapsedMs)
                } else null

                val timePercent = if (adaptiveEtaMs != null && adaptiveEtaMs > 0) {
                    (elapsedMs.toFloat() / (elapsedMs + adaptiveEtaMs) * 100f).toInt().coerceIn(0, 95)
                } else {
                    val crawlTarget = audioDurationSeconds * 1000f * 2f
                    (elapsedMs / crawlTarget * 80f).toInt().coerceIn(0, 80)
                }

                val displayProgress = maxOf(1, hardPercent, timePercent).coerceIn(0, 99)
                if (displayProgress == lastProgressPercent) continue
                lastProgressPercent = displayProgress

                val etaText = adaptiveEtaMs?.let { eta ->
                    val confidence = calibrationProfile?.confidence
                        ?: TranscriptionCalibrator.CalibrationProfile.Confidence.LOW
                    formatEta(eta / 1000, confidence)
                } ?: if (calibrationProfile != null && !calibrationProfile.hasEstimate) {
                    "Calibrating…"
                } else {
                    ""
                }

                val contentText = if (completed == 0 && totalChunks > 1) {
                    queueAwareAudioLabel(queuePosition, queueTotal)
                } else {
                    queueAwareChunkLabel(completed, totalChunks, queuePosition, queueTotal)
                }

                listener.onProgress(
                    contentText = contentText,
                    progressPercent = displayProgress,
                    etaText = etaText,
                    durationSeconds = audioDurationSeconds,
                    startTimeMillis = transcriptionStartTime,
                    queuedCount = 0 // queue count managed by service
                )
            }
        }
    }

    // ---- Calibration ----

    /** TASK-601/442: variant-aware display name. Raw backend ids never
     *  reach the Logs model column: an unregistered external falls back to
     *  its RECORD's display name, and only an unresolvable id degrades to
     *  the manager's backend name (still a display string). */
    /**
     * TASK-842: the model display name a run with [backendOverride] (null =
     * the active preference) stamps on its row, USUALLY: a refinement-model
     * pin, the two-pass F8 re-stamp, and a locale switch between runs all
     * stamp a different name (documented on the DAO query). The guard's
     * match is best-effort on the name agreeing; a miss simply means no
     * duplicate dialog (never a wrong one). This also owns the
     * override-or-active resolution (the ONE copy of that expression).
     */
    /**
     * TASK-1409 B2-fix2 (/simplify round): the backend ID a request will
     * run on (the override when present, else the preference), the
     * id-level fact under [displayNameForRequest]'s name. Callers that
     * compare engines must key on this, never on display-name equality.
     */
    internal suspend fun backendIdForRequest(backendOverride: String?): String =
        backendOverride ?: preferencesManager.transcriptionBackend.first()

    internal suspend fun displayNameForRequest(context: Context, backendOverride: String?): String =
        displayNameForBackend(
            context, backendOverride ?: preferencesManager.transcriptionBackend.first())

    /** Internal: TASK-842's intake guard mirrors the row's exact model
     *  name so the hash+model lookup cannot drift from what was stamped. */
    internal suspend fun displayNameForBackend(
        context: Context,
        backendId: String,
        /** TASK-1409 B1-fix3 (review rule 3): the RESIDENT engine's model
         * path when the caller can hand it (the TinyASR pack credit); null
         * keeps the saved-path read. The IDENTITY stays the caller's
         * backendId: a lane that loads under another instance id (Cohere
         * rides "llm") must be credited under its OWN name, never the
         * engine lane's. */
        residentPath: String? = null,
    ): String {
        backendRegistry.byBackendId(backendId)
            ?.let { variantAwareDisplayName(context, it, residentPath ?: modelPathForBackend(backendId)) }
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
        // Review: a deleted external record has no descriptor; its store row
        // may still resolve a human name for the failure row.
        if (backendId.startsWith(ExternalModelRecord.BACKEND_ID_PREFIX)) {
            externalModelStore.byId(backendId.removePrefix(ExternalModelRecord.BACKEND_ID_PREFIX))
                ?.let { return it.displayName }
        }
        return backendManager.getBackend(backendId)?.displayName ?: backendId
    }

    private suspend fun recordCalibration(
        context: Context,
        backend: TranscriptionBackend,
        audioDurationSeconds: Int,
        startTimeMs: Long
    ) {
        val totalProcessingTimeMs = System.currentTimeMillis() - startTimeMs
        try {
            val backendId = backend.id
            val modelPath = modelPathForBackend(backendId)
            // TASK-442: the profile's display name rides the SAME shared
            // variant-aware derivation the Logs and Settings show.
            val descriptor = backendRegistry.byBackendId(backendId)
            val modelDisplayName = variantAwareDisplayName(context, descriptor, modelPath)
                .ifBlank { backend.displayName }
            transcriptionCalibrator.record(
                backendId = backendId,
                modelPath = modelPath,
                displayName = modelDisplayName,
                audioDurationSeconds = audioDurationSeconds.toLong(),
                processingTimeMs = totalProcessingTimeMs
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to record calibration", e)
        }
    }

    // ---- DB Logging ----

    /**
     * Creates the log entry at enqueue time (GH #51): the request is visible in
     * the Logs tab as QUEUED from the moment it enters the queue, before work
     * starts. Called by InferenceService when a request is accepted. This is the
     * single insert point for a request's row.
     */
    suspend fun logQueued(
        taskId: String,
        requestType: String,
        prompt: String = "",
        filePath: String? = null,
        sourcePackageName: String? = null,
        /** TASK-736: the matched voice-note sender (share flow), or the
         *  folder-watch caller label (TASK-1016). */
        senderName: String? = null,
        /** TASK-842: the intake content hash (the interactive guard's
         *  lookup key); null on every legacy/non-interactive producer. */
        contentHash: String? = null,
        /** TASK-1040: the ORIGINAL message moment from the source (null
         *  when the source has none); onto the row, never fabricated.
         *  TASK-1316: [originDayOnly] rides beside it (see LogEntity's
         *  twin law). */
        originTimestampMs: Long? = null,
        originDayOnly: Boolean = false,
    ) {
        // TASK-899: the startup-sweep gate lives HERE, at the single insert
        // point this KDoc names, so no future caller can forget it: a row
        // inserted while the (async) sweep still runs would be closed as
        // interrupted underneath its own transcription.
        StartupSweepGate.await()
        // TASK-1037: the logQueued skip for resume. A task id that owns a
        // session is a RESUME by construction (fresh ids are minted per
        // request): the row already exists in PAUSED, so a fresh QUEUED
        // insert would duplicate (or, on a PK conflict, clobber) it. The
        // service's resume arm does not call logQueued at all; this guard
        // makes the skip structural for ANY caller. The queued-looking
        // render the fresh arm provides is instead the PAUSED row itself,
        // and markProcessing's extended SQL flips it back to PROCESSING
        // when the stint starts.
        if (runCatching { sessionDao.getSession(taskId) }.getOrNull() != null) {
            Log.i(TAG, "logQueued skipped: taskId=$taskId owns a transcription session (resume re-entry)")
            return
        }
        logDao.insert(
            LogEntry(
                taskId = taskId,
                type = if (requestType == "audio" || requestType == "subtitles") LogEntry.Type.AUDIO else LogEntry.Type.TEXT,
                status = LogEntry.Status.QUEUED,
                prompt = prompt,
                filePath = filePath,
                sourcePackageName = sourcePackageName,
                senderName = senderName,
                contentHash = contentHash,
                originTimestampMs = originTimestampMs,
                originDayOnly = originDayOnly
            ).toEntity()
        )
    }

    /**
     * Promotes the QUEUED entry (created by [logQueued]) to PROCESSING when work
     * starts. DAO-level and non-inserting by design: this racing the enqueue
     * write can never produce a duplicate row, and an entry the user deleted
     * mid-flight stays deleted (no resurrect).
     */
    suspend fun markProcessing(taskId: String) {
        logDao.promoteToProcessing(taskId)
    }

    /**
     * TASK-546: the language pin a run executed under, resolved the way the
     * picker displays it: untouched preference = "auto"; the phone pin = the
     * device's language; a code pin reduces through the DESTINATION's
     * vocabulary (TASK-1409 B1-fix2, review rule 1: the chip records the
     * value after the reduction, so a pin the engine coerced to detection
     * or to another spelling never claims a conditioning the decode never
     * applied). Row-level fact: report-time
     * reads would misattribute settings changed since the run (the TASK-545
     * review lesson). TASK-546 AC3: a per-request override replaces the
     * preference read (the one normalization below covers both sources), so
     * the row reflects what actually ran instead of the preference the
     * request never consulted.
     *
     * TASK-1230: the pin is recorded only when the backend conditioned on
     * it. When [backendId] is KNOWN not to read the language (a catalog
     * entry or an external record the policy says ignores it), the answer
     * is "auto", so the History chip never shows a pin over a decode the
     * language never touched. An id the catalog and the store cannot
     * resolve keeps the resolved pin: no claim either way (a record that
     * vanished mid-run answers "auto": the store has nothing to fold).
     * The ONE resolution feeds both recording
     * surfaces: the row's snapshot and (stamped right after it) the
     * engaged session's identity.
     */
    private suspend fun resolvedLanguagePin(
        context: Context,
        backendId: String,
        languageOverride: String?,
    ): String {
        // TASK-1409 B1-fix2 (review rule 1, the chip; /simplify round): the
        // row records the pin AFTER the destination's reduction, through
        // the SAME policy owners the load path reads (never a second fold):
        // the external arm answers the final config language, the bundled
        // arm the entry resolution over the LOADED variant, and TinyASR
        // keeps the RAW pin (its typed pack gate owns the vocabulary, the
        // same exemption resolveEntryLanguage carries; the decode genuinely
        // conditioned on the pin when the covering pack loaded). One record
        // fetch serves the capability check and the fold (each byId decodes
        // the whole records blob).
        if (backendId.startsWith(ExternalModelRecord.BACKEND_ID_PREFIX)) {
            val record = runCatching {
                externalModelStore.byId(backendId.removePrefix(ExternalModelRecord.BACKEND_ID_PREFIX))
            }.onFailureRethrowingCancel().getOrNull()
            if (record == null ||
                !TranscriptionLanguagePolicy.conditionsOnLanguage(record)
            ) return TranscriptionLanguagePolicy.PREF_AUTO
            // TASK-1409 B1-fix4 (review rule 3): the row records the pin
            // only when the user's pin was APPLIED (final value = pin
            // reduced); when the fold answered the record's own default or
            // detection, the row says auto (the old fold answered the
            // default's spelling, and the "Identify speakers" re-run forced
            // the record's language over foreign audio).
            return resolveRawPin(context, languageOverride)?.let { raw ->
                TranscriptionLanguagePolicy.externalAppliedPinLanguage(record, raw)
            } ?: TranscriptionLanguagePolicy.PREF_AUTO
        }
        if (backendIgnoresLanguage(backendId)) return TranscriptionLanguagePolicy.PREF_AUTO
        val raw = resolveRawPin(context, languageOverride)
            ?: return TranscriptionLanguagePolicy.PREF_AUTO
        val entry = BundledCatalog.byId(backendId) ?: return raw
        if (entry.id == BuiltInBackendIds.TINYASR) return raw
        // Metadata-only derivation (the credit-write convention): an
        // unreadable preference keeps the raw pin, never fails the run.
        val offered = runCatching {
            TranscriptionLanguagePolicy.offeredLanguages(
                modelPathForBackend(backendId), entry)
        }.onFailureRethrowingCancel().getOrDefault(emptySet())
        return TranscriptionLanguagePolicy.resolveForEntry(
            entry, raw, knownLanguages = offered)
            .takeIf { it.isNotBlank() && it != TranscriptionLanguagePolicy.PREF_AUTO }
            ?: TranscriptionLanguagePolicy.PREF_AUTO
    }

    /** The sentinels resolved to the concrete pin; null = "auto" (no pin).
     *  TASK-1409 B1-fix4 (review rule 3): "auto", "system" and blank ALL
     *  mean no pin (the policy's own [TranscriptionLanguagePolicy.isAutoDetect]
     *  sentinel set; "auto" used to leak through as a concrete code and
     *  the fold answered the record default for it). */
    private suspend fun resolveRawPin(
        context: Context,
        languageOverride: String?,
    ): String? {
        val pref = languageOverride ?: preferencesManager.transcriptionLanguage.first()
        return when {
            TranscriptionLanguagePolicy.isAutoDetect(pref) -> null
            pref == TranscriptionLanguagePolicy.PREF_PHONE ->
                com.antivocale.app.util.LocaleManager.phoneLanguage(context)
            else -> pref
        }
    }

    /**
     * TASK-1230: true only when [backendId] resolves to a catalog entry or
     * an external record that the policy says does not condition on
     * language. Dispatch mirrors [languageResidencyMismatch]: the external
     * prefix goes to the store, everything else to the catalog; an
     * unresolvable id is false.
     */
    private suspend fun backendIgnoresLanguage(backendId: String): Boolean {
        val conditions = if (backendId.startsWith(ExternalModelRecord.BACKEND_ID_PREFIX)) {
            externalModelStore.byId(backendId.removePrefix(ExternalModelRecord.BACKEND_ID_PREFIX))
                ?.let { TranscriptionLanguagePolicy.conditionsOnLanguage(it) }
        } else {
            BundledCatalog.byId(backendId)?.let { TranscriptionLanguagePolicy.conditionsOnLanguage(it) }
        }
        return conditions == false
    }

    private suspend fun logSuccess(
        taskId: String,
        result: String,
        durationMs: Long,
        /** TASK-713: share-origin gates the filter seed (review: the
         * isShareRequest derivation, not the raw source string). */
        isShareRequest: Boolean = false,
        isPartial: Boolean = false,
        failedChunkCount: Int = 0,
        /** TASK-276 AC3: the pre-punctuation original, kept when the pass changed the text. */
        rawTranscript: String? = null,
        /** TASK-121.4: the AI summary of a long transcript, when generation succeeded. */
        summary: String? = null,
        /** TASK-494: why an attended summary attempt produced none. */
        summarySkipReason: String? = null,
        /** TASK-1058: why a speaker-labels-on run delivered unlabeled text. */
        speakerSkipReason: String? = null,
        /** GH #92: the subtitle cues (sentence-level when token timing exists,
         *  else chunk-level), stored as JSON on the row. */
        segments: List<TimedSegment> = emptyList(),
        /** TASK-512: how the run was produced, persisted as the row's
         *  processing context (null on the text-LLM path). */
        processing: ProcessingContext? = null,
        /** TASK-546: what the backend reported it heard (null = not reported). */
        detectedLanguage: String? = null,
        /** TASK-546: the policy-resolved pin in force ("auto" when untouched). */
        languagePin: String? = null,
        /** GH #43: the superseded fast first-pass transcript, persisted when
         *  a two-pass run refined it (null on single-model runs). */
        firstPassTranscript: String? = null,
    ) {
        // TASK-1409 B2-fix (/simplify round): a SUCCESS close also drains
        // the kept-on-error set's entry for this id (the KDoc's own
        // claim; a stale entry would skip one later session delete).
        sessionsKeptOnError.remove(taskId)
        // TASK-785: the run-terminal cleanup is UNCONDITIONAL; only the row
        // write below stays row-conditional (a user-deleted row stays
        // deleted, no resurrect). Gating the cleanup on the row left a
        // rowless caller (the Open Transcribe provider, or a delete mid
        // flight) with a stale partial seed that surfaced much later as a
        // false "was interrupted" recovery offer, and forced every direct
        // caller into a logQueued pre-flight ritual.
        // TASK-699: the clear rides the SAME mutex as the heartbeat tick's
        // read+write, making clear-vs-tick atomic: a tick either completed
        // before the clear (mutex) or starts after it (the seed is already
        // null, the isNullOrBlank guard no-ops). No join, no field, no
        // ordering hazard - and no resurrection window (TASK-692 class).
        clearRecoverySeed(taskId)
        lastInterimRoomWriteMs.remove(taskId)
        // TASK-1037: terminal transition of the state machine ("COMPLETING +
        // logSuccess -> session rows deleted"). Unconditional and no-op when
        // no session exists, so every success arm (including non-session
        // paths) is covered without a session-specific branch.
        deleteSessionQuietly(taskId, "success")
        // TASK-1122 (GH #190): the column-scoped landing. The previous
        // getByTaskId SELECT * + whole-row update read the just-written
        // result back through the window, which is the first CursorWindow
        // wall a marathon run hits; the store now decides the inline-vs-
        // parts shape (spill lands parts first, flag last, one
        // transaction) and the UPDATE writes only the terminal columns.
        // An absent row stays absent (affected count 0): the old `?: return`
        // guarded the same deleted-stays-deleted contract.
        // TASK-1122 increment 2: the cues JSON spills under the same law
        // (it grows at the same rate as the text in the same row; spilling
        // only the text leaves the wall standing for diarized marathon
        // runs). Both payloads land in the one transaction, flags last.
        transcriptTextStore.withLanded(taskId, result, TimedSegmentsConverter.toJson(segments)) { resultColumn, resultInParts, cuesColumn, cuesInParts ->
            logDao.updateRunTerminal(taskId, com.antivocale.app.data.local.RunTerminalColumns(
                status = LogEntry.Status.SUCCESS.name,
                result = resultColumn,
                resultInParts = resultInParts,
                durationMs = durationMs,
                // Phase 6 device-leg finding: a parked row's cause line must
                // not survive its own completion (the 3h proof's SUCCESS row
                // carried "Interrupted by app restart").
                errorMessage = null,
                isPartial = isPartial, failedChunkCount = failedChunkCount,
                rawTranscript = rawTranscript,
                summary = summary,
                summarySkipReason = summarySkipReason,
                speakerSkipReason = speakerSkipReason,
                segments = cuesColumn,
                segmentsInParts = cuesInParts,
                processingContext = ProcessingContextConverter.toJson(processing),
                firstPassTranscript = firstPassTranscript,
                detectedLanguage = detectedLanguage,
                languagePin = languagePin)) > 0
        }
        // TASK-713's first-note seeding (GH #112 second half) was REMOVED by
        // maintainer direction (2026-10-08 road test): the Models filter
        // default is "All languages" and only an explicit user pick changes
        // it. The tour-completion seed went with it.
    }

    private suspend fun logError(taskId: String, errorMessage: String, durationMs: Long = 0) {
        // TASK-785: unconditional run-terminal cleanup, mirroring logSuccess.
        // TASK-699: same mutex discipline as logSuccess (see there); the
        // error path is the WORSE resurrection case (persistPipelineFailure
        // writes the seed right before this clear on mid-stream failures).
        clearRecoverySeed(taskId)
        lastInterimRoomWriteMs.remove(taskId)
        // TASK-1037: the close-as-partial arm of the state machine ("any +
        // error -> session rows deleted, assembled text kept as partial").
        // Unconditional no-op without a session; every error arm (including
        // the one that fired on a session stint's real failure) cleans up,
        // so no orphan session can outlive its row.
        // TASK-1409 B2-fix (rule 3): the set-aside no-fallback resume
        // arms kept the session DELIBERATELY (restorable; the typed
        // honest error is on the row), so their close skips the delete.
        if (taskId in sessionsKeptOnError) {
            sessionsKeptOnError.remove(taskId)
        } else {
            deleteSessionQuietly(taskId, "error")
        }
        // TASK-568: durationMs on an ERROR row is the decoded-at-failure
        // seconds written by the streaming catches (updateFailureDecodedMs),
        // not the wall-clock elapsed the callers used to pass (the very
        // confusion of the v1.5.x reports: four failures, four different
        // "lengths" that were processing time). A positive param still wins
        // (the non-streaming entry sites have no decoded figure).
        // TASK-1122: column-scoped like the success landing; the fallback
        // figure rides the small-column projection (a whole-row read here
        // would pull the salvaged interim text through the window for one
        // Long). A null read means the row is gone: deleted stays deleted.
        val storedDurationMs = logDao.durationMsByTaskId(taskId) ?: return
        logDao.closeAsError(taskId, errorMessage, if (durationMs > 0) durationMs else storedDurationMs)
    }

    private suspend fun updateInterimResult(
        taskId: String,
        accumulatedText: String,
        /** GH #43 review F3: phase 2 of a two-pass run passes false: the
         *  row keeps the complete first-pass text, but the crash-recovery
         *  state must keep refreshing or the 15s staleness gate misfires a
         *  false interruption dialog on a live refinement. */
        writeRow: Boolean = true,
        /** TASK-186 review F4: the early preview passes false. Its pass
         *  must not advance the throttle key, or the real chunk 0's row
         *  write lands inside the 5s window and History keeps showing the
         *  rough preview text after the notification has moved on. */
        advanceThrottle: Boolean = true,
    ) {
        // Throttle interim Room writes to the same 5s cadence as the partial-state save
        // (TASK-340 Fix 2b): every interim partial used to write Room, and each write
        // re-emitted the whole (bounded) log list through LogsViewModel. The final
        // result is written unconditionally by logSuccess, so skipping writes inside
        // the interval cannot lose text; notifications still fire per chunk via the
        // listener, which is NOT throttled here.
        val now = throttleClock()
        if (now - (lastInterimRoomWriteMs[taskId] ?: 0L) < PARTIAL_SAVE_INTERVAL_MS) return
        // NOTE (TASK-602 review F7): the key advances on EVERY pass, including
        // writeRow=false ones, so it means "last updateInterimResult pass", not
        // "last Room write"; a writeRow=true caller within 5s of a suppressed
        // pass still skips its row write (acceptable: the final logSuccess is
        // unconditional). The TASK-186 preview is the one caller exempted
        // (advanceThrottle=false): it writes but must not suppress the real
        // chunk 0 that follows it.
        if (advanceThrottle) lastInterimRoomWriteMs[taskId] = now

        // TASK-390: column-scoped update (no read): a whole-row write-back could
        // resurrect a row that a concurrent close (cancel/sweep) had just terminalized.
        // TASK-1122 increment 3 crash-survival contract: the ROW carries only
        // the preview head while PROCESSING; durability lives in the parts-
        // store seed below (non-session, always the FULL accumulated text;
        // TASK-1133 moved it out of DataStore) and the
        // session checkpoints (session runs); the full text lives in memory
        // and lands at the terminal writes. The row's isPartial partial-
        // survival role shrinks to the preview on a hard kill of a non-session
        // run; the recovery dialog still offers the FULL seed.
        if (writeRow) {
            transcriptTextStore.landPreview(taskId, accumulatedText)
        }

        // TASK-1037: NO seed arming for session runs. The recovery seed
        // feeds the interrupted-run dialog; a parked session has its own
        // resume surface, and a session's text riding that slot would offer
        // crash recovery for work that is merely paused (the TASK-602 class).
        // Engagement happens at one of two sites: the pipeline's header
        // event (before the run's first interim write) or the TASK-1128
        // measured crossing (mid-stream, after armed seed writes). The
        // rule keeping this return honest is therefore an ordering
        // invariant, not a position: any engage after the first interim
        // write must clear the armed seed (the dual-surface ban); the
        // measured engage site does.
        if (runIsSessionRun) return

        if (now - lastPartialSaveMs >= PARTIAL_SAVE_INTERVAL_MS) {
            lastPartialSaveMs = now
            try {
                // TASK-1142: the arm holds seedSaveMutex itself (the owner
                // read and the write must be atomic against the terminal
                // clear), so the former outer lock here is gone.
                armRecoverySeed(taskId, accumulatedText)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to save partial transcription state", e)
            }
        }
    }

    private suspend fun updateAudioDuration(taskId: String, audioDurationSeconds: Double) {
        // TASK-390: column-scoped, see updateInterimResult.
        logDao.updateAudioDuration(taskId, audioDurationSeconds)
    }

    /**
     * The duration a preprocessing failure leaves on the row (TASK-522),
     * shared by every failure catch: DurationTooLong carries the real length
     * it measured before rejecting (the whole-file pre-read, fired before
     * any chunk decodes); otherwise the decoded seconds so far repair the
     * metadata value (0.0 for metadata-less containers). A null error (the
     * generic pipeline catch) reduces to that rule alone.
     */
    private fun failureWritebackSeconds(e: PreprocessingError?, decodedSeconds: Double = 0.0): Double? = when {
        e is PreprocessingError.DurationTooLong && e.durationSeconds > 0.0 -> e.durationSeconds
        decodedSeconds > 0.0 -> decodedSeconds
        else -> null
    }

    /**
     * TASK-568: a run that dies mid-stream must not lose what it already
     * transcribed. With progressive display ON the throttled interim writes
     * mostly cover it; this FINAL write is unthrottled and also covers the
     * progressive-OFF case (otherwise nothing at all would survive). The
     * later logError keeps the result column, so the text stays visible on
     * the ERROR row. durationMs on the ERROR row becomes the decoded-at-
     * failure seconds (see logError).
     */
    private suspend fun persistPipelineFailureContext(
        taskId: String, accumulatedText: String, decodedSeconds: Double,
    ) {
        if (accumulatedText.isNotEmpty()) {
            transcriptTextStore.landFullInterim(taskId, accumulatedText)
        }
        if (decodedSeconds > 0.0) {
            logDao.updateFailureDecodedMs(taskId, (decodedSeconds * 1000).toLong())
        }
    }

    /**
     * TASK-679: one guarded breadcrumb write shared by the memory-class
     * failure arms (the OOM catch, the pre-flight load refusal, the decode
     * refusal fold). Request shape only: backend id, metadata duration, the
     * effective-VAD approximation (preference OR the active backend's forced
     * flag); the recorder itself owns the scrub contract. The outer runCatching
     * is belt-and-braces (the recorder never throws by contract).
     */
    private suspend fun recordMemoryBreadcrumb(
        context: Context,
        error: Throwable,
        filePath: String?,
        requestBackendId: String?,
    ) {
        runCatching {
            oomBreadcrumbRecorder.record(
                context = context,
                error = error,
                requestBackendId = requestBackendId,
                audioDurationSeconds = filePath?.let {
                    runCatching { audioPreprocessor.getAudioDuration(it) }.getOrNull()
                },
                vadEnabled = runCatching { preferencesManager.vadEnabled.first() }
                    .getOrDefault(false) ||
                    backendManager.getActiveBackend()?.requiresVadAlignedChunking == true,
            )
        }
    }

    /**
     * TASK-570: one builder for the structured failure context persisted on
     * the ERROR row (backend, provider, version, chunk coverage, durations).
     * Every read is runCatching-wrapped: diagnostics must never turn a
     * failure into a crash.
     */
    private suspend fun persistFailureContext(
        taskId: String,
        error: Throwable,
        context: Context,
        processedChunks: Int? = null,
        failedChunks: Int? = null,
        blankChunks: Int? = null,
        retriedChunks: Int? = null,
        metadataSeconds: Double? = null,
        decodedSeconds: Double? = null,
        backendId: String? = null,
    ) {
        // Whole body guarded, not just the reads: a JSONException on a
        // non-finite double or a SQLiteException on a locked DB must never
        // escape this helper (the OOM catch site calls it; an exception
        // raised inside a catch block is not caught by the sibling handler
        // and would abort the service's queue loop).
        runCatching {
            val version = com.antivocale.app.util.FeedbackHelper.currentVersionName(context)
            val provider = runCatching {
                InferenceProvider.resolve(preferencesManager.inferenceProvider.first())
            }.getOrNull()
            val resolvedBackend = backendId
                ?: runCatching { backendManager.getActiveBackend()?.id }.getOrNull()
            logDao.updateFailureContext(
                taskId,
                FailureContextJson.toJson(
                    FailureContext(
                        errorClass = (error as? PipelineFailure)?.cause
                            ?.let { "PipelineFailure(${it::class.simpleName})" }
                            ?: "${error::class.simpleName}",
                        // TASK-904: a sibling-switch heal is a different
                        // outcome than a re-download heal; the report line
                        // (and its frequency stat) must tell them apart.
                        // Unwraps PipelineFailure.cause so the two fields
                        // above and this one can never disagree about the
                        // same failure.
                        siblingHealed = ((error as? PipelineFailure)?.cause ?: error)
                            .let { it as? TranscriptionException.ModelLoadError }
                            ?.switchedToSibling == true,
                        backendId = resolvedBackend,
                        provider = provider,
                        appVersion = version,
                        processedChunks = processedChunks,
                        failedChunks = failedChunks,
                        blankChunks = blankChunks
                            ?: (error as? TranscriptionException.NoTranscriptionProduced)?.blankChunks
                            ?: (error as? BlankSegmentsException)?.blankChunks,
                        retriedChunks = retriedChunks
                            ?: (error as? TranscriptionException.NoTranscriptionProduced)?.retriedChunks
                            ?: (error as? BlankSegmentsException)?.retriedChunks
                            // TASK-691: a wedge INSIDE the ladder loses the
                            // retried count unless it rides the abort transport.
                            ?: (error as? WedgeAbortException)?.retriedChunks,
                        metadataSeconds = metadataSeconds,
                        decodedSeconds = decodedSeconds,
                    )))
        }
    }

    /**
     * TASK-568: carries the failure point out of the streaming loop so the
     * caller can word the error notification as decoded-of-total ("failed
     * after 23 of 77 minutes") instead of a bare error string. The cause is
     * the original exception (a [PreprocessingError] on the typed path);
     * [userFacingErrorMessage] unwraps it so typed preprocessing advice
     * still reaches the notification.
     */
    class PipelineFailure(
        cause: Throwable,
        val decodedSeconds: Double,
        val totalSeconds: Double,
    ) : IllegalStateException("Pipeline failed: ${cause.message}", cause)

    /**
     * TASK-606 F2: a chunk generation timeout means the LLM engine is
     * wedged, not that the chunk is hard. Feeding it to retryChunkWithGc
     * burns a second full ceiling per chunk and letting the loop continue
     * burns one per remaining chunk (a 30-chunk recording at 2 x 5min each
     * was a ~5-hour foreground crawl). The loops abort the whole run
     * instead; LlmManager's engineWedged flag makes the surviving
     * generations fail fast.
     */
    class WedgeAbortException(cause: Throwable, val retriedChunks: Int? = null) :
        IllegalStateException(
            "LLM engine wedged (chunk generation timeout); run aborted to spare the remaining chunks",
            cause)

    /**
     * TASK-664: a pipeline chunk whose first decode was EMPTY, held until the
     * next stream event so the ladder can borrow its head as neighbor overlap
     * (the stream hands chunks over one at a time). [previousSamples] is the
     * chunk's actual previous neighbor, captured at hold time. TASK-1037:
     * the sample range rides along so the checkpoint sink (which lives in
     * the one delivery helper) can write a row for a ladder-RECOVERED held
     * chunk at its true global position.
     */
    private data class HeldEmptyChunk(
        val previousSamples: FloatArray?,
        val samples: FloatArray,
        val sampleRate: Int,
        val startMs: Long,
        val endMs: Long,
        val index: Int,
        val startSample: Long,
        val endSample: Long,
    )

    /**
     * TASK-1037: a session stint that parked at a chunk boundary (the
     * cooperative-pause flag honored between chunks). NOT an error: it rides
     * [Result.failure] only because the pipeline's contract is
     * Result-shaped, and [processRequestInner] intercepts it at one site
     * BEFORE any error surface (no logError, no listener.onError, no Tasker
     * reply, no demotion), parks the session and the row, and returns. The
     * stint never returns success, so every post-pass (punctuation, summary,
     * the final generative pass) still runs exactly once, at the true end
     * of the resumed run.
     */
    internal class SessionPaused(
        val accumulatedText: String,
        val decodedSeconds: Double,
        val totalDurationSeconds: Double,
    ) : IllegalStateException("transcription session paused at a chunk boundary")

    /**
     * TASK-1068: a session pause honored INSIDE the windowed speaker pass
     * (post-stint: the decode is complete, the pass is the remaining work).
     * CancellationException-shaped so [degradeTo] and every other
     * cancel-shaped handler on the throw-to-catch path rethrows it instead
     * of degrading the transcript to unlabeled; it is NOT a job
     * cancellation, so the coroutine that catches it stays alive and can
     * run the park's suspend writes. [processRequestInner] intercepts it
     * at the speaker-pass site (the same contract as [SessionPaused]: no
     * error surface), parks the session and the row, and returns.
     */
    internal class SpeakerPassPaused :
        CancellationException("transcription session paused inside the windowed speaker pass")

    /**
     * TASK-1037: the frozen identity of a fresh run's would-be session,
     * computed once in [processRequestInner] (where source and sender
     * live) and consumed at the pipeline's header event, where the decoded
     * duration decides whether a session engages at all. Null on every
     * ineligible request (short audio, Tasker and Open Transcribe origins,
     * non-audio types). TASK-1230: the language pin is STAMPED at load
     * time (the same snapshot the row records), not resolved at probe
     * time, because the phase-2 backend is unknown until the load.
     */
    private data class SessionRunContext(
        val languagePin: String,
        val source: String?,
        val sourcePackage: String?,
        val senderName: String?,
    )

    /**
     * TASK-1037/1128: the ONE [TranscriptionSessionEntity] construction.
     * Both engage arms (the header engage and the TASK-1128 measured
     * engage) consume this builder, so a new column has a single edit
     * point. The arms differ only in the identity context they freeze,
     * the resolved prompt, the claimed total output and the compute
     * already spent at engage time; every other field is shared and
     * owned here (speakerCountHint per TASK-1088, chunkCapSeconds per
     * TASK-1111: both frozen at the engage, the resume ratchet never
     * widens them).
     */
    private fun engageEntity(
        identity: SessionRunContext,
        taskId: String,
        filePath: String,
        prompt: String,
        backendId: String,
        modelPath: String,
        chunkCapSeconds: Int,
        totalOutputSamples: Long?,
        computeMs: Long,
    ): TranscriptionSessionEntity {
        val now = System.currentTimeMillis()
        val file = java.io.File(filePath)
        return TranscriptionSessionEntity(
            taskId = taskId,
            filePath = filePath,
            fileSizeBytes = runCatching { file.length() }.getOrDefault(0L),
            fileMtimeMs = runCatching { file.lastModified() }.getOrDefault(0L),
            backendId = backendId,
            modelPath = modelPath,
            languagePin = identity.languagePin,
            speakerCountHint = runSpeakerCountHint,
            chunkCapSeconds = chunkCapSeconds,
            prompt = prompt,
            source = identity.source ?: "",
            sourcePackage = identity.sourcePackage,
            senderName = identity.senderName,
            state = TranscriptionSessionEntity.STATE_ACTIVE,
            totalOutputSamples = totalOutputSamples,
            accumulatedComputeMs = computeMs,
            createdAtMs = now,
            updatedAtMs = now,
        )
    }

    /**
     * TASK-1037: what [prepareSessionResume] decided, and everything the
     * service needs to hydrate the queued resume request from the session
     * row (so the intent cannot disagree with persisted state; the resume
     * intent itself carries only the task id and a flag).
     */
    sealed interface SessionResumePlan {
        /** The session is resumable; these fields replace the placeholder request's. */
        data class Ready(
            val filePath: String,
            val prompt: String,
            val source: String?,
            val sourcePackage: String?,
            val senderName: String?,
            val backendOverride: String,
            val languageOverride: String?,
            /** TASK-1409 B1-fix3 (review rule 6): the FROZEN TinyASR pack the
             * stint must reload (null for every other backend and for a
             * session whose backend is not tinyasr). */
            val tinyasrPackDir: String? = null,
        ) : SessionResumePlan

        /** The session cannot resume; it is ALREADY closed as partial with the stated reason. */
        data class Closed(val reason: String) : SessionResumePlan

        /** No session for this task id (never existed, or already terminal): a no-op. */
        data object NoSession : SessionResumePlan
    }

    /**
     * TASK-622: the progressive path's no-text terminal state (all segments
     * blank, or a fail+blank mix). Carries the blank count to the ERROR row
     * the same way [TranscriptionException.NoTranscriptionProduced] does,
     * and TASK-664 the ladder count with it.
     */
    class BlankSegmentsException(
        blankChunks: Int,
        message: String,
        retriedChunks: Int? = null,
    ) : IllegalStateException(message) {
        val blankChunks: Int = blankChunks
        val retriedChunks: Int? = retriedChunks
    }

    /**
     * The one streaming-failure tail (TASK-568, shared by both catches):
     * persist the salvaged text and the decoded-at-failure seconds, keep the
     * row length at the larger of header-total and writeback (TASK-522's
     * DurationTooLong-measured length or the decoded seconds, which repairs
     * the metadata-less container), and wrap the failure so the notification
     * site can append the decoded-of-total sentence.
     */
    private suspend fun pipelineFailed(
        taskId: String,
        cause: Throwable,
        accumulatedText: String,
        decodedSeconds: Double,
        totalDurationSeconds: Double,
        processedChunks: Int,
        failedChunks: Int,
        blankChunks: Int = 0,
        context: Context,
        backendId: String?,
        retriedChunks: Int = 0,
    ): Result<Nothing> {
        persistPipelineFailureContext(taskId, accumulatedText, decodedSeconds)
        persistFailureContext(
            taskId, cause, context,
            processedChunks = processedChunks, failedChunks = failedChunks,
            blankChunks = blankChunks.takeIf { it > 0 },
            retriedChunks = retriedChunks.takeIf { it > 0 },
            metadataSeconds = totalDurationSeconds, decodedSeconds = decodedSeconds,
            backendId = backendId)
        failureWritebackSeconds(cause as? PreprocessingError, decodedSeconds)
            ?.takeIf { it > totalDurationSeconds }
            ?.let { updateAudioDuration(taskId, it) }
        return Result.failure(PipelineFailure(cause, decodedSeconds, totalDurationSeconds))
    }

    // ---- Chunk Retry ----

    /**
     * Serializes the seed's timestamp writes (the heartbeat's tick and
     * updateInterimResult's partial save) against the terminal clear:
     * TASK-1133 split the seed (text in the parts store, timestamp in
     * DataStore), so the old read-then-regress text hazard is gone; what
     * remains ordered is a tick's refresh versus [clearRecoverySeed], so
     * a clear cannot interleave with a refresh and resurrect a fresh
     * timestamp for cleared-away text.
     */
    private val seedSaveMutex = Mutex()

    /**
     * TASK-692/696: the seed heartbeat refreshes the seed's TIMESTAMP every
     * [PARTIAL_SAVE_INTERVAL_MS] so the recovery staleness gate sees a live
     * run: a silent decode stretch that outlasts the gate would otherwise
     * let a reopen mid-run offer crash recovery for a LIVE run (TASK-602 F1
     * class). TASK-1133: the tick is timestamp-only (the text lives in the
     * parts store and only changes on a real partial save); the
     * seed-owner gate keeps it a no-op when nothing was seeded, and
     * every refresh goes through [seedSaveMutex]. TASK-699 stage 2: the one
     * span is the run-level one (processRequest), so every stretch of a
     * seeded run ticks, including the emitInterim first decode whose
     * partials also refresh the seed themselves (a tick there is a
     * redundant-but-harmless extra refresh, and the mutex keeps it ordered
     * against the partial saves).
     */
    private fun CoroutineScope.launchSeedHeartbeat(spanTaskId: String): Job = launch {
        while (isActive) {
            delay(PARTIAL_SAVE_INTERVAL_MS)
            // A tick failure must never fail the covered stretch: the read
            // and write are DataStore IO, and a throwing child of the plain
            // builder scope would cancel the covered decode with it (every
            // span runs on one); a skipped tick is harmless.
            try {
                // TASK-699 stage 2 (review F1/F2): a run that has not seeded
                // itself must not tick at all - neither to waste the read nor
                // to refresh a FOREIGN stale seed and keep a dead run's
                // recovery offer alive past the staleness gate. Skip, not
                // exit: the seed arms mid-run (first interim), later ticks
                // must run. TASK-1142: the gate is THIS span's run's
                // ownership, not mere non-null: a concurrent foreign run
                // must never refresh a seed it does not own, or a dead
                // owner's offer would outlive the staleness gate.
                if (seedOwnerTaskId == spanTaskId) {
                    // TASK-1133: the text is unchanged; only the timestamp
                    // needs the refresh (a tiny edit now that the text
                    // lives in the store).
                    seedSaveMutex.withLock {
                        preferencesManager.refreshPartialTranscriptionTimestamp()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // skip this tick, including Errors: the invariant is that a
                // tick failure never fails the covered stretch
            }
        }
    }

    /**
     * TASK-699 stage 2: THE one seed heartbeat span, run-level. A stretch
     * longer than the staleness gate would otherwise age the phase-2 seed
     * and let a reopen mid-run offer crash recovery for a live run
     * (TASK-602 F1 class); one span at [processRequest] ticks across every
     * stretch of the run, so no per-stretch wrapping exists (and none may
     * return: see the LadderRoutingContractTest count). Only the run that
     * owns the armed seed ticks (seedOwnerTaskId == its own taskId; the
     * TASK-1142 ownership key): a never-seeding run costs
     * nothing, and a stale foreign seed is left to age out. The builder
     * scope and the join let an in-flight seed write settle at run end;
     * the join adds at most one in-flight write of latency to completion,
     * accepted (review F5) over a cancel-without-join that could drop a
     * legitimate refresh mid-write.
     */
    private suspend fun <T> withSeedHeartbeat(taskId: String, block: suspend () -> T): T =
        coroutineScope {
            val heartbeat = launchSeedHeartbeat(taskId)
            try {
                block()
            } finally {
                withContext(NonCancellable) { heartbeat.cancelAndJoin() }
            }
        }

    /**
     * TASK-664 (GH #119): the empty-chunk ladder at the per-chunk decode
     * sites, after their first decode returned a blank SUCCESS (blank
     * FAILURES keep the existing retryChunkWithGc arms). Null means the
     * chunk stays an honestly-empty blank and the caller's blank accounting
     * is unchanged; only a wedge escapes as a failure so the arm's existing
     * abort owns the run. [decode] carries the caller's decode call (the
     * whole-file arm passes the streaming variant, the call its first pass
     * used; its partial callback discards partials); counting the ladder
     * entry is the caller's job (it owns the retriedChunks observable).
     */
    private suspend fun recoverEmptyChunk(
        chunk: FloatArray,
        sampleRate: Int,
        previousChunk: FloatArray?,
        nextChunk: FloatArray?,
        decode: suspend (FloatArray) -> Result<TranscriptionResult>,
    ): Result<TranscriptionResult>? {
        // TASK-696: the rungs never emit partials. TASK-699 stage 2: the
        // per-stretch heartbeat is gone; the run-level span (processRequest)
        // ticks across the whole run, rungs included.
        val outcome = EmptyChunkRecovery.recover(chunk, sampleRate, previousChunk, nextChunk, decode)
        return when (outcome) {
            is EmptyChunkRecovery.Outcome.Recovered -> Result.success(outcome.result)
            is EmptyChunkRecovery.Outcome.EngineWedged -> Result.failure(outcome.error)
            EmptyChunkRecovery.Outcome.StillEmpty -> null
        }
    }

    /**
     * The one entry predicate of the empty-chunk ladder: a blank SUCCESS
     * while the seam is on. Blank FAILURES never enter (they keep the
     * retryChunkWithGc arms); the tests flip the seam to pin the
     * pre-ladder contract.
     */
    private fun needsEmptyChunkRecovery(firstPass: Result<TranscriptionResult>): Boolean =
        firstPass.getOrNull()?.text?.isBlank() == true && emptyChunkRecoveryEnabled

    /**
     * The blank gate shared by the offline chunk arms (progressive and
     * parallel): a blank first-pass SUCCESS enters the bounded recovery
     * ladder before the arm's blank accounting; anything else is returned
     * unchanged (non-empty passes and failures take zero extra work).
     * [onLadderEntry] fires only when the ladder actually runs; the caller
     * owns the retriedChunks observable (a plain Int on the progressive
     * arm, the atomic counter on the parallel one).
     */
    private suspend fun decodeWithEmptyChunkRecovery(
        backend: TranscriptionBackend,
        firstPass: Result<TranscriptionResult>,
        chunks: List<FloatArray>,
        index: Int,
        sampleRate: Int,
        prompt: String,
        onLadderEntry: () -> Unit,
        /** TASK-1409 A2: the gate arms pass the per-file decode (the rungs
         *  decode under the file's decided language); null = the plain
         *  per-call [backend.transcribeAudio]. */
        decode: (suspend (FloatArray) -> Result<TranscriptionResult>)? = null,
    ): Result<TranscriptionResult> {
        if (!needsEmptyChunkRecovery(firstPass)) return firstPass
        onLadderEntry()
        return recoverEmptyChunk(
            chunk = chunks[index],
            sampleRate = sampleRate,
            previousChunk = chunks.getOrNull(index - 1),
            nextChunk = chunks.getOrNull(index + 1),
        ) { feed ->
            decode?.invoke(feed)
                ?: backend.transcribeAudio(samples = feed, sampleRate = sampleRate, prompt = prompt)
        } ?: firstPass
    }

    /** Retries after GC to reclaim ONNX tensor memory on low-RAM devices. */
    private suspend fun retryChunkWithGc(
        backend: TranscriptionBackend,
        samples: FloatArray,
        sampleRate: Int,
        prompt: String,
        /** TASK-1409 A2: the gate arms' per-file decode (see
         *  [decodeWithEmptyChunkRecovery]). */
        decode: (suspend (FloatArray) -> Result<TranscriptionResult>)? = null,
    ): Result<TranscriptionResult> {
        System.gc()
        delay(100)
        // TASK-698: the retry re-decodes the same chunk the wrapped first
        // pass just failed. TASK-699 stage 2: the run-level span covers it.
        return decode?.invoke(samples)
            ?: backend.transcribeAudio(samples = samples, sampleRate = sampleRate, prompt = prompt)
    }

    // ---- Utilities ----

    /**
     * Saved model path for [backendId], read via the registry descriptor's model-path
     * flow (TASK-322; the descriptor for the LLM backend already points at the generic
     * [PreferencesManager.modelPath]). Any unknown id degrades to the generic one,
     * matching the former string-keyed when.
     */
    private suspend fun modelPathForBackend(backendId: String): String {
        val descriptor = backendRegistry.byBackendId(backendId)
        return when {
            descriptor != null -> descriptor.modelPathFlow(preferencesManager).first()
            else -> preferencesManager.modelPath.first()
        } ?: ""
    }

    internal fun formatEta(
        remainingSeconds: Long,
        confidence: TranscriptionCalibrator.CalibrationProfile.Confidence
    ): String {
        if (remainingSeconds <= 0) return ""
        return when (confidence) {
            TranscriptionCalibrator.CalibrationProfile.Confidence.HIGH -> {
                when {
                    remainingSeconds < 60 -> "${remainingSeconds}s remaining"
                    remainingSeconds < 3600 -> {
                        val min = remainingSeconds / 60
                        val sec = remainingSeconds % 60
                        "~${min}m ${sec}s remaining"
                    }
                    else -> {
                        val hr = remainingSeconds / 3600
                        val min = (remainingSeconds % 3600) / 60
                        "~${hr}h ${min}m remaining"
                    }
                }
            }
            TranscriptionCalibrator.CalibrationProfile.Confidence.LOW -> {
                val min = remainingSeconds / 60
                val sec = remainingSeconds % 60
                "Est. ~${min}m ${sec}s remaining"
            }
            else -> ""
        }
    }

    internal fun ceilDiv(a: Int, b: Int): Int = (a + b - 1) / b

    internal fun aggregateConfidence(current: Float?, next: Float?): Float? {
        if (current == null) return next
        if (next == null) return current
        return minOf(current, next)
    }

    internal fun queueAwareAudioLabel(queuePosition: Int, queueTotal: Int): String =
        if (queueTotal > 1) "Processing audio ($queuePosition of $queueTotal)…"
        else "Processing audio…"

    /**
     * TASK-1077 (code review 2026-12-07): one inherited missing range with
     * its SHARE of the stored unresolved-failure count. A gap left by N
     * adjacent failed chunks carries N: a heal that closes the gap drops
     * all N at once (a once-only decrement would leave a ghost count with
     * nothing missing).
     */
    private data class SeedGap(val start: Long, val endExclusive: Long, var share: Int)

    /**
     * Distributes [total] across [gaps] proportionally to width (largest
     * remainder; the last gap takes the residue so the shares sum to
     * exactly [total]). Called once at resume seeding.
     */
    private fun distributeFailureShares(gaps: MutableList<SeedGap>, total: Int) {
        if (gaps.isEmpty() || total <= 0) return
        // Gaps are only created with strictly positive width, so the width
        // sum is positive; the remainder is at most gaps.size - 1.
        val widths = gaps.map { (it.endExclusive - it.start).toDouble() }
        val widthSum = widths.sum()
        val floors = widths.map { (it / widthSum * total).toInt() }
        gaps.forEachIndexed { i, g -> g.share = floors[i] }
        val remainder = total - floors.sum()
        // Largest remainders first, ties by index; the sum stays exact.
        gaps.indices.sortedByDescending { i -> widths[i] / widthSum * total - floors[i] }
            .take(remainder)
            .forEach { gaps[it].share++ }
    }

    /**
     * The heal consumption: when a decoded chunk's range exactly closes a
     * seed gap (start inside it, end at its end), the gap's whole share
     * resolves and is removed. Partial covers (subdivided grids) resolve
     * nothing: conservative, convergent, and the delivered events view
     * stays exact regardless.
     */
    private fun consumeSeedGapHeal(gaps: MutableList<SeedGap>, chunkStart: Long, chunkEnd: Long): Int {
        val idx = gaps.indexOfFirst { gap ->
            chunkStart >= gap.start && chunkEnd == gap.endExclusive
        }
        if (idx < 0) return 0
        return gaps.removeAt(idx).share
    }

    internal fun queueAwareChunkLabel(completed: Int, totalChunks: Int, queuePosition: Int, queueTotal: Int): String =
        if (queueTotal > 1) "Processing chunk $completed/$totalChunks ($queuePosition of $queueTotal)…"
        else "Processing chunk $completed/$totalChunks…"
}
