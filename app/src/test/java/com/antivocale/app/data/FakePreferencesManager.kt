package com.antivocale.app.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.map

/**
 * Minimal [PreferencesManager] fake whose flow accessors return MutableStateFlows
 * that tests can mutate to simulate preference changes.
 *
 * Shared fixture: used by [ActiveModelRepositoryTest] and by the ViewModel tests
 * that drive the real ActiveModelRepository end-to-end (TASK-258 acceptance #4).
 * Extracted from ActiveModelRepositoryTest when a second consumer appeared.
 *
 * Every interface member is stubbed. Suspend mutators are no-ops (or update the
 * backing flow for convenience). Benchmark flows return empty maps.
 * The legacy language getter returns "en".
 */
internal class FakePreferencesManager : PreferencesManager {

    val _modelPath = MutableStateFlow<String?>(null)
    val _keepAliveTimeout = MutableStateFlow(5)
    val _subtitleChoiceTimeout = MutableStateFlow(5)
    val _whatsNewLastShownVersion = MutableStateFlow(PreferencesManager.DEFAULT_WHATS_NEW_LAST_SHOWN_VERSION)
    val _themePreference = MutableStateFlow("DEFAULT")
    val _themeMode = MutableStateFlow("SYSTEM")
    val _transcriptionBackend = MutableStateFlow(PreferencesManager.DEFAULT_TRANSCRIPTION_BACKEND)
    val _externalCatalogUrl = MutableStateFlow(PreferencesManager.DEFAULT_EXTERNAL_CATALOG_URL)
    private val _sherpaModelPaths = mutableMapOf<String, MutableStateFlow<String?>>()

    /** Backing flow for a catalog entry's saved model path (mirrors the keyed accessor). */
    fun _sherpaModelPath(entryId: String): MutableStateFlow<String?> =
        _sherpaModelPaths.getOrPut(entryId) { MutableStateFlow(null) }
    val _externalMigrationDone = MutableStateFlow(false)
    val _customTransducerModelPath = MutableStateFlow<String?>(null)
    val _customTransducerModelType = MutableStateFlow(PreferencesManager.DEFAULT_CUSTOM_TRANSDUCER_MODEL_TYPE)
    /** TASK-1220: null = never touched; saveAutoCopyEnabled makes it explicit.
     *  The plain enabled view derives from this single stored fact, like the impl. */
    val _autoCopyEnabledExplicit = MutableStateFlow<Boolean?>(null)
    /** TASK-1223: null = the retired-model notice was never decided. */
    val _retiredModelChoice = MutableStateFlow<String?>(null)
    val _signatureEnabled = MutableStateFlow(false)
    val _signatureText = MutableStateFlow("")
    val _signaturePosition = MutableStateFlow("append")
    val _outputFolderUri = MutableStateFlow<String?>(null)
    val _voiceNoteWatermark = MutableStateFlow<String?>(null)
    override val voiceNoteWatermark: Flow<String?> = _voiceNoteWatermark
    override suspend fun bumpVoiceNoteWatermark(candidate: String) {
        val current = _voiceNoteWatermark.value
        if (current == null || candidate > current) _voiceNoteWatermark.value = candidate
    }
    override suspend fun resetVoiceNoteWatermark() { _voiceNoteWatermark.value = null }
    // TASK-891: the Business twin (independent counter tree).
    val _voiceNoteBusinessWatermark = MutableStateFlow<String?>(null)
    override val voiceNoteBusinessWatermark: Flow<String?> = _voiceNoteBusinessWatermark
    override suspend fun bumpVoiceNoteBusinessWatermark(candidate: String) {
        val current = _voiceNoteBusinessWatermark.value
        if (current == null || candidate > current) _voiceNoteBusinessWatermark.value = candidate
    }
    override suspend fun resetVoiceNoteBusinessWatermark() { _voiceNoteBusinessWatermark.value = null }
    // TASK-1047: the watched-folder twin (the mtime watermark).
    val _voiceNoteWatchedWatermark = MutableStateFlow<String?>(null)
    override val voiceNoteWatchedWatermark: Flow<String?> = _voiceNoteWatchedWatermark
    override suspend fun bumpVoiceNoteWatchedWatermark(candidate: String) {
        val current = _voiceNoteWatchedWatermark.value
        if (current == null || candidate > current) _voiceNoteWatchedWatermark.value = candidate
    }
    override suspend fun resetVoiceNoteWatchedWatermark() { _voiceNoteWatchedWatermark.value = null }
    val _vadEnabled = MutableStateFlow(false)
    val _freezeProtectionEnabled = MutableStateFlow(false)
    override val freezeProtectionEnabled: Flow<Boolean> = _freezeProtectionEnabled
    override suspend fun saveFreezeProtectionEnabled(enabled: Boolean) { _freezeProtectionEnabled.value = enabled }
    val _vadAdvisoryDismissed = MutableStateFlow(false)
    val _progressiveTranscription = MutableStateFlow(true)
    val _punctuationMode = MutableStateFlow(PreferencesManager.DEFAULT_PUNCTUATION_MODE)
    val _punctuationPrompt = MutableStateFlow("")
    val _keywordBiasing = MutableStateFlow("")
    val _biasingScore = MutableStateFlow(PreferencesManager.DEFAULT_BIASING_SCORE)
    val _summarizeEnabled = MutableStateFlow(PreferencesManager.DEFAULT_SUMMARIZE_ENABLED)
    val _summaryPrompt = MutableStateFlow("")
    val _summaryPreset = MutableStateFlow(PreferencesManager.DEFAULT_SUMMARY_PRESET)
    val _defaultPrompt = MutableStateFlow("")
    val _threadCount = MutableStateFlow(PreferencesManager.DEFAULT_THREAD_COUNT)
    val _inferenceProvider = MutableStateFlow("auto")
    val _transcriptionLanguage = MutableStateFlow("auto")
    // TASK-685: null mirrors the untouched default (key absent in the impl).
    val _modelFilterLanguage = MutableStateFlow<String?>(null)
    val _swipeActionMode = MutableStateFlow("REVEAL")
    val _groupLogsByConversation = MutableStateFlow(true)
    val _showTechnicalDetails = MutableStateFlow(PreferencesManager.DEFAULT_SHOW_TECHNICAL_DETAILS)
    val _advancedSharingEnabled = MutableStateFlow(false)
    val _showRetranscribeButton = MutableStateFlow(true)
    val _advancedShareFormats = MutableStateFlow(PreferencesManager.DEFAULT_ADVANCED_SHARE_FORMATS)
    val _wordTapSeek = MutableStateFlow(PreferencesManager.DEFAULT_WORD_TAP_SEEK)
    val _memoryProtection = MutableStateFlow(false)
    // TASK-274: consent gate for the exported automation receivers.
    val _externalAutomationEnabled = MutableStateFlow(PreferencesManager.DEFAULT_EXTERNAL_AUTOMATION_ENABLED)
    // TASK-785: consent gate for the Open Transcribe provider service.
    val _openTranscribeEnabled = MutableStateFlow(PreferencesManager.DEFAULT_OPEN_TRANSCRIBE_ENABLED)
    val _voiceNoteIdentityEnabled = MutableStateFlow(PreferencesManager.DEFAULT_VOICE_NOTE_IDENTITY_ENABLED)
    // TASK-271: the voice-note detection gate, default off like the real impl.
    val _voiceNoteDetectionEnabled = MutableStateFlow(PreferencesManager.DEFAULT_VOICE_NOTE_DETECTION_ENABLED)
    val _voiceNoteTreeUri = MutableStateFlow<String?>(null)
    // TASK-1125 tranche 6: the entity-chips master switch.
    val _entityChipsEnabled = MutableStateFlow(PreferencesManager.DEFAULT_ENTITY_CHIPS_ENABLED)
    val _voiceNoteBusinessDetectionEnabled = MutableStateFlow(PreferencesManager.DEFAULT_VOICE_NOTE_DETECTION_ENABLED)
    val _voiceNoteBusinessTreeUri = MutableStateFlow<String?>(null)
    // TASK-966: the watched-folder source's pair, default off like the rest.
    val _voiceNoteWatchedDetectionEnabled = MutableStateFlow(PreferencesManager.DEFAULT_VOICE_NOTE_DETECTION_ENABLED)
    val _voiceNoteWatchedTreeUri = MutableStateFlow<String?>(null)
    // TASK-1187: the received-only pair, the counters and the ledger.
    val _voiceNoteIncomingOnly = MutableStateFlow(PreferencesManager.DEFAULT_VOICE_NOTE_INCOMING_ONLY)
    val _voiceNoteBusinessIncomingOnly = MutableStateFlow(PreferencesManager.DEFAULT_VOICE_NOTE_INCOMING_ONLY)
    val _voiceNoteIncomingSkipCount = MutableStateFlow(0)
    val _voiceNoteBusinessIncomingSkipCount = MutableStateFlow(0)
    val _voiceNoteSkippedLedgerJson = MutableStateFlow<String?>(null)
    override val voiceNoteIncomingOnly: Flow<Boolean> get() = _voiceNoteIncomingOnly
    override val voiceNoteBusinessIncomingOnly: Flow<Boolean> get() = _voiceNoteBusinessIncomingOnly
    override val voiceNoteIncomingSkipCount: Flow<Int> get() = _voiceNoteIncomingSkipCount
    override val voiceNoteBusinessIncomingSkipCount: Flow<Int> get() = _voiceNoteBusinessIncomingSkipCount
    override val voiceNoteSkippedLedgerJson: Flow<String?> get() = _voiceNoteSkippedLedgerJson
    override suspend fun saveVoiceNoteIncomingOnly(enabled: Boolean) { _voiceNoteIncomingOnly.value = enabled }
    override suspend fun saveVoiceNoteBusinessIncomingOnly(enabled: Boolean) { _voiceNoteBusinessIncomingOnly.value = enabled }
    override suspend fun bumpVoiceNoteIncomingSkipCount() { _voiceNoteIncomingSkipCount.value += 1 }
    override suspend fun bumpVoiceNoteBusinessIncomingSkipCount() { _voiceNoteBusinessIncomingSkipCount.value += 1 }
    override suspend fun saveVoiceNoteSkippedLedgerJson(json: String?) { _voiceNoteSkippedLedgerJson.value = json }
    // TASK-681: the LAN-offload (OmniVoice) gate and its config triple.
    val _remoteOmnivoiceEnabled = MutableStateFlow(PreferencesManager.DEFAULT_REMOTE_OMNIVOICE_ENABLED)
    val _remoteOmnivoiceEndpoint = MutableStateFlow(PreferencesManager.DEFAULT_REMOTE_OMNIVOICE_ENDPOINT)
    val _remoteOmnivoiceApiKey = MutableStateFlow(PreferencesManager.DEFAULT_REMOTE_OMNIVOICE_API_KEY)
    val _remoteOmnivoiceModel = MutableStateFlow(PreferencesManager.DEFAULT_REMOTE_OMNIVOICE_MODEL)
    val _compactResultActions = MutableStateFlow(PreferencesManager.DEFAULT_COMPACT_RESULT_ACTIONS)
    val _languageChipEnabled = MutableStateFlow(PreferencesManager.DEFAULT_LANGUAGE_CHIP_ENABLED)
    val _externalModelsJson = MutableStateFlow<String?>(null)
    val _scheduledFoldersJson = MutableStateFlow<String?>(null)
    val _partialTranscriptionText = MutableStateFlow<String?>(null)
    val _pendingBackendLoad = MutableStateFlow<String?>(null)
    override val pendingBackendLoad: Flow<String?> get() = _pendingBackendLoad
    override suspend fun savePendingBackendLoad(backendId: String?) { _pendingBackendLoad.value = backendId }
    val _partialTranscriptionTimestamp = MutableStateFlow<Long?>(null)
    val _benchmarkResults = MutableStateFlow<Map<String, String>>(emptyMap())

    override val modelPath: Flow<String?> get() = _modelPath
    override val keepAliveTimeout: Flow<Int> get() = _keepAliveTimeout
    override val subtitleChoiceTimeoutMinutes: Flow<Int> get() = _subtitleChoiceTimeout
    override val whatsNewLastShownVersion: Flow<Int> get() = _whatsNewLastShownVersion
    override val themePreference: Flow<String> get() = _themePreference
    override val themeMode: Flow<String> get() = _themeMode
    override val transcriptionBackend: Flow<String> get() = _transcriptionBackend
    val _wipedRepairCapturedActive = MutableStateFlow("")
    override val wipedRepairCapturedActive: Flow<String> get() = _wipedRepairCapturedActive
    val _wipedRepairCapturedPin = MutableStateFlow("")
    val _wipedRepairDeadSources = MutableStateFlow(emptySet<String>())
    override val wipedRepairCapturedPin: Flow<String> get() = _wipedRepairCapturedPin
    override val wipedRepairDeadSources: Flow<Set<String>> = _wipedRepairDeadSources
    override fun sherpaModelPath(entryId: String): Flow<String?> = _sherpaModelPath(entryId)
    override val externalCatalogUrl: Flow<String> get() = _externalCatalogUrl
    override suspend fun saveExternalCatalogUrl(url: String) { _externalCatalogUrl.value = url }
    override suspend fun clearExternalCatalogUrl() { _externalCatalogUrl.value = PreferencesManager.DEFAULT_EXTERNAL_CATALOG_URL }

    override val externalMigrationDone: Flow<Boolean> get() = _externalMigrationDone
    override val customTransducerModelPath: Flow<String?> get() = _customTransducerModelPath
    override val customTransducerModelType: Flow<String> get() = _customTransducerModelType
    override val autoCopyEnabled: Flow<Boolean> = _autoCopyEnabledExplicit
        .map { it ?: PreferencesManager.DEFAULT_AUTO_COPY_ENABLED }
    override val autoCopyEnabledExplicit: Flow<Boolean?> get() = _autoCopyEnabledExplicit
    override val retiredModelChoice: Flow<String?> get() = _retiredModelChoice
    override val signatureEnabled: Flow<Boolean> get() = _signatureEnabled
    override val signatureText: Flow<String> get() = _signatureText
    override val signaturePosition: Flow<String> get() = _signaturePosition
    override val outputFolderUri: Flow<String?> get() = _outputFolderUri
    private val _transcriptExportFormat = MutableStateFlow(PreferencesManager.DEFAULT_TRANSCRIPT_EXPORT_FORMAT)
    override val transcriptExportFormat: Flow<String> get() = _transcriptExportFormat
    private val _markdownExportContent = MutableStateFlow(PreferencesManager.DEFAULT_MARKDOWN_EXPORT_CONTENT)
    override val markdownExportContent: Flow<String> get() = _markdownExportContent
    // GH #223 (TASK-1195): the interface member is abstract like its
    // siblings, so every implementer must override it; this fake does, for
    // tests that flip the knob.
    private val _autoSaveSourceNames = MutableStateFlow(PreferencesManager.DEFAULT_AUTO_SAVE_SOURCE_NAMES)
    override val autoSaveSourceNames: Flow<Boolean> get() = _autoSaveSourceNames
    override val vadEnabled: Flow<Boolean> get() = _vadEnabled
    override val vadAdvisoryDismissed: Flow<Boolean> get() = _vadAdvisoryDismissed
    private val _onboardingCompleted = MutableStateFlow(false)
    override val onboardingCompleted = _onboardingCompleted
    override val progressiveTranscription: Flow<Boolean> get() = _progressiveTranscription
    // TASK-186: early preview, default off like the real impl.
    private val _earlyPreviewEnabled = MutableStateFlow(PreferencesManager.DEFAULT_EARLY_PREVIEW)
    override val earlyPreviewEnabled: Flow<Boolean> get() = _earlyPreviewEnabled

    private val _interruptedRunNotifications = MutableStateFlow(PreferencesManager.DEFAULT_INTERRUPTED_RUN_NOTIFICATIONS)
    override val interruptedRunNotifications: Flow<Boolean> get() = _interruptedRunNotifications
    override val punctuationMode: Flow<String> get() = _punctuationMode
    override val punctuationPrompt: Flow<String> get() = _punctuationPrompt
    override val keywordBiasing: Flow<String> get() = _keywordBiasing
    override val biasingScore: Flow<Float> get() = _biasingScore
    override val summarizeEnabled: Flow<Boolean> get() = _summarizeEnabled
    override val summaryPrompt: Flow<String> get() = _summaryPrompt
    override suspend fun saveSummaryPrompt(prompt: String) { _summaryPrompt.value = prompt.take(PreferencesManager.PROMPT_CAP) }
    override val summaryPreset: Flow<String> get() = _summaryPreset
    override suspend fun saveSummaryPreset(preset: String) {
        _summaryPreset.value = com.antivocale.app.transcription.SummaryPreset.fromKey(preset).key
    }
    override suspend fun reconcileLegacySummaryPrompt() = Unit
    override val defaultPrompt: Flow<String> get() = _defaultPrompt
    override val threadCount: Flow<Int> get() = _threadCount
    override val inferenceProvider: Flow<String> get() = _inferenceProvider
    override val transcriptionLanguage: Flow<String> get() = _transcriptionLanguage
    override val modelFilterLanguage: Flow<String?> get() = _modelFilterLanguage
    override val swipeActionMode: Flow<String> get() = _swipeActionMode
    override val groupLogsByConversation: Flow<Boolean> get() = _groupLogsByConversation
    override val showTechnicalDetails: Flow<Boolean> get() = _showTechnicalDetails
    override val advancedSharingEnabled: Flow<Boolean> get() = _advancedSharingEnabled
    override val showRetranscribeButton: Flow<Boolean> get() = _showRetranscribeButton
    override val advancedShareFormats: Flow<Boolean> get() = _advancedShareFormats
    override val wordTapSeek: Flow<Boolean> get() = _wordTapSeek
    override val memoryProtection: Flow<Boolean> get() = _memoryProtection
    override val externalAutomationEnabled: Flow<Boolean> get() = _externalAutomationEnabled
    override val openTranscribeEnabled: Flow<Boolean> get() = _openTranscribeEnabled
    override val voiceNoteIdentityEnabled: Flow<Boolean> get() = _voiceNoteIdentityEnabled
    override val voiceNoteDetectionEnabled: Flow<Boolean> get() = _voiceNoteDetectionEnabled
    override val voiceNoteTreeUri: Flow<String?> get() = _voiceNoteTreeUri
    override val entityChipsEnabled: Flow<Boolean> get() = _entityChipsEnabled
    override val voiceNoteBusinessDetectionEnabled: Flow<Boolean> get() = _voiceNoteBusinessDetectionEnabled
    override val voiceNoteBusinessTreeUri: Flow<String?> get() = _voiceNoteBusinessTreeUri
    override val voiceNoteWatchedDetectionEnabled: Flow<Boolean> get() = _voiceNoteWatchedDetectionEnabled
    override val voiceNoteWatchedTreeUri: Flow<String?> get() = _voiceNoteWatchedTreeUri
    // (the TASK-1187 members live with their backing fields above)
    override val remoteOmnivoiceEnabled: Flow<Boolean> get() = _remoteOmnivoiceEnabled
    override val remoteOmnivoiceEndpoint: Flow<String> get() = _remoteOmnivoiceEndpoint
    override val remoteOmnivoiceApiKey: Flow<String> get() = _remoteOmnivoiceApiKey
    override val remoteOmnivoiceModel: Flow<String> get() = _remoteOmnivoiceModel
    override suspend fun saveRemoteOmnivoiceEnabled(enabled: Boolean) {
        _remoteOmnivoiceEnabled.value = enabled
        // TASK-681: mirrors the impl's coupled write (disable resets a
        // selection pointing at the backend, same turn).
        if (!enabled && _transcriptionBackend.value ==
            com.antivocale.app.transcription.RemoteOmnivoiceBackend.BACKEND_ID
        ) {
            _transcriptionBackend.value = PreferencesManager.DEFAULT_TRANSCRIPTION_BACKEND
        }
    }
    override suspend fun saveRemoteOmnivoiceConfig(endpoint: String, apiKey: String, model: String) {
        _remoteOmnivoiceEndpoint.value = endpoint.trim()
        _remoteOmnivoiceApiKey.value = apiKey.trim()
        _remoteOmnivoiceModel.value = model.trim()
    }
    override suspend fun saveRemoteOmnivoiceEndpoint(url: String) { _remoteOmnivoiceEndpoint.value = url.trim() }
    override suspend fun saveRemoteOmnivoiceApiKey(key: String) { _remoteOmnivoiceApiKey.value = key.trim() }
    override suspend fun saveRemoteOmnivoiceModel(model: String) { _remoteOmnivoiceModel.value = model.trim() }
    override val compactResultActions: Flow<Boolean> get() = _compactResultActions
    override val languageChipEnabled: Flow<Boolean> get() = _languageChipEnabled
    override val externalModelsJson: Flow<String?> get() = _externalModelsJson
    override val scheduledFoldersJson: Flow<String?> get() = _scheduledFoldersJson
    override val partialTranscriptionText: Flow<String?> get() = _partialTranscriptionText
    override val partialTranscriptionTimestamp: Flow<Long?> get() = _partialTranscriptionTimestamp

    // Suspend mutators: update backing flows for convenience
    override suspend fun saveModelPath(path: String) { _modelPath.value = path }
    override suspend fun clearModelPath() { _modelPath.value = null }
    override suspend fun saveKeepAliveTimeout(minutes: Int) { _keepAliveTimeout.value = minutes }
    override suspend fun saveSubtitleChoiceTimeoutMinutes(minutes: Int) { _subtitleChoiceTimeout.value = minutes }
    override suspend fun saveWhatsNewLastShownVersion(versionCode: Int) { _whatsNewLastShownVersion.value = versionCode }
    override suspend fun saveThemePreference(theme: String) { _themePreference.value = theme }
    override suspend fun saveThemeMode(mode: String) { _themeMode.value = mode }
    override suspend fun saveTranscriptionBackend(backendId: String) { _transcriptionBackend.value = backendId }
    override suspend fun saveWipedRepairCapturedActive(backendId: String) { _wipedRepairCapturedActive.value = backendId }
    override suspend fun saveWipedRepairCapturedPin(backendId: String) { _wipedRepairCapturedPin.value = backendId }

    override suspend fun saveWipedRepairDeadSources(ids: Set<String>) { _wipedRepairDeadSources.value = ids }
    override suspend fun saveSherpaModelPath(entryId: String, path: String) { _sherpaModelPath(entryId).value = path }
    override suspend fun clearSherpaModelPath(entryId: String) { _sherpaModelPath(entryId).value = null }
    override suspend fun saveExternalMigrationDone(done: Boolean) { _externalMigrationDone.value = done }
    override suspend fun saveAutoCopyEnabled(enabled: Boolean) { _autoCopyEnabledExplicit.value = enabled }
    override suspend fun clearAutoCopyEnabled() { _autoCopyEnabledExplicit.value = null }
    override suspend fun saveRetiredModelChoice(choice: String) { _retiredModelChoice.value = choice }
    override suspend fun clearRetiredModelChoice() { _retiredModelChoice.value = null }
    override suspend fun saveSignatureEnabled(enabled: Boolean) { _signatureEnabled.value = enabled }
    override suspend fun saveSignatureText(text: String) { _signatureText.value = text.trim() }
    override suspend fun saveSignaturePosition(position: String) { _signaturePosition.value = position }
    override suspend fun saveOutputFolderUri(uri: String?) { _outputFolderUri.value = uri }
    override suspend fun saveTranscriptExportFormat(format: String) { _transcriptExportFormat.value = format }
    override suspend fun saveMarkdownExportContent(content: String) { _markdownExportContent.value = content }
    override suspend fun saveAutoSaveSourceNames(enabled: Boolean) { _autoSaveSourceNames.value = enabled }
    override suspend fun saveVadEnabled(enabled: Boolean) { _vadEnabled.value = enabled }
    override suspend fun saveVadAdvisoryDismissed(dismissed: Boolean) { _vadAdvisoryDismissed.value = dismissed }
    override suspend fun saveOnboardingCompleted(completed: Boolean) { _onboardingCompleted.value = completed }
    override suspend fun saveProgressiveTranscription(enabled: Boolean) { _progressiveTranscription.value = enabled }
    override suspend fun saveEarlyPreviewEnabled(enabled: Boolean) { _earlyPreviewEnabled.value = enabled }
    override suspend fun saveInterruptedRunNotifications(enabled: Boolean) { _interruptedRunNotifications.value = enabled }
    override suspend fun getInterruptedRunNotifications(): Boolean = _interruptedRunNotifications.value
    override suspend fun savePunctuationMode(mode: String) { _punctuationMode.value = mode }
    override suspend fun savePunctuationPrompt(prompt: String) { _punctuationPrompt.value = prompt.take(PreferencesManager.PROMPT_CAP) }
    override suspend fun saveKeywordBiasing(terms: String) { _keywordBiasing.value = terms.take(PreferencesManager.PROMPT_CAP) }
    override suspend fun saveBiasingScore(value: Float) { _biasingScore.value = value.coerceIn(PreferencesManager.MIN_BIASING_SCORE, PreferencesManager.MAX_BIASING_SCORE) }
    override suspend fun saveSummarizeEnabled(enabled: Boolean) { _summarizeEnabled.value = enabled }
    override suspend fun saveDefaultPrompt(prompt: String) { _defaultPrompt.value = prompt.take(PreferencesManager.PROMPT_CAP) }
    override suspend fun saveThreadCount(threads: Int) { _threadCount.value = threads }
    override suspend fun saveInferenceProvider(provider: String) { _inferenceProvider.value = provider }
    override suspend fun saveTranscriptionLanguage(language: String) { _transcriptionLanguage.value = language }
    override suspend fun saveModelFilterLanguage(code: String) { _modelFilterLanguage.value = code }
    override suspend fun saveSwipeActionMode(mode: String) { _swipeActionMode.value = mode }
    override suspend fun saveGroupLogsByConversation(enabled: Boolean) { _groupLogsByConversation.value = enabled }
    override suspend fun saveShowTechnicalDetails(enabled: Boolean) { _showTechnicalDetails.value = enabled }
    override suspend fun saveAdvancedSharingEnabled(enabled: Boolean) { _advancedSharingEnabled.value = enabled }
    override suspend fun saveShowRetranscribeButton(enabled: Boolean) { _showRetranscribeButton.value = enabled }
    override suspend fun saveAdvancedShareFormats(enabled: Boolean) { _advancedShareFormats.value = enabled }
    override suspend fun saveWordTapSeek(enabled: Boolean) { _wordTapSeek.value = enabled }
    override suspend fun saveMemoryProtection(enabled: Boolean) { _memoryProtection.value = enabled }
    override suspend fun saveExternalAutomationEnabled(enabled: Boolean) { _externalAutomationEnabled.value = enabled }
    override suspend fun saveOpenTranscribeEnabled(enabled: Boolean) { _openTranscribeEnabled.value = enabled }
    override suspend fun saveVoiceNoteIdentityEnabled(enabled: Boolean) { _voiceNoteIdentityEnabled.value = enabled }
    override suspend fun saveVoiceNoteDetectionEnabled(enabled: Boolean) { _voiceNoteDetectionEnabled.value = enabled }
    override suspend fun saveVoiceNoteTreeUri(uri: String?) { _voiceNoteTreeUri.value = uri }
    override suspend fun saveEntityChipsEnabled(enabled: Boolean) { _entityChipsEnabled.value = enabled }
    override suspend fun saveVoiceNoteBusinessDetectionEnabled(enabled: Boolean) { _voiceNoteBusinessDetectionEnabled.value = enabled }
    override suspend fun saveVoiceNoteBusinessTreeUri(uri: String?) { _voiceNoteBusinessTreeUri.value = uri }
    override suspend fun saveVoiceNoteWatchedDetectionEnabled(enabled: Boolean) { _voiceNoteWatchedDetectionEnabled.value = enabled }
    override suspend fun saveVoiceNoteWatchedTreeUri(uri: String?) { _voiceNoteWatchedTreeUri.value = uri }
    override suspend fun saveCompactResultActions(enabled: Boolean) { _compactResultActions.value = enabled }
    override suspend fun saveLanguageChipEnabled(enabled: Boolean) { _languageChipEnabled.value = enabled }
    override suspend fun saveExternalModelsJson(json: String) { _externalModelsJson.value = json }
    override suspend fun saveScheduledFoldersJson(json: String?) { _scheduledFoldersJson.value = json }
    override suspend fun clearPartialTranscriptionState() {
        _partialTranscriptionText.value = null
        _partialTranscriptionTimestamp.value = null
    }
    override suspend fun refreshPartialTranscriptionTimestamp() {
        _partialTranscriptionTimestamp.value = System.currentTimeMillis()
    }
    override suspend fun getLegacyLanguagePreference(): String = "en"

    override suspend fun saveBenchmarkResult(modelId: String, jsonResult: String) {
        _benchmarkResults.value = _benchmarkResults.value + (modelId to jsonResult)
    }

    override fun getBenchmarkResult(modelId: String): Flow<String?> =
        _benchmarkResults.map { it[modelId] }

    override fun getAllBenchmarkResults(): Flow<Map<String, String>> = _benchmarkResults

    override suspend fun clearBenchmarkResult(modelId: String) {
        _benchmarkResults.value = _benchmarkResults.value - modelId
    }

    // GH #43
    val _refinementEnabled = MutableStateFlow(false)
    override val refinementEnabled: Flow<Boolean> = _refinementEnabled

    // TASK-740: the two-pass refinement model pin (empty = inherit active).
    val _refinementModelBackendId = MutableStateFlow("")
    override val refinementModelBackendId: Flow<String> = _refinementModelBackendId
    override suspend fun saveRefinementModelBackendId(backendId: String) {
        _refinementModelBackendId.value = backendId
    }

    // TASK-1329: the one-step compare-and-clear the real scrub's single
    // edit transform performs; the StateFlow's CAS is the fake's whole
    // store, so no read-then-write window exists here by construction.
    override suspend fun clearRefinementPinIfNaming(backendId: String): Boolean =
        _refinementModelBackendId.compareAndSet(backendId, "")

    // TASK-588.1: the advanced-reveal state (default collapsed, like prod).
    val _transcriptionAdvancedExpanded = MutableStateFlow(false)
    override val settingsTranscriptionAdvancedExpanded: Flow<Boolean> = _transcriptionAdvancedExpanded
    override suspend fun saveSettingsTranscriptionAdvancedExpanded(expanded: Boolean) {
        _transcriptionAdvancedExpanded.value = expanded
    }
    override suspend fun saveRefinementEnabled(enabled: Boolean) {
        _refinementEnabled.value = enabled
    }

    val _speakerLabelsEnabled = MutableStateFlow(false)
    override val speakerLabelsEnabled: Flow<Boolean> = _speakerLabelsEnabled
    override suspend fun saveSpeakerLabelsEnabled(enabled: Boolean) {
        _speakerLabelsEnabled.value = enabled
    }

    // TASK-1095: the sensitivity step, default BALANCED like the real impl.
    val _speakerSensitivity = MutableStateFlow(PreferencesManager.DEFAULT_SPEAKER_SENSITIVITY)
    override val speakerSensitivity: Flow<String> = _speakerSensitivity
    override suspend fun saveSpeakerSensitivity(sensitivity: String) {
        _speakerSensitivity.value = sensitivity
    }

    // TASK-670 (GH #83): the named-labels gate, default off like the real impl.
    val _speakerIdEnabled = MutableStateFlow(PreferencesManager.DEFAULT_SPEAKER_ID_ENABLED)
    override val speakerIdEnabled: Flow<Boolean> = _speakerIdEnabled
    override suspend fun saveSpeakerIdEnabled(enabled: Boolean) {
        _speakerIdEnabled.value = enabled
    }

    // TASK-576
    val _textScale = MutableStateFlow(PreferencesManager.DEFAULT_TEXT_SCALE)
    override val textScalePreference: Flow<String> = _textScale
    override suspend fun saveTextScale(value: String) {
        _textScale.value = value
    }

    // TASK-1200
    val _readingMode = MutableStateFlow(PreferencesManager.DEFAULT_READING_MODE)
    override val readingMode: Flow<String> = _readingMode
    override suspend fun saveReadingMode(value: String) {
        _readingMode.value = value
    }

    override suspend fun clearAllBenchmarkResults() {
        _benchmarkResults.value = emptyMap()
    }

    // TASK-575: in-memory stand-in; the merge mirrors the Impl's transaction.
    val _measuredModelMemory = MutableStateFlow<Map<String, com.antivocale.app.transcription.MeasuredModelMemory.Record>>(emptyMap())
    override val measuredModelMemory: Flow<Map<String, com.antivocale.app.transcription.MeasuredModelMemory.Record>> = _measuredModelMemory
    override suspend fun mergeMeasuredModelMemorySample(
        key: String,
        loadDeltaBytes: Long,
        modelSizeBytes: Long,
    ) {
        val m = com.antivocale.app.transcription.MeasuredModelMemory
        _measuredModelMemory.update { records ->
            m.merge(records[key], loadDeltaBytes, modelSizeBytes, 0L)?.let { records + (key to it) } ?: records
        }
    }

    override suspend fun pruneMeasuredModelMemory(validKeys: Set<String>) {
        _measuredModelMemory.update { it.filterKeys { k -> k in validKeys } }
    }

    // TASK-675: silent-model demotion set (mirrors the Impl's set semantics).
    val _demotedBackends = MutableStateFlow<Set<String>>(emptySet())
    override val demotedBackends: Flow<Set<String>> get() = _demotedBackends
    override suspend fun markBackendDemoted(backendId: String) {
        _demotedBackends.value = _demotedBackends.value + backendId
    }
    override suspend fun clearDemotedBackend(backendId: String) {
        _demotedBackends.value = _demotedBackends.value - backendId
    }

    // TASK-1358: the healed-path drift flag (mirrors the Impl's set semantics).
    val _healedPathDrift = MutableStateFlow<Set<String>>(emptySet())
    override val healedPathDrift: Flow<Set<String>> get() = _healedPathDrift
    override suspend fun armHealedPathDrift(entryId: String) {
        _healedPathDrift.value = _healedPathDrift.value + entryId
    }
    override suspend fun clearHealedPathDrift(entryId: String) {
        _healedPathDrift.value = _healedPathDrift.value - entryId
    }

    // TASK-843: the portable-settings round-trip (in-memory mirror; the
    // import filters by the whitelist like the real impl, so the
    // ViewModel-level tests assert semantics the Impl does have).
    val _portableSettings = MutableStateFlow<Map<String, Any>>(emptyMap())
    override suspend fun exportPortableSettings(): Map<String, Any> = _portableSettings.value
    override suspend fun importPortableSettings(values: Map<String, Any>) {
        _portableSettings.value = values.filterKeys { BackupSettingsKeys.isPortable(it) }
    }
}
