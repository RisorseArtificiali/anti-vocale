package com.antivocale.app.ui.viewmodel

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.antivocale.app.R
import com.antivocale.app.ui.components.LanguageOption
import com.antivocale.app.ui.components.TranscriptionLanguagePicker
import com.antivocale.app.ui.components.languageOptionsFor
import com.antivocale.app.ui.components.transcriptionPickerFor
import com.antivocale.app.BuildConfig
import com.antivocale.app.data.BackupArchiveCodec
import com.antivocale.app.data.BackupHistoryCodec
import com.antivocale.app.data.DiscoveredModel
import com.antivocale.app.data.ExternalModelRecord
import com.antivocale.app.data.HuggingFaceApiClient
import com.antivocale.app.data.HuggingFaceAuthManager
import com.antivocale.app.data.HuggingFaceOAuthConfig
import com.antivocale.app.data.HuggingFaceTokenManager
import com.antivocale.app.data.ModelDiscovery
import com.antivocale.app.data.ModelFamily
import com.antivocale.app.data.ActiveModelRepository
import com.antivocale.app.data.InstalledBackend
import com.antivocale.app.data.PerAppPreferencesManager
import com.antivocale.app.data.ShortcutIconStore
import com.antivocale.app.transcription.BackendRegistry
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.saveVoiceNoteDetectionEnabled
import com.antivocale.app.data.saveVoiceNoteIncomingOnly
import com.antivocale.app.data.saveVoiceNoteTreeUri
import com.antivocale.app.data.voiceNoteDetectionEnabled
import com.antivocale.app.data.voiceNoteIncomingOnly
import com.antivocale.app.data.voiceNoteIncomingSkipCount
import com.antivocale.app.data.voiceNoteTreeUri
import com.antivocale.app.data.ShareShortcutManager
import com.antivocale.app.data.ShareTargetManager
import com.antivocale.app.data.TranscriptionCalibrator
import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.transcription.BuiltInBackendIds
import com.antivocale.app.transcription.InferenceProvider
import com.antivocale.app.transcription.Language
import com.antivocale.app.transcription.PunctuationPolicy
import com.antivocale.app.transcription.TranscriptionLanguagePolicy
import com.antivocale.app.manager.LlmManager
import com.antivocale.app.transcription.TranscriptionBackendManager
import com.antivocale.app.transcription.diarization.PendingSpeakerEnrollment
import com.antivocale.app.transcription.diarization.SpeakerEnrollError
import com.antivocale.app.transcription.diarization.SpeakerEnroller
import com.antivocale.app.transcription.diarization.SpeakerIdentity
import com.antivocale.app.transcription.diarization.SpeakerIdentityStore
import com.antivocale.app.transcription.diarization.SpeakerSensitivity
import com.antivocale.app.ui.appearance.LauncherIconManager
import com.antivocale.app.ui.appearance.LauncherIconVariant
import com.antivocale.app.ui.ReadingMode
import com.antivocale.app.ui.theme.ThemeMode
import com.antivocale.app.ui.theme.TextScale
import com.antivocale.app.ui.theme.fromName
import com.antivocale.app.ui.theme.ThemeType
import com.antivocale.app.util.LanguageNames
import com.antivocale.app.util.LocaleManager
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.File
import java.util.zip.ZipOutputStream
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

/**
 * ViewModel for the Settings screen.
 *
 * Manages:
 * - Keep-alive timeout configuration
 * - Model auto-unload settings
 * - HuggingFace token management (manual and OAuth)
 */
@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val externalRecordsProvider: com.antivocale.app.data.ExternalModelRecordsProvider,
    application: Application,
    private val preferencesManager: PreferencesManager,
    private val logDao: com.antivocale.app.data.local.LogDao,
    private val huggingFaceTokenManager: HuggingFaceTokenManager,
    val huggingFaceAuthManager: HuggingFaceAuthManager,
    private val huggingFaceApiClient: HuggingFaceApiClient,
    val perAppPreferencesManager: PerAppPreferencesManager,
    // TASK-741: the scheduled folder watch (records + snapshots).
    private val scheduledFolderStore: com.antivocale.app.data.ScheduledFolderStore,
    val transcriptionCalibrator: TranscriptionCalibrator,
    private val backendManager: TranscriptionBackendManager,
    private val llmManager: LlmManager,
    private val shareTargetManager: ShareTargetManager,
    // TASK-271: permission grants have no observable state, so the grant
    // paths poke the coordinator for a re-evaluation.
    // WhatsApp Business support: one coordinator per voice-note source.
    private val voiceNoteDetectionCoordinators: com.antivocale.app.data.VoiceNoteDetectionCoordinators,
    // TASK-826: the grant-acceptance policy's owner (see acceptVoiceNoteGrant).
    private val voiceNoteTreeGrant: com.antivocale.app.data.VoiceNoteTreeGrant,
    private val shareShortcutManager: ShareShortcutManager,
    private val backendRegistry: BackendRegistry,
    private val shortcutIconStore: ShortcutIconStore,
    private val activeModelRepository: ActiveModelRepository,
    private val launcherIconManager: LauncherIconManager,
    // TASK-681: the LAN-offload connection probe runs through the real
    // backend (its OkHttp timeouts are the fail-fast contract).
    private val remoteOmnivoiceBackend: com.antivocale.app.transcription.RemoteOmnivoiceBackend,
    // TASK-679: the resident-models memory panel reads through the same
    // recorder that writes the post-OOM breadcrumb.
    private val oomBreadcrumbRecorder: com.antivocale.app.transcription.OomBreadcrumbRecorder,
    // TASK-670 (GH #83): the speaker-identity enrollment seam (TASK-670
    // simplify F2: the pipeline itself lives in SpeakerEnroller).
    private val speakerEnroller: SpeakerEnroller,
    private val speakerIdentityStore: SpeakerIdentityStore,
    // TASK-1122 (GH #190): the transcript-parts seam (the backup arms'
    // full-text read and spill-aware write).
    private val transcriptTextStore: com.antivocale.app.data.local.TranscriptTextStore,
) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "SettingsViewModel"
    }

    val llmIsReadyFlow: StateFlow<Boolean> = llmManager.isReadyFlow
    val llmRemainingTimeSeconds: Long? get() = llmManager.getRemainingTimeSeconds()

    /**
     * True when an LLM (Gemma) model path is configured: the exact
     * precondition the punctuation and summary passes gate on at runtime
     * (the orchestrator reads the same preference). Settings rows that can
     * never run without a Gemma hide behind this flag instead of silently
     * no-oping (TASK-507).
     */

    // TASK-509: ONE warmed preference read at construction (was three
    // independent runBlocking first() seeds: each a main-thread DataStore read
    // at ViewModel construction, normally instant via the AppModule cache but
    // N mutex waits pre-warm-up). A single read serves every seed below.
    private val warmedPrefs: WarmedPrefs = runBlocking {
            WarmedPrefs(
                modelConfigured = !preferencesManager.modelPath.first().isNullOrBlank(),
                punctuationPrompt = preferencesManager.punctuationPrompt.first(),
                keywordBiasing = preferencesManager.keywordBiasing.first(),
                biasingScore = preferencesManager.biasingScore.first(),
                summaryPrompt = preferencesManager.summaryPrompt.first(),
                summaryPreset = preferencesManager.summaryPreset.first(),
                transcriptionAdvancedExpanded =
                    preferencesManager.settingsTranscriptionAdvancedExpanded.first(),
        )
    }

    private data class WarmedPrefs(
        val modelConfigured: Boolean,
        val punctuationPrompt: String,
        val keywordBiasing: String = "",
        val biasingScore: Float = com.antivocale.app.data.PreferencesManager.DEFAULT_BIASING_SCORE,
        val summaryPrompt: String,
        /** TASK-993: seeds the preset picker (no first-frame flash). */
        val summaryPreset: String,
        /** TASK-588.1: seeds the advanced-reveal state (no first-frame flash). */
        val transcriptionAdvancedExpanded: Boolean,
    )

    val gemmaConfigured: StateFlow<Boolean> = preferencesManager.modelPath
        .map { !it.isNullOrBlank() }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            // Seeded synchronously from the preference cache (the TASK-485
            // idiom, see currentPunctuationPrompt): a plain false would flash
            // the Gemma rows out for a frame on first Settings open.
            initialValue = warmedPrefs.modelConfigured
        )

    // Keep-alive timeout options in minutes
    val timeoutOptions = listOf(1, 2, 5, 10, 15, 30, 60)

    // Language options with display names (native names: users find their
    // language by its own name). TASK-353: sorted at READ time per the active
    // app locale; see languageOptionsFor below.
    val languageOptions: List<LanguageOption> =
        languageOptionsFor(LocaleManager.effectiveLocale())

    /**
     * TASK-458: the Transcription Language picker follows the ACTIVE backend.
     * The offered codes derive from
     * [ActiveModelRepository.offeredLanguageCodes] (GH #78: the hardcoded
     * list could drift from per-backend support; TASK-546 AC3 made the
     * repository the single owner so the History chip's re-run picker shares
     * the exact derivation), so the UI list always matches what the
     * recognizer actually consumes. Until the first emission the picker
     * starts disabled (the default backend, Parakeet, conditions on no
     * language at all).
     */
    val transcriptionLanguagePicker: StateFlow<TranscriptionLanguagePicker> =
        activeModelRepository.offeredLanguageCodes
            .map { offered ->
                transcriptionPickerFor(
                    offered,
                    LocaleManager.effectiveLocale(),
                    phoneLanguage = LocaleManager.phoneLanguage(getApplication()),
                )
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000),
                initialValue = transcriptionPickerFor(
                    emptySet(),
                    LocaleManager.effectiveLocale(),
                    phoneLanguage = LocaleManager.phoneLanguage(getApplication()),
                ),
            )

    // Theme options
    val themeOptions = ThemeType.entries
    val themeModeOptions = ThemeMode.entries

    // Current keep-alive timeout from preferences
    val keepAliveTimeout: StateFlow<Int> = preferencesManager.keepAliveTimeout
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_KEEP_ALIVE_TIMEOUT
        )

    // TASK-515: subtitles-or-transcribe choice timeout
    val subtitleChoiceTimeout: StateFlow<Int> = preferencesManager.subtitleChoiceTimeoutMinutes
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_SUBTITLE_CHOICE_TIMEOUT_MINUTES
        )
    // Subtitle-choice timeout options in minutes (the keepAlive precedent:
    // presentation data lives here, only the default lives in the data layer)
    val subtitleTimeoutOptions = listOf(1, 2, 5, 10)

    // Auto-copy transcription results preference
    val autoCopyEnabled: StateFlow<Boolean> = preferencesManager.autoCopyEnabled
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_AUTO_COPY_ENABLED
        )

    // Output folder for auto-saving transcripts as .txt (issue #14). null = disabled.
    val outputFolderUri: StateFlow<String?> = preferencesManager.outputFolderUri
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = null
        )

    // GH #92: auto-save file format (TXT | TXT_TIMED | SRT | VTT). Default TXT.
    val transcriptExportFormat: StateFlow<String> = preferencesManager.transcriptExportFormat
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_TRANSCRIPT_EXPORT_FORMAT
        )

    // GH #211: what a Markdown auto-save carries (MarkdownExport.Content name).
    // Read only when the format is MD; default TRANSCRIPT.
    val markdownExportContent: StateFlow<String> = preferencesManager.markdownExportContent
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_MARKDOWN_EXPORT_CONTENT
        )

    // GH #223 (TASK-1195): source-audio-named auto-save file names, opt-in.
    val autoSaveSourceNames: StateFlow<Boolean> = preferencesManager.autoSaveSourceNames
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_AUTO_SAVE_SOURCE_NAMES
        )

    // VAD silence stripping preference
    val vadEnabled: StateFlow<Boolean> = preferencesManager.vadEnabled
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_VAD_ENABLED
        )

    // GH #67 (scoped): the silent-audio freezer protection, opt-in.
    val freezeProtectionEnabled: StateFlow<Boolean> = preferencesManager.freezeProtectionEnabled
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_FREEZE_PROTECTION_ENABLED
        )

    // Progressive transcription display preference
    val progressiveTranscription: StateFlow<Boolean> = preferencesManager.progressiveTranscription
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_PROGRESSIVE_TRANSCRIPTION
        )

    // TASK-186: early preview of the pipeline's first chunk (default off).
    val earlyPreviewEnabled: StateFlow<Boolean> = preferencesManager.earlyPreviewEnabled
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_EARLY_PREVIEW
        )

    /** TASK-684 (GH #109): the generic-interrupted summary notification toggle. */
    val interruptedRunNotifications: StateFlow<Boolean> = preferencesManager.interruptedRunNotifications
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_INTERRUPTED_RUN_NOTIFICATIONS
        )

    // Inference thread count
    val threadCount: StateFlow<Int> = preferencesManager.threadCount
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_THREAD_COUNT
        )

    // Inference provider (auto/nnapi/cpu)
    val inferenceProvider: StateFlow<String> = preferencesManager.inferenceProvider
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_INFERENCE_PROVIDER
        )

    // Auto-detected thread count (fixed at init time)
    val autoDetectedThreadCount: Int = PreferencesManager.DEFAULT_THREAD_COUNT

    // Default prompt for transcription
    val defaultPrompt: StateFlow<String> = preferencesManager.defaultPrompt
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_PROMPT_VALUE
        )

    // Transcription language preference. Normalized at this boundary (TASK-457):
    // the legacy "system" sentinel and a blank value resolve identically to
    // "auto", so the dropdown's checkmark lands on Auto instead of matching
    // no row (the policy maps them equivalently on the decode side).
    val currentTranscriptionLanguage: StateFlow<String> = preferencesManager.transcriptionLanguage
        .map { pref ->
            if (pref.isBlank() || pref == TranscriptionLanguagePolicy.PREF_SYSTEM) {
                TranscriptionLanguagePolicy.PREF_AUTO
            } else pref
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = TranscriptionLanguagePolicy.PREF_AUTO
        )

    // TASK-276: punctuation pass mode + user prompt override.
    // TASK-507 review: AUTO is NOT offered. No shippable model sets
    // punctuatesOutput=false (the GigaAM flip made every descriptor true),
    // so shouldRun is always false in AUTO and the option was a silent
    // no-op in the shipped default configuration. The policy still parses
    // legacy/hand-set "auto" values as Mode.AUTO, which today behaves like
    // off; NOTE it reactivates silently if a non-punctuating model ever
    // ships. At that point normalize the stored value at read time, and
    // return the option the same day.
    val punctuationModeOptions: List<String> =
        // TASK-666: derived from the preference vocabulary so a future mode
        // ships selectable the day MODE_PREFS gains it (AUTO stays hidden:
        // see the legacy note above).
        PunctuationPolicy.MODE_PREFS.filter { it != PunctuationPolicy.PREF_AUTO }
    val currentPunctuationMode: StateFlow<String> = preferencesManager.punctuationMode
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_PUNCTUATION_MODE
        )
    // TASK-485: the "" initialValue blanked the editable card for 1-2 frames
    // on first subscription. The AppModule initialize() warms the DataStore
    // cache before any UI exists, so a runBlocking first() reads the cached
    // value with no disk IO - the same one-shot idiom MainActivity uses.
    val currentPunctuationPrompt: StateFlow<String> = preferencesManager.punctuationPrompt
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = warmedPrefs.punctuationPrompt
        )

    /** TASK-483: the summary-pass prompt override; blank = the built-in. */
    val currentSummaryPrompt: StateFlow<String> = preferencesManager.summaryPrompt
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = warmedPrefs.summaryPrompt
        )

    /** TASK-993: the summary-pass preset key (SummaryPreset). */
    val currentSummaryPreset: StateFlow<String> = preferencesManager.summaryPreset
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = warmedPrefs.summaryPreset
        )

    /** TASK-858: whistle keyword-biasing terms; blank = off. */
    val currentKeywordBiasing: StateFlow<String> = preferencesManager.keywordBiasing
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = warmedPrefs.keywordBiasing
        )

    // TASK-491: welcome-tour state; NOT version-keyed (an update never
    // replays the tour; only a fresh install or the Settings replay row).
    val onboardingCompleted: StateFlow<Boolean> = preferencesManager.onboardingCompleted
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = true // fail-closed: never flash the tour on a warm start
        )

    /**
     * TASK-929: the What's-New startup probe reads the DataStore-backed
     * flows directly, because the StateFlow INITIALS answer a cold start
     * before the first emission lands and would flip it to the wrong arm
     * (the tour's fail-closed true; this pref's never-shown 0).
     */
    suspend fun readWhatsNewLastShownVersion(): Int =
        preferencesManager.whatsNewLastShownVersion.first()

    suspend fun readOnboardingCompleted(): Boolean =
        preferencesManager.onboardingCompleted.first()

    fun saveWhatsNewLastShownVersion(versionCode: Int) {
        viewModelScope.launch {
            preferencesManager.saveWhatsNewLastShownVersion(versionCode)
        }
    }

    /**
     * TASK-491's tour-completion moment, now also the TASK-685 (GH #112)
     * first-run favorite seed. The interface language becomes the initial
     * Models-filter favorite when the filter offers it, and only when that
     * preference is still untouched (null): a replayed tour (Settings row)
     * and a user-cleared suggestion ("") are both non-null and stay
     * untouched. The seed writes BEFORE the completion flag: a crash between
     * the two re-arms the tour, and the re-completion's guard sees the
     * already-seeded value and skips, so the write is one-shot per install.
     * The decode-language preference is never written here (TASK-457
     * no-pin: the untouched path keeps model-side detection).
     */
    fun setOnboardingCompleted(
        interfaceLanguage: String? = LocaleManager.effectiveLocale().language,
    ) {
        viewModelScope.launch {
            // Review R2: the FIRST completion always writes the seed OUTCOME
            // (the covered language, or "" when the filter offers none), so
            // null means strictly "tour never completed". The replay hole
            // closes (a replayed tour after a locale switch cannot silently
            // filter) and the guard becomes immune to default-value drift.
            // Maintainer direction (2026-10-08): this PHONE-LANGUAGE seed
            // stays (certain information); only the first-note DETECTION
            // seed was removed from the orchestrator.
            if (preferencesManager.modelFilterLanguage.first() == null) {
                preferencesManager.saveModelFilterLanguage(
                    Language.onboardingFavoriteSeed(interfaceLanguage) ?: "")
            }
            preferencesManager.saveOnboardingCompleted(true)
        }
    }

    fun replayOnboardingTour() {
        viewModelScope.launch { preferencesManager.saveOnboardingCompleted(false) }
    }

    // TASK-121.4: smart-summary pass toggle.
    val summarizeEnabled: StateFlow<Boolean> = preferencesManager.summarizeEnabled
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_SUMMARIZE_ENABLED
        )

    // GH #43: two-pass refinement. The toggle's own flag is a plain
    // preference; the availability (the installed-streaming disk probe)
    // rides the gate snapshot below (TASK-1271).
    private val _refinementEnabled = MutableStateFlow(false)
    val refinementEnabled: StateFlow<Boolean> = _refinementEnabled.asStateFlow()

    // TASK-740.1: the installed backends for the refine-model picker (the
    // repository owns the derivation; the dropdown adds the inherit option).
    private val _installedBackends = MutableStateFlow<List<InstalledBackend>>(emptyList())
    val installedBackends: StateFlow<List<InstalledBackend>> = _installedBackends.asStateFlow()

    private val _refinementModelBackendId = MutableStateFlow("")
    val refinementModelBackendId: StateFlow<String> = _refinementModelBackendId.asStateFlow()

    /** TASK-1271: the refinement gate (GH #43 two-pass) as ONE atomic
     *  snapshot: the gate's combine collector derives the fast arm
     *  ([RefinementGateState.fastBackendId], TASK-932), the refine target
     *  ([RefinementGateState.refinementTargetBackendId], TASK-937: pin if
     *  usable, else the selected backend) and the availability from the
     *  same inputs, and publishes them in a single assignment. The
     *  pre-1271 shape was three sibling StateFlows written sequentially on
     *  a Dispatchers.Default block, so a reader keyed on the fast arm
     *  could pass INSIDE an emission, before the availability write
     *  landed (CI run 51657234311: the assert after the await read the
     *  pre-emission locked state while the arm had already resolved). */
    private val _refinementGate = MutableStateFlow(RefinementGateState())
    val refinementGate: StateFlow<RefinementGateState> = _refinementGate.asStateFlow()

    /** TASK-1271: the gate's published triple. Defaults are the locked
     *  gate (no arm, no target, unavailable), the state a test predicate
     *  must distinguish from a settled gate by naming a derived field
     *  (the resolved arm on unlock, the resolved target on lock). */
    data class RefinementGateState(
        /** TASK-932: the FAST arm's resolved backend id (the streaming
         *  entry when installed, else the smallest installed catalog
         *  entry); null when no candidate resolves. */
        val fastBackendId: String? = null,
        /** TASK-937: the refine target the gate resolved (pin if usable,
         *  else the selected backend) from the SAME snapshot as
         *  [fastBackendId], so the card's two-pass description names
         *  exactly what will run. */
        val refinementTargetBackendId: String? = null,
        /** TASK-937: available implies a resolved fast arm in the SAME
         *  snapshot; the card description pairs the two arms from it. */
        val available: Boolean = false,
    )

    fun saveRefinementModelBackendId(backendId: String) {
        viewModelScope.launch {
            try {
                preferencesManager.saveRefinementModelBackendId(backendId)
                _refinementModelBackendId.value = backendId
            } catch (e: Exception) {
                Log.e(TAG, "Failed to save refinement model pin", e)
            }
        }
    }

    // TASK-588.1: the TRANSCRIPTION section's advanced-block reveal. Seeded
    // from the warmed prefs (a plain false would flash the block collapsed
    // for one frame for expanded users (the TASK-485 class)), and the setter
    // sets the state synchronously before the DataStore write so the expand
    // never waits on disk.
    private val _transcriptionAdvancedExpanded =
        MutableStateFlow(warmedPrefs.transcriptionAdvancedExpanded)
    val transcriptionAdvancedExpanded: StateFlow<Boolean> = _transcriptionAdvancedExpanded.asStateFlow()
    fun setTranscriptionAdvancedExpanded(expanded: Boolean) {
        _transcriptionAdvancedExpanded.value = expanded
        viewModelScope.launch { preferencesManager.saveSettingsTranscriptionAdvancedExpanded(expanded) }
    }

    // GH #83: speaker labeling after transcription.
    private val _speakerLabelsEnabled = MutableStateFlow(false)
    val speakerLabelsEnabled: StateFlow<Boolean> = _speakerLabelsEnabled.asStateFlow()

    // TASK-1095: the diarization sensitivity step (BALANCED = the shipped
    // params; an unknown stored value resolves to it).
    private val _speakerSensitivity =
        MutableStateFlow(SpeakerSensitivity.fromName(PreferencesManager.DEFAULT_SPEAKER_SENSITIVITY))
    val speakerSensitivity: StateFlow<SpeakerSensitivity> = _speakerSensitivity.asStateFlow()

    // TASK-670 (GH #83): named speaker identities. The whole feature is
    // behind the default-off speakerIdEnabled privacy gate; while it is off
    // the card and this state have no surface.
    private val _speakerIdEnabled = MutableStateFlow(PreferencesManager.DEFAULT_SPEAKER_ID_ENABLED)
    val speakerIdEnabled: StateFlow<Boolean> = _speakerIdEnabled.asStateFlow()

    private val _speakerIdentities = MutableStateFlow<List<SpeakerIdentity>>(emptyList())
    val speakerIdentities: StateFlow<List<SpeakerIdentity>> = _speakerIdentities.asStateFlow()

    private val _speakerEnrollPending = MutableStateFlow<PendingSpeakerEnrollment?>(null)
    val speakerEnrollPending: StateFlow<PendingSpeakerEnrollment?> = _speakerEnrollPending.asStateFlow()

    private val _speakerEnrollError = MutableStateFlow<SpeakerEnrollError?>(null)
    val speakerEnrollError: StateFlow<SpeakerEnrollError?> = _speakerEnrollError.asStateFlow()

    private val _speakerEnrollBusy = MutableStateFlow(false)
    val speakerEnrollBusy: StateFlow<Boolean> = _speakerEnrollBusy.asStateFlow()

    // TASK-336: background-kill detection (cold-start sweep marker rows) for the
    // battery-exemption card. Only re-offered after a NEW interruption.
    private val _backgroundKills = MutableStateFlow(0)
    val backgroundKills: StateFlow<Int> = _backgroundKills.asStateFlow()

    /**
     * TASK-493: the kill-vulnerable device class (low-RAM), for the
     * PROACTIVE battery-exemption offer. Read once; the device class is
     * fixed for the install's lifetime.
     */
    val proactiveBatteryExemption: Boolean by lazy {
        com.antivocale.app.util.proactiveBatteryExemptionOffer(
            com.antivocale.app.audio.MemoryReadings.isLowRamDevice(getApplication()),
            com.antivocale.app.audio.MemoryReadings.totalRamBytes(getApplication()),
        )
    }

    fun refreshBackgroundKills() {
        viewModelScope.launch {
            // Look back 30 days: enough history to matter, bounded so the card
            // does not haunt users forever after one old incident.
            val since = System.currentTimeMillis() - 30L * 24 * 3600 * 1000
            _backgroundKills.value = runCatching {
                logDao.countInterruptedSince(since)
            }.getOrDefault(0)
        }
    }

    // Swipe action mode preference
    val swipeActionMode: StateFlow<String> = preferencesManager.swipeActionMode
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_SWIPE_ACTION_MODE
        )

    val groupLogsByConversation: StateFlow<Boolean> = preferencesManager.groupLogsByConversation
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_GROUP_LOGS_BY_CONVERSATION
        )

    fun saveGroupLogsByConversation(enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.saveGroupLogsByConversation(enabled)
        }
    }

    val advancedSharingEnabled: StateFlow<Boolean> = preferencesManager.advancedSharingEnabled
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_ADVANCED_SHARING_ENABLED
        )

    fun saveAdvancedSharingEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.saveAdvancedSharingEnabled(enabled)
            // TASK-738 review: the suspend form stays so the alias state has
            // landed before the shortcut refresh below re-derives the set.
            shareTargetManager.setAdvancedSharingEnabledNow(enabled)
            // Shortcuts launch the alias components this toggle just enabled or
            // disabled; their eligibility shares the same predicate, so they
            // re-derive here too (TASK-393).
            shareShortcutManager.refresh()
        }
    }

    val showRetranscribeButton: StateFlow<Boolean> = preferencesManager.showRetranscribeButton
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_SHOW_RETRANSCRIBE_BUTTON
        )

    fun saveShowRetranscribeButton(enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.saveShowRetranscribeButton(enabled)
        }
    }

    /** TASK-800: the advanced Share… button toggle; default off. */
    val advancedShareFormats: StateFlow<Boolean> = preferencesManager.advancedShareFormats
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_ADVANCED_SHARE_FORMATS
        )

    fun saveAdvancedShareFormats(enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.saveAdvancedShareFormats(enabled)
        }
    }

    /** TASK-939: the word-tap seek read-along gate; default off. */
    val wordTapSeek: StateFlow<Boolean> = preferencesManager.wordTapSeek
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_WORD_TAP_SEEK
        )

    fun saveWordTapSeek(enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.saveWordTapSeek(enabled)
        }
    }

    val memoryProtection: StateFlow<Boolean> = preferencesManager.memoryProtection
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_MEMORY_PROTECTION
        )

    fun saveMemoryProtection(enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.saveMemoryProtection(enabled)
        }
    }

    /** TASK-274: consent gate for the exported automation receivers (Tasker surface). */
    val externalAutomationEnabled: StateFlow<Boolean> = preferencesManager.externalAutomationEnabled
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_EXTERNAL_AUTOMATION_ENABLED
        )

    /** TASK-785: the Open Transcribe provider gate. */
    val openTranscribeEnabled: StateFlow<Boolean> = preferencesManager.openTranscribeEnabled
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_OPEN_TRANSCRIBE_ENABLED
        )

    /** TASK-735: the voice-note identity listener's app-level gate. */
    val voiceNoteIdentityEnabled: StateFlow<Boolean> = preferencesManager.voiceNoteIdentityEnabled
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_VOICE_NOTE_IDENTITY_ENABLED
        )

    /**
     * The per-source StateFlow map every voice-note preference rides
     * (TASK-1187 /simplify: the family reached four members; one builder
     * keeps the sharing policy in one place). Lazy under
     * WhileSubscribed(5000) like every Settings flow.
     */
    private fun <T> perSourceStateFlow(
        initial: T,
        flow: PreferencesManager.(source: com.antivocale.app.data.VoiceNoteSource) -> kotlinx.coroutines.flow.Flow<T>,
    ): Map<com.antivocale.app.data.VoiceNoteSource, StateFlow<T>> =
        com.antivocale.app.data.VoiceNoteSource.entries.associateWith { source ->
            preferencesManager.flow(source)
                .stateIn(
                    scope = viewModelScope,
                    started = SharingStarted.WhileSubscribed(5000),
                    initialValue = initial,
                )
        }

    /** TASK-271: the voice-note detection gate, one per source (WhatsApp Business support). */
    private val voiceNoteDetectionEnabledBySource =
        perSourceStateFlow(PreferencesManager.DEFAULT_VOICE_NOTE_DETECTION_ENABLED) {
            voiceNoteDetectionEnabled(it)
        }

    fun voiceNoteDetectionEnabled(source: com.antivocale.app.data.VoiceNoteSource): StateFlow<Boolean> =
        voiceNoteDetectionEnabledBySource.getValue(source)

    /**
     * TASK-1187: the received-only gate, per WhatsApp client (default off
     * like the impl; the watched-folder arm of the accessor is a constant
     * false, so this map serves every source uniformly).
     */
    private val voiceNoteIncomingOnlyBySource =
        perSourceStateFlow(PreferencesManager.DEFAULT_VOICE_NOTE_INCOMING_ONLY) {
            voiceNoteIncomingOnly(it)
        }

    fun voiceNoteIncomingOnly(source: com.antivocale.app.data.VoiceNoteSource): StateFlow<Boolean> =
        voiceNoteIncomingOnlyBySource.getValue(source)

    /** TASK-1187: the per-client skip counter (the Settings-page trace). */
    private val voiceNoteIncomingSkipCountBySource = perSourceStateFlow(0) {
        voiceNoteIncomingSkipCount(it)
    }

    fun voiceNoteIncomingSkipCount(source: com.antivocale.app.data.VoiceNoteSource): StateFlow<Int> =
        voiceNoteIncomingSkipCountBySource.getValue(source)

    /** TASK-1187: see [voiceNoteIncomingOnly]. */
    fun saveVoiceNoteIncomingOnly(source: com.antivocale.app.data.VoiceNoteSource, enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.saveVoiceNoteIncomingOnly(source, enabled)
        }
    }

    /**
     * TASK-271: the persisted SAF tree grant on the source's voice-notes
     * folder (the one read route; the coordinator gates detection on it).
     */
    private val voiceNoteTreeUriBySource = perSourceStateFlow<String?>(null) { voiceNoteTreeUri(it) }

    fun voiceNoteTreeUri(source: com.antivocale.app.data.VoiceNoteSource): StateFlow<String?> =
        voiceNoteTreeUriBySource.getValue(source)

    /** TASK-271: a null clears the grant; the source's coordinator disarms on it. */
    fun saveVoiceNoteTreeUri(source: com.antivocale.app.data.VoiceNoteSource, uri: String?) {
        viewModelScope.launch {
            preferencesManager.saveVoiceNoteTreeUri(source, uri)
        }
    }

    /**
     * TASK-826: the acceptance sequence (take, validate, release-old,
     * save) lives in [com.antivocale.app.data.VoiceNoteTreeGrant] so the
     * Settings callback and the debug SPI grant activity run the same
     * policy; the caller maps outcomes to UI.
     */
    suspend fun acceptVoiceNoteGrant(
        source: com.antivocale.app.data.VoiceNoteSource,
        uri: android.net.Uri,
    ): com.antivocale.app.data.VoiceNoteTreeGrant.GrantOutcome =
        voiceNoteTreeGrant.acceptGrant(uri, source)

    /**
     * The persisted tree URI read once from the store. Callers that must
     * see the STORED value (today: the Remove path's slot release) read
     * this, never the StateFlow's
     * .value: .value can still be its initialValue before DataStore's
     * first emission lands, and acting on that would strand the old
     * grant slot (review F9, 2026-10-13).
     */
    suspend fun currentVoiceNoteTreeUri(source: com.antivocale.app.data.VoiceNoteSource): String? =
        preferencesManager.voiceNoteTreeUri(source).firstOrNull()

    fun saveExternalAutomationEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.saveExternalAutomationEnabled(enabled)
        }
    }

    /**
     * TASK-785: a plain preference write; the BridgeApplication collector
     * on the flow flips the provider component, so every writer of the
     * gate is covered without paired-write discipline.
     */
    fun saveOpenTranscribeEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.saveOpenTranscribeEnabled(enabled)
        }
    }

    /** TASK-735: see [voiceNoteIdentityEnabled]. */
    fun saveVoiceNoteIdentityEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.saveVoiceNoteIdentityEnabled(enabled)
        }
    }

    /** TASK-271: see [voiceNoteDetectionEnabled]. */
    fun saveVoiceNoteDetectionEnabled(source: com.antivocale.app.data.VoiceNoteSource, enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.saveVoiceNoteDetectionEnabled(source, enabled)
        }
    }

    /** TASK-271: a grant may have happened outside the preference flow (the
     *  runtime dialog, a return from the app-settings screen); the coordinator
     *  re-evaluates its conjunction against the CURRENT preference value,
     *  which re-arms detection when the value itself did not change. */
    fun refreshVoiceNoteDetectionGate() {
        // Every source: the runtime permission is shared, and each
        // coordinator re-probes its own tree grant on the poke.
        voiceNoteDetectionCoordinators.pokePermissionState()
    }

    /**
     * TASK-827: the coordinator-owned gate state (one derivation; the
     * Settings grant card renders this instead of re-deriving the
     * conjunction).
     */
    fun voiceNoteGateState(source: com.antivocale.app.data.VoiceNoteSource): StateFlow<com.antivocale.app.data.VoiceNoteGateState> =
        voiceNoteDetectionCoordinators.forSource(source).gateState

    // ---- TASK-681: LAN offload (OmniVoice) ----

    /** The consent gate; while off, the backend has no surface anywhere. */
    val remoteOmnivoiceEnabled: StateFlow<Boolean> = preferencesManager.remoteOmnivoiceEnabled
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_REMOTE_OMNIVOICE_ENABLED
        )

    /** Editable fields, seeded from the stored config; saved by [saveRemoteOmnivoiceConfig]. */
    val remoteEndpointInput = MutableStateFlow("")
    val remoteApiKeyInput = MutableStateFlow("")
    val remoteModelInput = MutableStateFlow("")

    init {
        viewModelScope.launch {
            remoteEndpointInput.value = preferencesManager.remoteOmnivoiceEndpoint.first()
            remoteApiKeyInput.value = preferencesManager.remoteOmnivoiceApiKey.first()
            remoteModelInput.value = preferencesManager.remoteOmnivoiceModel.first()
        }
    }

    fun saveRemoteOmnivoiceConfig() {
        viewModelScope.launch {
            preferencesManager.saveRemoteOmnivoiceConfig(
                remoteEndpointInput.value,
                remoteApiKeyInput.value,
                remoteModelInput.value)
        }
    }

    /**
     * The gate write; the disable-resets-selection invariant lives in the
     * preference layer (one transaction, every writer covered).
     */
    fun saveRemoteOmnivoiceEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.saveRemoteOmnivoiceEnabled(enabled)
        }
    }

    /** The Test-connection probe's outcome; null = idle, the card renders it localized. */
    val remoteConnectionTest = MutableStateFlow<com.antivocale.app.transcription.RemoteOmnivoiceBackend.ConnectionTestResult?>(null)
    val remoteConnectionTesting = MutableStateFlow(false)

    /** Tests the TYPED values (works before saving); Dispatchers.IO lives inside the backend. */
    fun testRemoteConnection() {
        viewModelScope.launch {
            remoteConnectionTesting.value = true
            remoteConnectionTest.value = remoteOmnivoiceBackend.testConnection(
                remoteEndpointInput.value,
                remoteApiKeyInput.value,
                remoteModelInput.value)
            remoteConnectionTesting.value = false
        }
    }

    // ---- TASK-679: resident-models memory panel ----

    /** The panel's state; null until the first [refreshMemoryDiagnostics] lands. */
    private val _memoryDiagnostics = MutableStateFlow<com.antivocale.app.transcription.MemoryDiagnosticsState?>(null)
    val memoryDiagnostics: StateFlow<com.antivocale.app.transcription.MemoryDiagnosticsState?> = _memoryDiagnostics.asStateFlow()

    /**
     * Emits when residency could have changed (backend swap, LLM load or
     * idle unload). The panel collects this while it is composed, so it
     * refreshes exactly for as long as the user can see it.
     */
    val memoryDiagnosticsTriggers: kotlinx.coroutines.flow.Flow<Unit> = combine(
        backendManager.activeBackendId,
        llmManager.isReadyFlow,
    ) { activeBackendId, llmReady -> activeBackendId to llmReady }
        .distinctUntilChanged()
        .map { }

    /** One read of the panel state: residents, RAM, heap, last breadcrumb. */
    /** Simplify F7: only one refresh in flight; two rapid triggers cannot
     *  complete out of order and let a stale snapshot overwrite the newer. */
    private var memoryDiagnosticsJob: kotlinx.coroutines.Job? = null

    fun refreshMemoryDiagnostics() {
        // Simplify F2: panelState reads the breadcrumb prefs file and makes
        // two binder calls; off the main thread (the in-file precedent at
        // the model listing already launches on Default).
        memoryDiagnosticsJob?.cancel()
        memoryDiagnosticsJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            _memoryDiagnostics.value = oomBreadcrumbRecorder.panelState(getApplication())
        }
    }

    val compactResultActions: StateFlow<Boolean> = preferencesManager.compactResultActions
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_COMPACT_RESULT_ACTIONS
        )
    /** TASK-546: the detected-language chip toggle (Settings flag). The
     *  underlying preference keeps its value even while the toggle is
     *  disabled for models that cannot detect the language (TASK-611). */
    val languageChipEnabled: StateFlow<Boolean> = preferencesManager.languageChipEnabled
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_LANGUAGE_CHIP_ENABLED
        )
    /**
     * TASK-611: only Whisper and SenseVoice backends fill detectedLanguage
     * (sherpa's transducer/canary paths never set it), so the chip toggle is
     * ENABLED for those and kept visible-but-off with its description
     * naming the supported models otherwise. Two inputs, collected: the
     * backend selection and the external records (an external install
     * writes no backend value).
     */
    val languageChipAvailable: StateFlow<Boolean> = combine(
        preferencesManager.transcriptionBackend,
        externalRecordsProvider.records,
    ) { backendId, records ->
        when {
            backendId == BuiltInBackendIds.WHISPER -> true
            backendId.startsWith(ExternalModelRecord.BACKEND_ID_PREFIX) -> records
                .firstOrNull { it.backendId == backendId }
                ?.let { it.family == ModelFamily.WHISPER || it.family == ModelFamily.SENSE_VOICE } ?: false
            else -> false
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    fun saveLanguageChip(enabled: Boolean) {
        viewModelScope.launch { preferencesManager.saveLanguageChipEnabled(enabled) }
    }

    fun saveCompactResultActions(enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.saveCompactResultActions(enabled)
        }
    }

    /** TASK-616: the technical processing-context line on transcript entries. */
    val showTechnicalDetails: StateFlow<Boolean> = preferencesManager.showTechnicalDetails
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = PreferencesManager.DEFAULT_SHOW_TECHNICAL_DETAILS,
        )

    fun saveShowTechnicalDetails(enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.saveShowTechnicalDetails(enabled)
        }
    }

    // Current language from Per-App Language API (not DataStore)
    private val _currentLanguage = MutableStateFlow(LocaleManager.getCurrentLocaleCode())
    val currentLanguage: StateFlow<String> = _currentLanguage.asStateFlow()

    // Current theme from preferences
    private val _currentTheme = MutableStateFlow(ThemeType.DEFAULT)
    val currentTheme: StateFlow<ThemeType> = _currentTheme.asStateFlow()

    // Current theme mode (System / Dark / Light) from preferences
    private val _currentThemeMode = MutableStateFlow(ThemeMode.SYSTEM)
    val currentThemeMode: StateFlow<ThemeMode> = _currentThemeMode.asStateFlow()

    // TASK-576: app text-size step from preferences
    private val _currentTextScale = MutableStateFlow(TextScale.SYSTEM)
    val currentTextScale: StateFlow<TextScale> = _currentTextScale.asStateFlow()

    // TASK-1200: what a tap on the result notification opens (ReadingMode;
    // NOTIFICATION is the default since 2026-12-17, so the first-frame seed
    // resolves the preference default rather than the pre-1200 sheet).
    private val _currentReadingMode = MutableStateFlow(
        ReadingMode.fromName(PreferencesManager.DEFAULT_READING_MODE))
    val currentReadingMode: StateFlow<ReadingMode> = _currentReadingMode.asStateFlow()

    // Launcher icon variants (TASK-392): source of truth is the PackageManager
    // component state (binder calls), read on Dispatchers.Default like
    // BridgeApplication's share-target sync.
    private val _currentLauncherIcon = MutableStateFlow(LauncherIconVariant.DEFAULT)
    val currentLauncherIcon: StateFlow<LauncherIconVariant> = _currentLauncherIcon.asStateFlow()

    // HuggingFace token state
    val tokenState = huggingFaceTokenManager.tokenState

    // OAuth configuration status
    val isOAuthConfigured: Boolean
        get() = HuggingFaceOAuthConfig.isConfigured()

    private val _uiState = MutableStateFlow(SettingsUiState())
    val uiState = _uiState.asStateFlow()

    private val _tokenInput = MutableStateFlow("")
    val tokenInput = _tokenInput.asStateFlow()

    // OAuth flow state
    private val _oauthState = MutableStateFlow<OAuthState>(OAuthState.Idle)
    val oauthState: StateFlow<OAuthState> = _oauthState.asStateFlow()

    init {
        // Load theme from preferences
        viewModelScope.launch {
            preferencesManager.themePreference.collect { themeName ->
                _currentTheme.value = try {
                    ThemeType.valueOf(themeName)
                } catch (e: IllegalArgumentException) {
                    ThemeType.DEFAULT
                }
            }
        }
        // GH #43: refinement toggle + availability
        viewModelScope.launch {
            preferencesManager.refinementEnabled.collect { _refinementEnabled.value = it }
        }
        // TASK-588.1: the advanced-block reveal state.
        viewModelScope.launch {
            preferencesManager.settingsTranscriptionAdvancedExpanded.collect {
                _transcriptionAdvancedExpanded.value = it
            }
        }
        // TASK-740.1: the refine-model pin + the installed set.
        viewModelScope.launch {
            preferencesManager.refinementModelBackendId.collect { _refinementModelBackendId.value = it }
        }
        viewModelScope.launch {
            activeModelRepository.installedBackendsFlow.collect { _installedBackends.value = it }
        }
        // GH #83: speaker labeling toggle
        viewModelScope.launch {
            preferencesManager.speakerLabelsEnabled.collect { _speakerLabelsEnabled.value = it }
        }
        // TASK-1095: the diarization sensitivity step.
        viewModelScope.launch {
            preferencesManager.speakerSensitivity.collect {
                _speakerSensitivity.value = SpeakerSensitivity.fromName(it)
            }
        }
        // TASK-670: the named-labels privacy gate + the enrolled list.
        // Review R5: the store is read ONLY when the gate turns true (the
        // invariant "flag off means nothing touches the voiceprint data"
        // must hold in code, not just in the card's visibility).
        viewModelScope.launch {
            preferencesManager.speakerIdEnabled.collect {
                _speakerIdEnabled.value = it
                if (it) refreshSpeakerIdentities()
            }
        }
        // TASK-932 (GH #176): availability has THREE inputs, and all are
        // collected: the backend selection, the refine-model pin, and the
        // installed set (any install or uninstall re-probes; the TASK-603
        // F6 lesson: collecting the backend alone never re-probes on
        // install). The disk probe rides each (rare) emission, through the
        // shared owner of the probe. The accurate side resolves EXACTLY as
        // the runtime does (review F2: the pin when set, the selected
        // backend otherwise) and is passed as the probe's exclusion, so a
        // non-null fast arm is by construction a second model besides the
        // refinement target and no further comparison is needed.
        viewModelScope.launch(Dispatchers.Default) {
            kotlinx.coroutines.flow.combine(
                preferencesManager.transcriptionBackend,
                preferencesManager.refinementModelBackendId,
                activeModelRepository.installedBackendsFlow,
            ) { selected, pin, installed -> Triple(selected, pin, installed) }
                .collect { (selected, pin, installed) ->
                    val accurate = pin.takeIf { it.isNotBlank() } ?: selected
                    val fastId =
                        com.antivocale.app.transcription.SherpaModelManager
                            .installedFastEntryId(getApplication<Application>(), accurate, preferencesManager)
                    // A non-blank pin must itself be a usable refinement
                    // target: a STALE pin (recorded, model since deleted)
                    // would otherwise leave the gate open while every run
                    // degrades to SKIP_REFINE_LOAD_FAILED. Built-in pins
                    // resolve through the manager's dir probe (the same
                    // probe class the fast arm uses, so heal and delete
                    // keep the lock truthful); any other id (LLM,
                    // external) resolves through this combine's installed
                    // set, which already re-probes on install/uninstall.
                    val pinUsable = pin.isBlank() ||
                        installed.any { it.backendId == pin } ||
                        runCatching {
                            com.antivocale.app.transcription.SherpaModelManager
                                .of(pin)
                                .resolveActiveModelPath(getApplication<Application>()) != null
                        }.getOrDefault(false)
                    // TASK-937 review: the remote-offload accurate side never
                    // two-passes (the policy returns null for it), so the
                    // gate locks there instead of advertising a dead toggle.
                    val accurateIsRemoteOffload =
                        accurate == com.antivocale.app.transcription.RemoteOmnivoiceBackend.BACKEND_ID
                    // TASK-1271: ONE snapshot assignment per emission (the
                    // race the pre-1271 sequential sibling writes opened is
                    // documented on [refinementGate]).
                    _refinementGate.value = RefinementGateState(
                        fastBackendId = fastId,
                        refinementTargetBackendId = accurate,
                        available = pinUsable && fastId != null && !accurateIsRemoteOffload,
                    )
                }
        }
        // Load text size from preferences (TASK-576)
        viewModelScope.launch {
            preferencesManager.textScalePreference.collect { scaleName ->
                _currentTextScale.value = TextScale.fromName(scaleName)
            }
        }
        // TASK-1200: the reading-mode routing (sheet vs main app).
        viewModelScope.launch {
            preferencesManager.readingMode.collect { modeName ->
                _currentReadingMode.value = ReadingMode.fromName(modeName)
            }
        }
        // Load theme mode from preferences
        viewModelScope.launch {
            preferencesManager.themeMode.collect { modeName ->
                _currentThemeMode.value = try {
                    ThemeMode.valueOf(modeName)
                } catch (e: IllegalArgumentException) {
                    ThemeMode.SYSTEM
                }
            }
        }
        // Read the active launcher icon alias from PackageManager component
        // state: a binder call, so it runs on Dispatchers.Default
        // (BridgeApplication's share-target-sync precedent).
        viewModelScope.launch(Dispatchers.Default) {
            _currentLauncherIcon.value = launcherIconManager.current()
        }
    }

    /**
     * OAuth flow state.
     */
    sealed class OAuthState {
        data object Idle : OAuthState()
        data object InProgress : OAuthState()
        data class Success(val username: String) : OAuthState()
        data class Error(val message: String) : OAuthState()
    }

    data class SettingsUiState(
        val isSaving: Boolean = false,
        val saveSuccess: Boolean? = null,
        val errorMessage: String? = null,
        val isValidatingToken: Boolean = false,
        // Model selection state
        val currentModelPath: String? = null,
        val currentModelName: String? = null,
        val availableModels: List<DiscoveredModel> = emptyList(),
        // Backend preference
        val transcriptionBackend: String = PreferencesManager.DEFAULT_TRANSCRIPTION_BACKEND
    )

    /**
     * Saves the keep-alive timeout.
     * Also applies it to the current LlmManager if a model is loaded.
     */
    fun saveKeepAliveTimeout(minutes: Int) {
        viewModelScope.launch {
            _uiState.update { it.copy(isSaving = true, saveSuccess = null, errorMessage = null) }

            try {
                // Save to preferences
                preferencesManager.saveKeepAliveTimeout(minutes)

                // Apply to LlmManager if model is loaded
                if (llmManager.isReady()) {
                    llmManager.setKeepAliveTimeout(minutes)
                }

                _uiState.update { it.copy(isSaving = false, saveSuccess = true) }

                // Clear success message after delay
                kotlinx.coroutines.delay(2000)
                _uiState.update { it.copy(saveSuccess = null) }
            } catch (e: Exception) {
                _uiState.update { it.copy(
                    isSaving = false,
                    saveSuccess = false,
                    errorMessage = e.message ?: getApplication<Application>().getString(R.string.error_save_settings)
                )}
            }
        }
    }

    /** TASK-515: see [subtitleChoiceTimeout]. */
    fun saveSubtitleChoiceTimeout(minutes: Int) {
        viewModelScope.launch {
            preferencesManager.saveSubtitleChoiceTimeoutMinutes(minutes)
        }
    }

    /**
     * Saves the inference thread count.
     */
    fun saveThreadCount(threads: Int) {
        viewModelScope.launch {
            try {
                preferencesManager.saveThreadCount(threads)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to save thread count", e)
            }
        }
    }

    fun saveInferenceProvider(provider: String) {
        viewModelScope.launch {
            try {
                preferencesManager.saveInferenceProvider(provider)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to save inference provider", e)
            }
        }
    }

    /**
     * Saves the auto-copy enabled preference.
     */
    fun saveAutoCopyEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.saveAutoCopyEnabled(enabled)
        }
    }

    /**
     * Sets the output folder URI for transcript auto-save. Pass null to clear (disables).
     */
    fun saveOutputFolderUri(uri: String?) {
        viewModelScope.launch {
            preferencesManager.saveOutputFolderUri(uri)
        }
    }

    // ------------------------------------------------------------------
    // TASK-741 (GH #125): the scheduled folder watch. Every mutation pairs
    // the store write with the scheduler reconcile (the pairing the slice-3
    // review demanded); a missed pairing self-heals at the next app start.
    // ------------------------------------------------------------------

    val scheduledFolders: StateFlow<List<com.antivocale.app.data.WatchedFolder>> =
        scheduledFolderStore.foldersFlow.stateIn(
            viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList(),
        )

    /** The one launch prologue every folder-watch mutation shares. */
    private fun launchFolderWatch(block: suspend (android.app.Application) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) { block(getApplication()) }
    }

    fun addWatchedFolder(uri: Uri) = launchFolderWatch { app ->
        val name = com.antivocale.app.util.TreeUris.displayName(app, uri)
        // The targeted reconcile: enqueue the changed folder, not the full sync.
        com.antivocale.app.work.ScheduledFolderScheduler.enqueueFolder(
            app, scheduledFolderStore.add(
                com.antivocale.app.data.WatchedFolder(treeUri = uri.toString(), displayName = name),
            ).first { it.treeUri == uri.toString() },
        )
    }

    fun removeWatchedFolder(treeUri: String) = launchFolderWatch { app ->
        val remaining = scheduledFolderStore.remove(treeUri)
        com.antivocale.app.work.ScheduledFolderScheduler.cancel(app, treeUri)
        // Give the grant slot back (the platform caps persisted grants):
        // only when no OTHER record still watches the same tree.
        runCatching { android.net.Uri.parse(treeUri) }.getOrNull()?.let { uri ->
            if (remaining.none { it.treeUri == treeUri }) {
                com.antivocale.app.util.TreeUris.releasePersistableReadGrant(app, uri)
            }
        }
    }

    fun updateWatchedFolderPeriod(treeUri: String, periodHours: Int) = launchFolderWatch { app ->
        runCatching { scheduledFolderStore.updatePeriod(treeUri, periodHours) }
            .onFailure { Log.w(TAG, "Bad folder-watch period: $periodHours", it) }
            .getOrNull()
            ?.firstOrNull { it.treeUri == treeUri }
            ?.let { com.antivocale.app.work.ScheduledFolderScheduler.enqueueFolder(app, it) }
    }

    fun scanWatchedFolderNow(treeUri: String) = launchFolderWatch { app ->
        com.antivocale.app.work.ScheduledFolderScheduler.scanNow(app, treeUri)
    }


    /**
     * GH #92: saves the auto-save file format (a [SubtitleFormatter.Format] name).
     */
    fun saveTranscriptExportFormat(format: String) {
        viewModelScope.launch {
            preferencesManager.saveTranscriptExportFormat(format)
        }
    }

    /**
     * GH #211: saves the Markdown content choice (a MarkdownExport.Content name).
     */
    fun saveMarkdownExportContent(content: String) {
        viewModelScope.launch {
            preferencesManager.saveMarkdownExportContent(content)
        }
    }

    /**
     * Saves the source-audio-naming preference (GH #223 / TASK-1195).
     */
    fun saveAutoSaveSourceNames(enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.saveAutoSaveSourceNames(enabled)
        }
    }

    /**
     * Saves the VAD enabled preference.
     */
    fun saveVadEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.saveVadEnabled(enabled)
        }
    }

    /**
     * Saves the freeze-protection preference (GH #67 scoped).
     */
    fun saveFreezeProtectionEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.saveFreezeProtectionEnabled(enabled)
        }
    }

    /**
     * Saves the progressive transcription preference.
     */
    fun saveProgressiveTranscription(enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.saveProgressiveTranscription(enabled)
        }
    }

    /**
     * TASK-186: saves the early-preview preference.
     */
    fun saveEarlyPreviewEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.saveEarlyPreviewEnabled(enabled)
        }
    }

    /**
     * TASK-684: saves the interrupted-run notification preference.
     */
    fun saveInterruptedRunNotifications(enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.saveInterruptedRunNotifications(enabled)
        }
    }

    /**
     * Saves the transcription language preference.
     */
    fun saveTranscriptionLanguage(language: String) {
        viewModelScope.launch {
            preferencesManager.saveTranscriptionLanguage(language)
        }
    }

    fun savePunctuationMode(mode: String) {
        viewModelScope.launch {
            preferencesManager.savePunctuationMode(mode)
        }
    }

    fun saveSummaryPrompt(prompt: String) {
        viewModelScope.launch {
            preferencesManager.saveSummaryPrompt(prompt)
        }
    }

    fun saveSummaryPreset(preset: String) {
        viewModelScope.launch {
            preferencesManager.saveSummaryPreset(preset)
        }
    }

    fun savePunctuationPrompt(prompt: String) {
        viewModelScope.launch {
            preferencesManager.savePunctuationPrompt(prompt)
        }
    }

    /** GH #43: persists the two-pass toggle. */
    fun saveRefinementEnabled(enabled: Boolean) {
        viewModelScope.launch {
            try {
                preferencesManager.saveRefinementEnabled(enabled)
                _refinementEnabled.value = enabled
            } catch (e: Exception) {
                Log.e(TAG, "Failed to save refinement toggle", e)
            }
        }
    }

    /** GH #83: persists the speaker-labeling toggle. */
    fun saveSpeakerLabelsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            try {
                preferencesManager.saveSpeakerLabelsEnabled(enabled)
                _speakerLabelsEnabled.value = enabled
            } catch (e: Exception) {
                Log.e(TAG, "Failed to save speaker-labels toggle", e)
            }
        }
    }

    /** TASK-1095: persists the diarization sensitivity step. */
    fun saveSpeakerSensitivity(sensitivity: SpeakerSensitivity) {
        viewModelScope.launch {
            try {
                preferencesManager.saveSpeakerSensitivity(sensitivity.name)
                _speakerSensitivity.value = sensitivity
            } catch (e: Exception) {
                Log.e(TAG, "Failed to save speaker sensitivity", e)
            }
        }
    }

    /**
     * TASK-670 (GH #83): the file pick's entry. The pipeline (the R4
     * metadata pre-check, the decode, the bounds, the model download, the
     * embed) lives in [SpeakerEnroller] since the simplify F2 extraction;
     * this side keeps the busy/error/pending flows and forwards.
     */
    fun enrollSpeakerSample(uri: Uri) {
        _speakerEnrollError.value = null
        _speakerEnrollBusy.value = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                when (val outcome = speakerEnroller.enroll(uri)) {
                    is SpeakerEnroller.EnrollOutcome.Pending ->
                        _speakerEnrollPending.value = outcome.sample
                    is SpeakerEnroller.EnrollOutcome.Failed ->
                        _speakerEnrollError.value = outcome.error
                }
            } finally {
                _speakerEnrollBusy.value = false
            }
        }
    }

    /**
     * TASK-670 (GH #83): names and persists the parked sample (voiceprint +
     * WAV) through the [SpeakerEnroller] seam (simplify F2).
     */
    fun confirmSpeakerEnrollment(name: String) {
        val pending = _speakerEnrollPending.value ?: return
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val outcome = speakerEnroller.confirm(pending, trimmed)
            _speakerEnrollPending.value = null
            when (outcome) {
                is SpeakerEnroller.ConfirmOutcome.Saved -> refreshSpeakerIdentities()
                is SpeakerEnroller.ConfirmOutcome.Failed ->
                    _speakerEnrollError.value = outcome.error
            }
        }
    }

    /** TASK-670: discards the parked sample; nothing was stored yet. */
    fun cancelSpeakerEnrollment() {
        _speakerEnrollPending.value = null
    }

    /** TASK-670: per-person removal (the privacy decision's delete path). */
    fun deleteSpeakerIdentity(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            speakerIdentityStore.delete(id)
            refreshSpeakerIdentities()
        }
    }

    fun clearSpeakerEnrollError() {
        _speakerEnrollError.value = null
    }

    /** TASK-670: the enrollment clip for the row's replay button. */
    fun speakerSampleFile(id: String): File? = speakerIdentityStore.sampleFile(id)

    private fun refreshSpeakerIdentities() {
        viewModelScope.launch(Dispatchers.IO) {
            _speakerIdentities.value = speakerIdentityStore.list()
        }
    }

    fun saveSummarizeEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.saveSummarizeEnabled(enabled)
        }
    }

    // TASK-647: the AI-disclaimer signature on exit surfaces.
    val signatureEnabled: StateFlow<Boolean> = preferencesManager.signatureEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)
    val signatureText: StateFlow<String> = preferencesManager.signatureText
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "")
    val signaturePosition: StateFlow<String> = preferencesManager.signaturePosition
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "append")

    fun saveSignatureEnabled(enabled: Boolean) {
        viewModelScope.launch { preferencesManager.saveSignatureEnabled(enabled) }
    }

    fun saveKeywordBiasing(terms: String) {
        viewModelScope.launch { preferencesManager.saveKeywordBiasing(terms) }
    }

    /** TASK-994 knob: the biasing strength (1.5 default .. 5.0 max). */
    val currentBiasingScore: StateFlow<Float> = preferencesManager.biasingScore
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = warmedPrefs.biasingScore
    )

    fun saveBiasingScore(value: Float) {
        viewModelScope.launch { preferencesManager.saveBiasingScore(value) }
    }

    fun saveSignatureText(text: String) {
        viewModelScope.launch { preferencesManager.saveSignatureText(text) }
    }

    fun saveSignaturePosition(position: String) {
        viewModelScope.launch { preferencesManager.saveSignaturePosition(position) }
    }

    /**
     * Saves the swipe action mode preference.
     */
    fun saveSwipeActionMode(mode: String) {
        viewModelScope.launch {
            preferencesManager.saveSwipeActionMode(mode)
        }
    }

    /**
     * Saves the default prompt for transcription.
     * Enforces a maximum length of 500 characters.
     */
    fun saveDefaultPrompt(prompt: String) {
        viewModelScope.launch {
            Log.d(TAG, "Saving default prompt: '$prompt'")
            preferencesManager.saveDefaultPrompt(prompt)
            _uiState.update { it.copy(saveSuccess = true) }

            // Clear success message after delay
            kotlinx.coroutines.delay(2000)
            _uiState.update { it.copy(saveSuccess = null) }
        }
    }

    /**
     * Unloads the currently loaded model.
     * Works for both LLM backend and other backends via TranscriptionBackendManager.
     */
    fun unloadModel() {
        backendManager.unloadAll()
        Log.i(TAG, "Model unloaded manually")
    }

    /**
     * Saves the language preference using Per-App Language API.
     * Changes take effect immediately without app restart.
     */
    fun saveLanguagePreference(language: String) {
        _uiState.update { it.copy(isSaving = true, saveSuccess = null, errorMessage = null) }

        try {
            LocaleManager.setLocale(language)
            _currentLanguage.value = language
            _uiState.update { it.copy(isSaving = false, saveSuccess = true) }

            // Clear success message after delay
            viewModelScope.launch {
                kotlinx.coroutines.delay(2000)
                _uiState.update { it.copy(saveSuccess = null) }
            }
        } catch (e: Exception) {
            _uiState.update { it.copy(
                isSaving = false,
                saveSuccess = false,
                errorMessage = e.message ?: getApplication<Application>().getString(R.string.error_save_language)
            )}
        }
    }

    /**
     * Saves the theme preference.
     * Changes take effect immediately via StateFlow.
     */
    fun saveThemePreference(theme: ThemeType) {
        viewModelScope.launch {
            _uiState.update { it.copy(isSaving = true, saveSuccess = null, errorMessage = null) }

            try {
                preferencesManager.saveThemePreference(theme.name)
                _currentTheme.value = theme
                _uiState.update { it.copy(isSaving = false, saveSuccess = true) }

                // Clear success message after delay
                kotlinx.coroutines.delay(2000)
                _uiState.update { it.copy(saveSuccess = null) }
            } catch (e: Exception) {
                _uiState.update { it.copy(
                    isSaving = false,
                    saveSuccess = false,
                    errorMessage = e.message ?: getApplication<Application>().getString(R.string.error_save_theme)
                )}
            }
        }
    }

    /**
     * TASK-576: saves the text-size step. Same uiState round trip as the
     * sibling savers (a DataStore failure must surface, not silently snap
     * the dropdown back).
     */
    fun saveTextScale(scale: TextScale) {
        viewModelScope.launch {
            _uiState.update { it.copy(isSaving = true, saveSuccess = null, errorMessage = null) }
            try {
                preferencesManager.saveTextScale(scale.name)
                _currentTextScale.value = scale
                _uiState.update { it.copy(isSaving = false, saveSuccess = true) }
                kotlinx.coroutines.delay(2000)
                _uiState.update { it.copy(isSaving = false, saveSuccess = null) }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to save text scale", e)
                _uiState.update { it.copy(isSaving = false, errorMessage = e.message) }
            }
        }
    }

    /** TASK-1200: saves the reading mode; the saveTextScale round trip. */
    fun saveReadingMode(mode: ReadingMode) {
        viewModelScope.launch {
            _uiState.update { it.copy(isSaving = true, saveSuccess = null, errorMessage = null) }
            try {
                preferencesManager.saveReadingMode(mode.name)
                _currentReadingMode.value = mode
                _uiState.update { it.copy(isSaving = false, saveSuccess = true) }
                kotlinx.coroutines.delay(2000)
                _uiState.update { it.copy(isSaving = false, saveSuccess = null) }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to save reading mode", e)
                _uiState.update { it.copy(isSaving = false, errorMessage = e.message) }
            }
        }
    }

    /**
     * TASK-1210: the tour picker's Done. The same write as
     * [saveReadingMode] WITHOUT the Settings uiState theater: that uiState
     * belongs to SettingsTab rows (isSaving disables them, saveSuccess
     * flashes the keep-alive indicator), and a save no Settings row
     * initiated must not borrow it.
     */
    fun saveReadingModeFromTour(mode: ReadingMode) {
        viewModelScope.launch {
            try {
                preferencesManager.saveReadingMode(mode.name)
                _currentReadingMode.value = mode
            } catch (e: Exception) {
                Log.e(TAG, "Failed to save reading mode (tour)", e)
            }
        }
    }

    /**
     * Saves the theme mode (System / Dark / Light). Takes effect immediately via StateFlow.
     */
    fun saveThemeMode(mode: ThemeMode) {
        viewModelScope.launch {
            preferencesManager.saveThemeMode(mode.name)
            _currentThemeMode.value = mode
        }
    }

    /**
     * Switches the launcher icon alias (TASK-392). The manager enables the
     * chosen alias before disabling the others, so the app never loses its
     * last enabled launcher alias mid-switch; the flow then re-reads the
     * component state so the picker reflects what PackageManager actually
     * holds. Binder calls, so the whole switch runs on Dispatchers.Default.
     */
    fun selectLauncherIcon(variant: LauncherIconVariant) {
        viewModelScope.launch(Dispatchers.Default) {
            launcherIconManager.select(variant)
            _currentLauncherIcon.value = launcherIconManager.current()
            // The dynamic long-press shortcuts are anchored to the ENABLED
            // alias: a switch moves WHERE the set must live, so it re-derives
            // here (2026-09-09 trial: without this, the new variant's menu
            // came up empty until the next unrelated refresh).
            shareShortcutManager.refresh()
        }
    }

    // ========== HuggingFace Token Management ==========

    /**
     * Updates the token input field.
     */
    fun onTokenInputChanged(input: String) {
        _tokenInput.value = input
    }

    /**
     * Validates and saves the HuggingFace token.
     */
    fun validateAndSaveToken() {
        val token = _tokenInput.value.trim()
        if (token.isEmpty()) {
            _uiState.update { it.copy(errorMessage = getApplication<Application>().getString(R.string.error_token_empty)) }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isValidatingToken = true, errorMessage = null) }
            huggingFaceTokenManager.setTokenState(HuggingFaceTokenManager.TokenState.Validating)

            val apiClient = huggingFaceApiClient
            when (val result = apiClient.validateToken(token)) {
                is HuggingFaceApiClient.ValidationResult.Success -> {
                    huggingFaceTokenManager.saveToken(token)
                    huggingFaceTokenManager.saveUsername(result.username)
                    huggingFaceTokenManager.setTokenState(
                        HuggingFaceTokenManager.TokenState.Valid(
                            username = result.username,
                            maskedToken = huggingFaceTokenManager.maskToken(token)
                        )
                    )
                    _tokenInput.value = ""
                    _uiState.update { it.copy(isValidatingToken = false, saveSuccess = true) }
                    kotlinx.coroutines.delay(2000)
                    _uiState.update { it.copy(saveSuccess = null) }
                }
                is HuggingFaceApiClient.ValidationResult.Error -> {
                    huggingFaceTokenManager.setTokenState(
                        HuggingFaceTokenManager.TokenState.Invalid(result.message)
                    )
                    _uiState.update { it.copy(
                        isValidatingToken = false,
                        errorMessage = result.message
                    )}
                }
            }
        }
    }

    /**
     * Clears the stored HuggingFace token.
     */
    fun clearToken() {
        huggingFaceTokenManager.clearToken()
        _uiState.update { it.copy(saveSuccess = true) }
        viewModelScope.launch {
            kotlinx.coroutines.delay(2000)
            _uiState.update { it.copy(saveSuccess = null) }
        }
    }

    // ========== OAuth Authentication ==========

    /**
     * Handles the OAuth callback result.
     * Should be called from the ActivityResult callback.
     *
     * @param data The intent data from the OAuth callback
     */
    fun handleOAuthResult(data: Intent?) {
        Log.i(TAG, "Handling OAuth result")
        _oauthState.value = OAuthState.InProgress

        huggingFaceAuthManager.handleAuthResult(data) { result ->
            when (result) {
                is HuggingFaceAuthManager.AuthResult.Success -> {
                    Log.i(TAG, "OAuth successful for user: ${result.username}")
                    // The tokens are already saved by the callback
                    // Now we need to get them from the token response and save them
                    handleOAuthSuccess(result.username)
                }
                is HuggingFaceAuthManager.AuthResult.Cancelled -> {
                    Log.w(TAG, "OAuth cancelled: ${result.reason}")
                    _oauthState.value = OAuthState.Idle
                    _uiState.update { it.copy(errorMessage = getApplication<Application>().getString(R.string.error_auth_cancelled)) }
                }
                is HuggingFaceAuthManager.AuthResult.Error -> {
                    Log.e(TAG, "OAuth error: ${result.message}")
                    _oauthState.value = OAuthState.Error(result.message)
                    _uiState.update { it.copy(errorMessage = result.message) }
                }
            }
        }
    }

    /**
     * Handles successful OAuth authentication.
     * The tokens should already be extracted from the response.
     */
    private fun handleOAuthSuccess(username: String) {
        _oauthState.value = OAuthState.Success(username)
        _uiState.update { it.copy(saveSuccess = true) }

        // Clear success message after delay
        viewModelScope.launch {
            kotlinx.coroutines.delay(2000)
            _oauthState.value = OAuthState.Idle
            _uiState.update { it.copy(saveSuccess = null) }
        }
    }

    /**
     * Saves OAuth tokens to the token manager.
     *
     * @param accessToken The OAuth access token
     * @param refreshToken The OAuth refresh token
     * @param expiresAt Token expiration timestamp in milliseconds
     * @param username The authenticated user's name
     */
    fun saveOAuthTokens(
        accessToken: String,
        refreshToken: String?,
        expiresAt: Long,
        username: String
    ) {
        huggingFaceTokenManager.saveOAuthTokens(
            accessToken = accessToken,
            refreshToken = refreshToken ?: "",
            expiresAt = expiresAt,
            username = username
        )
        _oauthState.value = OAuthState.Success(username)
        _uiState.update { it.copy(saveSuccess = true) }

        viewModelScope.launch {
            kotlinx.coroutines.delay(2000)
            _oauthState.value = OAuthState.Idle
            _uiState.update { it.copy(saveSuccess = null) }
        }
    }

    /**
     * Clears OAuth state (e.g., when dismissing error dialog).
     */
    fun clearOAuthState() {
        _oauthState.value = OAuthState.Idle
    }

    /**
     * Clears any error message.
     */
    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    // ========== Model Selection ==========

    /**
     * Collects the active model from [ActiveModelRepository], which derives
     * backend, path and display name reactively from preferences; the uiState
     * stays in sync with any backend or model-path change without a manual reload.
     */
    fun loadCurrentModel() {
        viewModelScope.launch {
            activeModelRepository.activeModelFlow.collect { active ->
                _uiState.update {
                    it.copy(
                        transcriptionBackend = active.backendId,
                        currentModelPath = active.modelPath,
                        currentModelName = active.modelName
                    )
                }
            }
        }
    }

    /**
     * Scans for available models from all sources.
     */
    fun scanAvailableModels() {
        viewModelScope.launch {
            val models = ModelDiscovery.discoverAvailableModels(getApplication())
            _uiState.update { it.copy(availableModels = models) }
        }
    }

    // TASK-552 review: the DiscoveredModel selectModel is DELETED, not
    // migrated to ModelActivator: it had no callers (the Settings-tab model
    // list it served is long gone) and its body carried the GH #23 bug class
    // (persisting the LLM path while activating the default sherpa backend).
    // ---- TASK-490: user-chosen share-shortcut icons ----

    /** One share-capable backend row of the icon-pick card. */
    data class ShareIconBackend(
        val backendId: String,
        val label: String,
        val hasCustomIcon: Boolean,
    )

    private val _shareIconBackends = MutableStateFlow<List<ShareIconBackend>>(emptyList())
    val shareIconBackends: StateFlow<List<ShareIconBackend>> = _shareIconBackends.asStateFlow()

    /**
     * Re-derives the card rows: every share-capable backend (registry order,
     * blank-alias targets skipped: those have no shortcut to icon) plus
     * whether a pick is currently stored. Labels ride the registry's ONE
     * display-name derivation (variant-aware: the card says "Whisper Small"
     * where the shortcut does), and the whole derivation (path read + per-row
     * file stat) runs on IO.
     */
    suspend fun refreshShareIconBackends() = withContext(Dispatchers.IO) {
        val context = getApplication<Application>()
        _shareIconBackends.value = backendRegistry.backends
            .filter { it.shareAlias.isNotBlank() }
            .map { d ->
                val label = backendRegistry
                    .resolveDisplayName(context, preferencesManager, d.backendId)
                    .ifBlank { d.backendId }
                ShareIconBackend(
                    backendId = d.backendId,
                    label = label,
                    hasCustomIcon = shortcutIconStore.iconFile(d.backendId) != null,
                )
            }
    }

    /**
     * Copies the gallery pick app-side (TASK-490 AC3: never a URI grant) and
     * republishes the shortcut set: a pick that never reaches the launcher
     * is a no-op (review: the pick flow itself must trigger refresh, like
     * the sharing toggle and the icon-variant switcher do).
     */
    fun onShortcutIconPicked(backendId: String, uri: Uri, onDone: (Boolean) -> Unit) {
        viewModelScope.launch {
            val saved = shortcutIconStore.save(backendId, uri)
            refreshShareIconBackends()
            shareShortcutManager.refresh()
            onDone(saved)
        }
    }

    /** Reverts to the generated family icon and republishes. */
    fun clearShortcutIcon(backendId: String) {
        viewModelScope.launch {
            shortcutIconStore.clear(backendId)
            refreshShareIconBackends()
            shareShortcutManager.refresh()
        }
    }

    // ---- TASK-843/844: the backup archive (GH #158) ----

    /** The backup page's operation state; one terminal outcome per action. */
    sealed interface BackupState {
        data object Idle : BackupState
        data object Exporting : BackupState
        data object Importing : BackupState

        /**
         * [messageRes] formatted with [args] (int positions). [export]
         * scopes the terminal outcome to its own card: the page renders
         * one outcome line per action, not both (a shared un-scoped state
         * showed the export result under the import card too).
         */
        data class Done(
            val export: Boolean,
            val messageRes: Int,
            val args: List<Int> = emptyList(),
        ) : BackupState

        data class Failed(val export: Boolean, val messageRes: Int) : BackupState
    }

    private val _backupState = MutableStateFlow<BackupState>(BackupState.Idle)
    val backupState: StateFlow<BackupState> = _backupState.asStateFlow()

    /** Clears a terminal outcome so the page stops showing it. */
    fun resetBackupState() {
        _backupState.value = BackupState.Idle
    }

    /**
     * Writes the full archive to the SAF pick: whitelisted settings plus
     * the whole history streamed page-by-page onto the output stream (the
     * history never buffers as one heap copy; the 256MB lesson). Runs on
     * IO in viewModelScope like the model-bundle export (a compose scope
     * would cancel the zip mid-write when the page closes).
     */
    fun exportBackup(uri: Uri) = viewModelScope.launch(Dispatchers.IO) {
        _backupState.value = BackupState.Exporting
        try {
            val values = preferencesManager.exportPortableSettings()
            val out = getApplication<Application>().contentResolver.openOutputStream(uri)
                ?: error("cannot open export target $uri")
            out.use {
                ZipOutputStream(it).use { zip ->
                    BackupArchiveCodec.writeSettingsEntries(
                        zip, values, BuildConfig.VERSION_NAME, System.currentTimeMillis())
                    // TASK-1122 (GH #190): lean paged rows plus the parts
                    // seam's assembled text (a full-row SELECT * page is the
                    // 2MB CursorWindow wall on marathon rows).
                    // TASK-1122 increment 2: the assembled cues ride the
                    // same seam (a cues-spilled row's column is the prefix).
                    BackupHistoryCodec.writeHistoryEntry(
                        zip,
                        pageFetcher = { before, limit ->
                            transcriptTextStore.pageExportRows(before, limit)
                        },
                        fullTextOf = { row -> transcriptTextStore.fullTextOf(row.taskId) },
                        fullCuesOf = { row -> transcriptTextStore.fullCuesOf(row.taskId) })
                }
            }
            Log.i(TAG, "backup exported -> $uri (${values.size} settings keys)")
            _backupState.value = BackupState.Done(export = true, messageRes = R.string.backup_export_done)
        } catch (e: Exception) {
            Log.w(TAG, "backup export failed", e)
            _backupState.value = BackupState.Failed(export = true, messageRes = R.string.backup_export_failed)
        }
    }

    /**
     * Reads the SAF pick: the settings apply in ONE DataStore transaction
     * (whitelist-gated), the history rows merge idempotently (REPLACE on
     * the row id, streamed chunk-by-chunk straight off the zip stream so
     * the heap never holds the archive or the history whole, the 256MB
     * lesson), and malformed rows drop and count. Two passes over two
     * fresh streams (validation first, then the merge) instead of one
     * full-buffer copy. An unreadable archive applies NOTHING. A history
     * write failure after the settings applied leaves the settings
     * applied and reports its OWN outcome (the generic read-failure
     * string would misreport what happened); the retry is idempotent.
     * The store's own importRows bijection guard is NOT counted here by
     * design: it is defense in depth for non-VM callers, and this
     * run-scoped set is the counted layer.
     */
    fun importBackup(uri: Uri) = viewModelScope.launch(Dispatchers.IO) {
        _backupState.value = BackupState.Importing
        try {
            val resolver = getApplication<Application>().contentResolver
            val settings = resolver.openInputStream(uri)?.use {
                BackupArchiveCodec.readSettings(it)
            } ?: error("cannot open import source $uri")
            if (settings == null) {
                _backupState.value = BackupState.Failed(
                    export = false, messageRes = R.string.backup_import_failed)
                return@launch
            }
            preferencesManager.importPortableSettings(settings)
            try {
                var imported = 0
                // TASK-1131 bijection guard: taskId is the parts namespace
                // key, so two archive lines sharing one taskId tear each
                // other at the store. This run-scoped set drops every line
                // whose taskId a previous chunk of THIS import already
                // claimed (the store's own importRows guard pins one batch;
                // duplicates here count as dropped, like malformed lines).
                val seenTaskIds = HashSet<String>()
                var duplicateDropped = 0
                var malformedDropped = 0
                resolver.openInputStream(uri)?.use { stream ->
                    BackupArchiveCodec.openHistoryReader(stream)?.let { reader ->
                        malformedDropped = BackupHistoryCodec.readHistoryEntryChunked(reader) { chunk ->
                            // A blank taskId (legacy/foreign lines missing the
                            // key) is a meaningless identifier: blank rows never
                            // claim the namespace (importRows mints each its own),
                            // so only real ids dedup here.
                            val fresh = chunk.filter { it.taskId.isBlank() || seenTaskIds.add(it.taskId) }
                            duplicateDropped += chunk.size - fresh.size
                            imported += fresh.size
                            // TASK-1122 (GH #190): the spill-aware merge
                            // (REPLACE on id stays idempotent; rows past the
                            // threshold land prefix + parts, never a big
                            // inline blob the reads could not open).
                            transcriptTextStore.importRows(fresh)
                        }
                    }
                }
                val dropped = malformedDropped + duplicateDropped
                Log.i(TAG, "backup imported: ${settings.size} keys, $imported rows, " +
                    "$duplicateDropped duplicate rows dropped, $malformedDropped malformed " +
                    "lines dropped ($dropped dropped total)")
                _backupState.value = BackupState.Done(
                    export = false,
                    messageRes = R.string.backup_import_done,
                    args = listOf(imported, dropped))
            } catch (e: Exception) {
                Log.w(TAG, "backup history merge failed", e)
                _backupState.value = BackupState.Failed(
                    export = false, messageRes = R.string.backup_import_history_failed)
            }
        } catch (e: Exception) {
            Log.w(TAG, "backup import failed", e)
            _backupState.value = BackupState.Failed(
                export = false, messageRes = R.string.backup_import_failed)
        }
    }
}
