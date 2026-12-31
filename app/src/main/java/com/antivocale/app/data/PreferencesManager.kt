package com.antivocale.app.data

import com.antivocale.app.BuildConfig

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

interface PreferencesManager {

    val modelPath: Flow<String?>
    val keepAliveTimeout: Flow<Int>

    /** TASK-515: minutes the subtitles-or-transcribe choice waits before the
     *  timed WorkManager fallback transcribes automatically. */
    val subtitleChoiceTimeoutMinutes: Flow<Int>

    /**
     * TASK-929: the last versionCode the What's-New popup was shown (or
     * acknowledged) for; 0 = never shown. The startup probe compares it to
     * the running versionCode, and a fresh install records the running
     * version, so only an UPDATE ever pops.
     */
    val whatsNewLastShownVersion: Flow<Int>
    suspend fun saveWhatsNewLastShownVersion(versionCode: Int)
    val themePreference: Flow<String>
    /** TASK-576: app text-size step (TextScale name); SYSTEM = no extra scaling. */
    val textScalePreference: Flow<String>
    suspend fun saveTextScale(value: String)

    /**
     * TASK-1200 (TASK-1123 1/2): what a tap on the result notification
     * opens (a [com.antivocale.app.ui.ReadingMode] name). Default
     * NOTIFICATION (maintainer decision 2026-12-17: the new reading
     * surfaces are opt-in, the settings-guard philosophy; 1.19.0 shipped
     * SHEET as the default): the main-app History launch. SHEET is the
     * translucent transcript sheet over the source app.
     */
    val readingMode: Flow<String>
    suspend fun saveReadingMode(value: String)

    /** GH #43: two-pass transcription (fast streaming preview, then refine). */
    val refinementEnabled: Flow<Boolean>

    /**
     * TASK-588.1: whether the TRANSCRIPTION section's advanced card block
     * is expanded (the persisted progressive-disclosure reveal state).
     */
    val settingsTranscriptionAdvancedExpanded: Flow<Boolean>
    suspend fun saveSettingsTranscriptionAdvancedExpanded(expanded: Boolean)

    /** GH #83: post-transcription speaker labeling on the cue timeline. */
    val speakerLabelsEnabled: Flow<Boolean>
    suspend fun saveRefinementEnabled(enabled: Boolean)

    /** GH #83. */
    suspend fun saveSpeakerLabelsEnabled(enabled: Boolean)

    /**
     * TASK-1095: the diarization sensitivity step (a
     * [com.antivocale.app.transcription.diarization.SpeakerSensitivity]
     * name). BALANCED, the default, reproduces the shipped diarization
     * params exactly; the other steps map only onto the windowed pass's
     * safe knobs. The whole-file arm reads it too, but its native
     * clustering exposes no analogous knob, so there the step only reaches
     * the row's stats summary.
     */
    val speakerSensitivity: Flow<String>

    /** TASK-1095: see [speakerSensitivity]. */
    suspend fun saveSpeakerSensitivity(sensitivity: String)

    /**
     * TASK-670 (GH #83): named speaker labels gate. Voiceprints are
     * biometric-adjacent data, so the whole feature (enrollment UI, the
     * identity store, the matching pass) is OFF until the maintainer signs
     * the privacy wording; while off no surface exists and nothing reads
     * the store. Flipping this one preference is the entire switch.
     */
    val speakerIdEnabled: Flow<Boolean>

    /** TASK-670 (GH #83). */
    suspend fun saveSpeakerIdEnabled(enabled: Boolean)
    val themeMode: Flow<String>
    val transcriptionBackend: Flow<String>

    /**
     * TASK-740 (GH #127): the backend the two-pass REFINEMENT phase loads,
     * empty (blank) = inherit the active [transcriptionBackend]. Only
     * consulted when the two-pass refinement actually runs.
     */
    val refinementModelBackendId: Flow<String>
    suspend fun saveRefinementModelBackendId(backendId: String)
    /**
     * TASK-1329: the ONE dangling-pin scrub, shared by the arms that retire
     * an entry and carry it (the Models-tab delete arms, the orchestrator's
     * no-sibling heal arms and the retired-model Free arm for built-in
     * entries, plus [ExternalModelDeleter]'s external-record delete; the
     * llm lane's heal arm is the known gap, TASK-1323). A pin naming an
     * entry that just
     * became not-installed keeps resolving the two-pass accurate side to a
     * load nothing can satisfy ([DanglingBackendCleaner] nets EXTERNAL
     * pins only), so it resets when, and only when, it names THAT entry.
     * The compare and the clear ride ONE DataStore edit transform: the
     * read-then-write pair this replaced could wipe a pin the user
     * switched while the scrub ran (its read answered the retired entry,
     * its unconditional clear then erased the fresh choice), while the
     * single-actor compare either sees the switched pin and spares it or
     * the clear has already committed and cannot overwrite it. Returns
     * whether the pin was cleared ([ExternalModelDeleter] reports it in its
     * Outcome).
     */
    suspend fun clearRefinementPinIfNaming(backendId: String): Boolean
    /**
     * Saved model-path preference for a built-in sherpa-onnx catalog entry,
     * keyed by the entry id (BackendRegistry descriptors delegate to this).
     * The per-model preference keys of older app versions are read as a
     * legacy fallback until the value is re-saved.
     */
    fun sherpaModelPath(entryId: String): Flow<String?>
    // Migration-only readers (custom-transducer -> external-model, v2a Task 9): the backend
    // and its mutators are gone; CustomTransducerMigrator is the last consumer of these.
    val customTransducerModelPath: Flow<String?>
    val customTransducerModelType: Flow<String>
    /** One-shot custom-transducer -> external-model migration marker (v2a Task 9). */
    val externalMigrationDone: Flow<Boolean>
    /** TASK-401: source index for the community catalog dialog. Default = the
     *  index published in our repo; an override persists until changed back. */
    val externalCatalogUrl: Flow<String>
    suspend fun saveExternalCatalogUrl(url: String)
    /** TASK-643: reset by REMOVING the key, so the default re-resolves per build. */
    suspend fun clearExternalCatalogUrl()
    val autoCopyEnabled: Flow<Boolean>

    /**
     * TASK-1220: the global auto-copy key's EXPRESSED state. Null = the key
     * was never written (the user never touched the toggle), which the plain
     * [autoCopyEnabled] flow cannot tell from an explicit OFF because the
     * written default is false. AutoCopyPolicy's three-state decision keys on
     * exactly this distinction; both delivery lanes read the state through
     * the policy, not through this flow directly.
     */
    val autoCopyEnabledExplicit: Flow<Boolean?>

    /** TASK-1220: reset by REMOVING the key, restoring the never-touched state. */
    suspend fun clearAutoCopyEnabled()

    /**
     * TASK-1223: the retired-model notice's recorded decision ("keep" or
     * "free", values owned by [com.antivocale.app.data.catalog.RetiredModelDirs]'s
     * consumers). Null = never decided, the state the one-time notice keys on:
     * the notice posts while an artifact exists and this is null, and the
     * recorded choice anchors the never-again contract.
     */
    val retiredModelChoice: Flow<String?>
    suspend fun saveRetiredModelChoice(choice: String)

    /** TASK-1223: reset by REMOVING the key, restoring the not-decided state
     *  (the scripted restore story). */
    suspend fun clearRetiredModelChoice()

    /** TASK-647: AI-disclaimer signature applied to every exit surface (copy/share/export). */
    val signatureEnabled: Flow<Boolean>
    val signatureText: Flow<String>
    val signaturePosition: Flow<String>

    val outputFolderUri: Flow<String?>
    /** GH #92: auto-save file format, a [SubtitleFormatter.Format] name. Default TXT. */
    val transcriptExportFormat: Flow<String>
    /** GH #211: what a Markdown auto-save carries, a
     *  [com.antivocale.app.util.MarkdownExport.Content] name. Default TRANSCRIPT.
     *  Read only when the export format is MD. */
    val markdownExportContent: Flow<String>
    /**
     * GH #223 (TASK-1195): auto-save file names follow the SOURCE AUDIO's
     * own name when the log row knows it (voice-note PTT names, benchmark
     * paths). OFF (the default) keeps the legacy
     * {source}_{date}_{preview} scheme byte-for-byte: folder automations
     * may key on today's names.
     */
    val autoSaveSourceNames: Flow<Boolean>
    val vadEnabled: Flow<Boolean>

    /**
     * GH #67 (scoped): the silent-audio freezer protection, DEFAULT OFF.
     * Only users on freezer-ROMs (ColorOS-class) need it; everyone else
     * pays a clocked audio path for nothing. Opt-in by the toggle.
     */
    val freezeProtectionEnabled: Flow<Boolean>
    val vadAdvisoryDismissed: Flow<Boolean>

    /**
     * TASK-491: the first-install welcome tour has been completed (or
     * skipped). NOT version-keyed: an app update must never replay the tour;
     * it resets only by a fresh install (DataStore cleared) or the explicit
     * Settings replay row.
     */
    val onboardingCompleted: Flow<Boolean>
    val progressiveTranscription: Flow<Boolean>

    /**
     * TASK-186: early preview on pipelined runs. While on, the head of the
     * first full cap-sized chunk is transcribed first and surfaced as a
     * labeled interim that the real chunk 0 result then replaces. Opt-in:
     * the extra decode costs battery on every long clip.
     */
    val earlyPreviewEnabled: Flow<Boolean>

    /**
     * TASK-684 (GH #109): notify when runs interrupted by a process death
     * are closed at next start (the generic class: the suspended class always
     * notifies). Default on: silence here is the reported gap.
     */
    val interruptedRunNotifications: Flow<Boolean>

    /**
     * TASK-684 one-shot read for the cold-start sweep, in the
     * [getLegacyLanguagePreference] shape. The original bug this fixed was
     * a GAP in toCached (the key was missing there, so the primed cache
     * carried the default and the flow's onStart emission masked the
     * persisted value); the mapping is restored, and this direct read
     * keeps the sweep independent of cache coherence.
     */
    suspend fun getInterruptedRunNotifications(): Boolean

    val defaultPrompt: Flow<String>
    /** TASK-276 punctuation pass mode: "off" | "auto" | "always"; default "auto". */
    val punctuationMode: Flow<String>
    /** TASK-276 user override of the punctuation prompt; blank = the localized curated default. */
    val punctuationPrompt: Flow<String>
    /** TASK-858: whistle keyword biasing (newline-separated terms; "" = off). */
    val keywordBiasing: Flow<String>
    /** TASK-994 knob: the hotwords biasing strength (1.5 default; higher =
     *  more aggressive correction, may affect the rest of the transcript). */
    val biasingScore: Flow<Float>
    /** TASK-121.4 smart-summary pass toggle: attach a Gemma summary to long transcripts. Default off. */
    val summarizeEnabled: Flow<Boolean>

    /** TASK-483: editable override of the summary-pass prompt. Blank = the built-in 2-3 sentence default. */
    val summaryPrompt: Flow<String>

    /**
     * TASK-993: the summary-pass preset key ([com.antivocale.app.transcription.SummaryPreset]),
     * the single source of truth for which instruction runs. The stored
     * custom prompt stays DORMANT under a non-custom preset (switching back
     * to Custom restores it; choosing a preset never deletes user text).
     */
    val summaryPreset: Flow<String>
    val threadCount: Flow<Int>
    val inferenceProvider: Flow<String>
    val transcriptionLanguage: Flow<String>

    /**
     * TASK-685 (GH #112): the Models-tab language filter's persisted
     * selection, and the first-run favorite-seed target. Tri-state: null =
     * untouched default (the onboarding seed may fire); "" = the user
     * explicitly cleared the filter (a replayed tour must NOT re-seed); a
     * language code = the current favorite. The seed only ever fills this
     * suggestion; the decode-language preference ([transcriptionLanguage])
     * is a different key the seed never touches (TASK-457 no-pin).
     */
    val modelFilterLanguage: Flow<String?>
    val swipeActionMode: Flow<String>
    val groupLogsByConversation: Flow<Boolean>
    /** TASK-616: render the technical processing-context line on expanded entries. */
    val showTechnicalDetails: Flow<Boolean>
    val advancedSharingEnabled: Flow<Boolean>
    val showRetranscribeButton: Flow<Boolean>
    /** TASK-800: show the Share… (format picker) button on result rows. */
    val advancedShareFormats: Flow<Boolean>
    /**
     * TASK-939: the word-tap seek read-along surface on expanded History
     * rows. Off by default; while off the transcript stays plain text and
     * taps only collapse, exactly as before TASK-928.
     */
    val wordTapSeek: Flow<Boolean>
    val memoryProtection: Flow<Boolean>

    /** TASK-274: consent gate for the exported automation receivers (Tasker surface). */
    val externalAutomationEnabled: Flow<Boolean>

    /**
     * TASK-785 (GH #144): consent gate for the Open Transcribe provider
     * service. While off, the service component stays disabled (invisible
     * to client provider sweeps) and onBind refuses work.
     */
    val openTranscribeEnabled: Flow<Boolean>

    /** TASK-735: the identity listener's app-level gate; the privacy contract lives on the listener. */
    val voiceNoteIdentityEnabled: Flow<Boolean>

    /**
     * TASK-271: the voice-note detection gate (offer notifications for new
     * WhatsApp voice notes). Off by default; while off nothing is read. The
     * runtime permission is a second, independent gate (the coordinator
     * subscribes only when both hold).
     */
    val voiceNoteDetectionEnabled: Flow<Boolean>

    /**
     * WhatsApp Business support: the same gate for the WhatsApp Business
     * client, independent of [voiceNoteDetectionEnabled]. Off by default.
     * Callers that work per source go through [VoiceNoteSource]'s accessors.
     */
    val voiceNoteBusinessDetectionEnabled: Flow<Boolean>

    /**
     * TASK-966: the same gate for the generic watched-folder source
     * (a user-picked folder; Signal's Music/Signal among others),
     * independent of the two WhatsApp gates. Off by default. Callers that
     * work per source go through [VoiceNoteSource]'s accessors.
     */
    val voiceNoteWatchedDetectionEnabled: Flow<Boolean>
    suspend fun saveVoiceNoteWatchedDetectionEnabled(enabled: Boolean)

    /**
     * TASK-1187 (GH #222): only transcribe RECEIVED voice notes for this
     * client. Off by default; while off the whole incoming gate is
     * unreachable and the pipeline behaves exactly as before. The
     * watched-folder source has NO arm by design (no notification source
     * exists there; [VoiceNoteSource]'s accessor answers false for it).
     */
    val voiceNoteIncomingOnly: Flow<Boolean>
    val voiceNoteBusinessIncomingOnly: Flow<Boolean>
    suspend fun saveVoiceNoteIncomingOnly(enabled: Boolean)
    suspend fun saveVoiceNoteBusinessIncomingOnly(enabled: Boolean)

    /**
     * TASK-1187: the settings-page trace for the incoming-only gate, one
     * cumulative count per client ("how many notes has this skipped").
     * Bump-only (the watermark precedent): the skip ledger is the one
     * writer, inside its own serialized record; nothing ever sets an
     * absolute count.
     */
    val voiceNoteIncomingSkipCount: Flow<Int>
    val voiceNoteBusinessIncomingSkipCount: Flow<Int>
    suspend fun bumpVoiceNoteIncomingSkipCount()
    suspend fun bumpVoiceNoteBusinessIncomingSkipCount()

    /**
     * TASK-1187: the skip ledger's persisted JSON array (a bounded FIFO of
     * task ids the incoming-only gate skipped; see VoiceNoteSkipLedger).
     * Raw storage only: read and write go through the ledger, which owns
     * the shape and the bound.
     */
    val voiceNoteSkippedLedgerJson: Flow<String?>
    suspend fun saveVoiceNoteSkippedLedgerJson(json: String?)

    /** TASK-966: the watched-folder source's SAF tree grant URI. */
    val voiceNoteWatchedTreeUri: Flow<String?>
    suspend fun saveVoiceNoteWatchedTreeUri(uri: String?)

    /**
     * TASK-681: the LAN-offload consent gate. Off by default; while off the
     * backend has no surface anywhere and nothing leaves the device. The
     * disclosure paragraph the Settings card renders is the contract this
     * toggle gates.
     */
    val remoteOmnivoiceEnabled: Flow<Boolean>

    /** TASK-681: OmniVoice base URL as entered by the user ("" = not configured). */
    val remoteOmnivoiceEndpoint: Flow<String>

    /** TASK-681: the OMNIVOICE_API_KEY bearer for the user's own server. */
    val remoteOmnivoiceApiKey: Flow<String>

    /** TASK-681: the pass-through model name sent to the server. */
    val remoteOmnivoiceModel: Flow<String>
    suspend fun saveRemoteOmnivoiceEnabled(enabled: Boolean)

    /**
     * TASK-681: persists the config triple as ONE write (one user action,
     * one DataStore transaction; no torn endpoint-without-key state). The
     * fine-grained savers below stay for the debug SPI.
     */
    suspend fun saveRemoteOmnivoiceConfig(endpoint: String, apiKey: String, model: String)
    suspend fun saveRemoteOmnivoiceEndpoint(url: String)
    suspend fun saveRemoteOmnivoiceApiKey(key: String)
    suspend fun saveRemoteOmnivoiceModel(model: String)
    val compactResultActions: Flow<Boolean>
    /** TASK-546: show the detected-language chip on results. */
    val languageChipEnabled: Flow<Boolean>

    /**
     * TASK-1125 tranche 6: the entity-chips master switch (AC7, off by
     * default). While off, nothing in the History tab extracts entities and
     * no chip renders: the gate is the caller's, the tab never enters the
     * extraction branch at all.
     */
    val entityChipsEnabled: Flow<Boolean>
    /** See [entityChipsEnabled]. */
    suspend fun saveEntityChipsEnabled(enabled: Boolean)

    val externalModelsJson: Flow<String?>
    suspend fun saveExternalModelsJson(json: String)

    /** TASK-741: the scheduled folder watch records + snapshots, one JSON. */
    val scheduledFoldersJson: Flow<String?>
    /** Null clears the watch list (the SPI blank form lands here). */
    suspend fun saveScheduledFoldersJson(json: String?)

    /**
     * TASK-675: backend ids demoted for silent decodes (a model that loaded
     * but produced no text while speech was present, twice in one app
     * process). Auto-selection and the curated recommendation cards skip
     * these; a manual selection clears the entry. Plain set semantics: add
     * and remove are idempotent and never raise.
     */
    val demotedBackends: Flow<Set<String>>

    /** TASK-675: adds [backendId] to the demoted set (no-op when already present). */
    suspend fun markBackendDemoted(backendId: String)

    /** TASK-675: removes [backendId] from the demoted set (no-op when absent). */
    suspend fun clearDemotedBackend(backendId: String)

    /**
     * TASK-1358: the healed-path drift flag, per entry id. A load heal that
     * PERSISTS a different saved path while running on a lane with no
     * sibling stamp (a text pass: summary, punctuation, the two-pass fast
     * load; or the auto-resolution arm over a non-blank saved path) ARMS the
     * flag for that entry: the user's variant choice was overwritten and no
     * row was told. ONE-SHOT, matching the transcription-lane heal's
     * semantics (only the row the switch happened on is stamped there): the
     * entry's FIRST transcription stamps its own row switchedToSibling and
     * consumes the flag. An explicit user choice (ModelActivator) or the
     * entry's deletion clears it first. Device-bound (this install's heal
     * history): excluded from the backup archive.
     */
    val healedPathDrift: Flow<Set<String>>
    suspend fun armHealedPathDrift(entryId: String)
    suspend fun clearHealedPathDrift(entryId: String)

    /**
     * TASK-843: the whitelisted settings as raw values for the backup
     * archive (name-gated by BackupSettingsKeys; the codec derives each
     * entry's type tag from the runtime class).
     */
    suspend fun exportPortableSettings(): Map<String, Any>

    /**
     * TASK-843: restores a portable-settings payload in ONE DataStore
     * transaction; only whitelisted names are applied (a hand-edited
     * archive cannot inject device-bound keys).
     */
    suspend fun importPortableSettings(values: Map<String, Any>)

    suspend fun saveModelPath(path: String)
    suspend fun clearModelPath()
    suspend fun saveKeepAliveTimeout(minutes: Int)

    /** TASK-515: see [subtitleChoiceTimeoutMinutes]. */
    suspend fun saveSubtitleChoiceTimeoutMinutes(minutes: Int)
    suspend fun saveThemePreference(theme: String)
    suspend fun saveThemeMode(mode: String)
    suspend fun saveTranscriptionBackend(backendId: String)

    /**
     * TASK-963: the repairer's pre-cleaner selection snapshot, persisted
     * because the Recover tap can land in a LATER process than the one
     * that captured (the notification survives process death; the
     * in-memory capture does not). Blank = nothing pending. Cleared when a
     * restore consumes it or when a startup scan finds nothing dangling;
     * not backed up: a stale pending restore has no meaning on another
     * device.
     */
    val wipedRepairCapturedActive: Flow<String>
    /** TASK-973: record ids whose pinned source proved dead or unusable in
     *  a repair; the startup scan and the Recover candidates exclude them
     *  (retrying cannot help), and the failed notice offers their removal.
     *  Transient like the whole wiped-repair family: not backed up. */
    val wipedRepairDeadSources: Flow<Set<String>>
    suspend fun saveWipedRepairCapturedActive(backendId: String)
    suspend fun saveWipedRepairDeadSources(ids: Set<String>)

    /** TASK-963: the refinement-pin half of the same snapshot. */
    val wipedRepairCapturedPin: Flow<String>
    suspend fun saveWipedRepairCapturedPin(backendId: String)

    suspend fun saveSherpaModelPath(entryId: String, path: String)
    suspend fun clearSherpaModelPath(entryId: String)

    suspend fun saveExternalMigrationDone(done: Boolean)

    suspend fun saveAutoCopyEnabled(enabled: Boolean)
    suspend fun saveSignatureEnabled(enabled: Boolean)
    suspend fun saveSignatureText(text: String)
    suspend fun saveSignaturePosition(position: String)

    suspend fun saveOutputFolderUri(uri: String?)
    /** GH #92: see [transcriptExportFormat]. */
    suspend fun saveTranscriptExportFormat(format: String)
    /** GH #223 (TASK-1195): see [autoSaveSourceNames]. */
    suspend fun saveAutoSaveSourceNames(enabled: Boolean)
    /** GH #211: see [markdownExportContent]. */
    suspend fun saveMarkdownExportContent(content: String)
    suspend fun saveVadEnabled(enabled: Boolean)
    suspend fun saveFreezeProtectionEnabled(enabled: Boolean)
    suspend fun saveVadAdvisoryDismissed(dismissed: Boolean)

    /** TASK-491: marks the welcome tour done; false re-arms it. */
    suspend fun saveOnboardingCompleted(completed: Boolean)
    suspend fun saveProgressiveTranscription(enabled: Boolean)

    /** TASK-186: see [earlyPreviewEnabled]. */
    suspend fun saveEarlyPreviewEnabled(enabled: Boolean)

    /** TASK-684: see [interruptedRunNotifications]. */
    suspend fun saveInterruptedRunNotifications(enabled: Boolean)

    suspend fun saveDefaultPrompt(prompt: String)
    suspend fun savePunctuationMode(mode: String)
    suspend fun savePunctuationPrompt(prompt: String)

    /**
     * TASK-993: persists the preset key. Never touches the custom prompt:
     * user text stays dormant under a non-custom preset.
     */
    suspend fun saveSummaryPreset(preset: String)

    /**
     * TASK-993 one-shot migration (idempotent): promotes a legacy state
     * (a non-blank custom prompt with NO stored preset key) to
     * preset=custom, so the key becomes the single source of truth instead
     * of a runtime arbitration rule. Runs at startup and after a settings
     * import; a deliberate non-custom choice stores the key, which makes
     * this a no-op from then on.
     */
    suspend fun reconcileLegacySummaryPrompt()

    /** TASK-858: persists the whistle keyword-biasing terms (capped). */
    suspend fun saveKeywordBiasing(terms: String)
    suspend fun saveBiasingScore(value: Float)
    suspend fun saveSummarizeEnabled(enabled: Boolean)
    suspend fun saveSummaryPrompt(prompt: String)
    suspend fun saveThreadCount(threads: Int)
    suspend fun saveInferenceProvider(provider: String)
    suspend fun saveTranscriptionLanguage(language: String)

    /** TASK-685: see [modelFilterLanguage]. */
    suspend fun saveModelFilterLanguage(code: String)
    suspend fun saveSwipeActionMode(mode: String)
    suspend fun saveGroupLogsByConversation(enabled: Boolean)
    /** TASK-616: see [showTechnicalDetails]. */
    suspend fun saveShowTechnicalDetails(enabled: Boolean)
    suspend fun saveAdvancedSharingEnabled(enabled: Boolean)
    suspend fun saveShowRetranscribeButton(enabled: Boolean)
    suspend fun saveAdvancedShareFormats(enabled: Boolean)

    /** TASK-939: see [wordTapSeek]. */
    suspend fun saveWordTapSeek(enabled: Boolean)
    suspend fun saveMemoryProtection(enabled: Boolean)

    /** TASK-274: see [externalAutomationEnabled]. */
    suspend fun saveExternalAutomationEnabled(enabled: Boolean)

    /** TASK-785: see [openTranscribeEnabled]. */
    suspend fun saveOpenTranscribeEnabled(enabled: Boolean)

    /** TASK-735: see [voiceNoteIdentityEnabled]. */
    suspend fun saveVoiceNoteIdentityEnabled(enabled: Boolean)

    /** TASK-271: see [voiceNoteDetectionEnabled]. */
    suspend fun saveVoiceNoteDetectionEnabled(enabled: Boolean)
    val voiceNoteTreeUri: Flow<String?>
    suspend fun saveVoiceNoteTreeUri(uri: String?)

    /** WhatsApp Business support: see [voiceNoteBusinessDetectionEnabled]. */
    suspend fun saveVoiceNoteBusinessDetectionEnabled(enabled: Boolean)
    val voiceNoteBusinessTreeUri: Flow<String?>
    suspend fun saveVoiceNoteBusinessTreeUri(uri: String?)
    /**
     * TASK-778 (with the 829 option-C decision): the persisted watermark
     * for voice-note detection, "zero-padded-folder/YYYYMMDD/zero-padded-counter" of the
     * newest EMITTED note. The durable form of the detector's RAM-only
     * seen filter: what the cold-start catch-up sweep compares against so
     * notes that arrived while the process was dead are recovered instead
     * of invisible. Null until the first emission. The WhatsApp entry
     * (this one) keeps its original store key.
     */
    val voiceNoteWatermark: Flow<String?>

    /** TASK-891: the Business client's own watermark (independent counter tree). */
    val voiceNoteBusinessWatermark: Flow<String?>

    /**
     * TASK-1047: the watched-folder source's own watermark (the epoch-millis
     * string of the newest EMITTED note's mtime; monotonic as a same-length
     * numeric string). The recovery sweep for that source is UNKEYED by name
     * and keys on this instead.
     */
    val voiceNoteWatchedWatermark: Flow<String?>

    /**
     * TASK-778: advances [voiceNoteWatermark] monotonically (a candidate
     * at or below the stored value is a no-op). The compare lives inside
     * the store's edit so concurrent emissions cannot regress the
     * watermark, which is why there is no plain setter: nothing but the
     * detector writes this key.
     */
    suspend fun bumpVoiceNoteWatermark(candidate: String)

    /** TASK-891: the Business twin of [bumpVoiceNoteWatermark]. */
    suspend fun bumpVoiceNoteBusinessWatermark(candidate: String)

    /**
     * TASK-778: clears [voiceNoteWatermark]. Called when the detector
     * observes the WhatsApp counter space regressed (reinstall/clear-data
     * rebuilding the tree from low counters), where a stale watermark
     * would silently suppress every future recovery.
     */
    suspend fun resetVoiceNoteWatermark()
    /** TASK-1047: advances [voiceNoteWatchedWatermark] monotonically. */
    suspend fun bumpVoiceNoteWatchedWatermark(candidate: String)

    /** TASK-1047: clears [voiceNoteWatchedWatermark]. */
    suspend fun resetVoiceNoteWatchedWatermark()

    /** TASK-891: the Business twin of [resetVoiceNoteWatermark]. */
    suspend fun resetVoiceNoteBusinessWatermark()

    suspend fun saveCompactResultActions(enabled: Boolean)
    suspend fun saveLanguageChipEnabled(enabled: Boolean)

    suspend fun saveBenchmarkResult(modelId: String, jsonResult: String)
    fun getBenchmarkResult(modelId: String): Flow<String?>
    fun getAllBenchmarkResults(): Flow<Map<String, String>>
    suspend fun clearBenchmarkResult(modelId: String)
    suspend fun clearAllBenchmarkResults()

    /**
     * TASK-575 / GH #106: measured per-model load footprints (model key ->
     * record). The load pre-flight prefers these over the disk-size estimate
     * once a model has run on this device.
     */
    val measuredModelMemory: Flow<Map<String, com.antivocale.app.transcription.MeasuredModelMemory.Record>>

    /**
     * Merges one load sample into the record for [key] INSIDE the storage
     * transaction (read-modify-write races would silently lose the max;
     * review F5). No-op when the sample proves nothing (warm no-op load).
     */
    suspend fun mergeMeasuredModelMemorySample(
        key: String,
        loadDeltaBytes: Long,
        modelSizeBytes: Long,
    )

    /** Drops records whose key is not in [validKeys] (dead model dirs; review F3). */
    suspend fun pruneMeasuredModelMemory(validKeys: Set<String>)

    suspend fun getLegacyLanguagePreference(): String

    /** Read-only legacy since TASK-1133 (no writer remains): honored only
     *  for a seed armed by a pre-store build; fresh seeds live in the
     *  transcript-parts store. */
    val partialTranscriptionText: Flow<String?>
    val partialTranscriptionTimestamp: Flow<Long?>

    /**
     * TASK-640: the backend id whose native load is in flight. Set before the
     * recognizer construction, cleared when it returns; a native death leaves
     * it set, and the next launch quarantines the model (external ids) instead
     * of walking into the same crash again.
     */
    val pendingBackendLoad: Flow<String?>
    suspend fun savePendingBackendLoad(backendId: String?)
    suspend fun clearPartialTranscriptionState()

    /**
     * TASK-1133: the seed's timestamp-only refresh (the seed TEXT lives in
     * the transcript-parts store; see the text flow's legacy note above).
     * A tiny edit: the live-run freshness contract (the 15s staleness
     * gate) keeps its 5s cadence without rewriting a multi-MB preferences
     * file.
     */
    suspend fun refreshPartialTranscriptionTimestamp()

    companion object {
        const val DEFAULT_KEEP_ALIVE_TIMEOUT = 5
        /** TASK-515: the stored default; the dropdown's offered set is
         *  presentation data and lives on SettingsViewModel. */
        const val DEFAULT_SUBTITLE_CHOICE_TIMEOUT_MINUTES = 5

        /** TASK-929: 0 = the What's-New popup has never fired. */
        const val DEFAULT_WHATS_NEW_LAST_SHOWN_VERSION = 0
        // TASK-102 (device-measured 2026-09-30, RMX3853, parakeet
        // smoothquant, 90s clip - ONE backend, ONE phone): 4 threads was
        // fastest (164 ms/s audio) vs 6 (170, the old cores-2 default on
        // this 8-core device) and 8 (196: contention makes 8 as slow as 2).
        // The cap at 4 rests on that measurement plus the research consensus
        // for sherpa-onnx mobile; the OTHER consumers of this preference
        // (Whisper, streaming Nemotron, VAD, diarizer) were NOT measured -
        // revisit per-backend if a backend ever shows different scaling.
        // cores-2 below 6 cores stays: small devices keep 2 cores reserved
        // for the system/UI on purpose.
        val DEFAULT_THREAD_COUNT = defaultThreadCount(Runtime.getRuntime().availableProcessors())

        /** cores-2 clamped to [2, 4]; internal for exact host-independent tests. */
        internal fun defaultThreadCount(processors: Int): Int = (processors - 2).coerceIn(2, 4)
        const val DEFAULT_AUTO_COPY_ENABLED = false
        /** TASK-647: blank text = use the localized default at assembly time. */
        const val DEFAULT_SIGNATURE_ENABLED = false
        const val DEFAULT_SIGNATURE_TEXT = ""
        const val DEFAULT_SIGNATURE_POSITION = "append"
        val SIGNATURE_POSITIONS = listOf("prepend", "append")

        /** GH #92: plain .txt is the default; timed formats are strictly opt-in. */
        const val DEFAULT_TRANSCRIPT_EXPORT_FORMAT = "TXT"
        /** GH #223 (TASK-1195): the source-audio naming is opt-in; see [autoSaveSourceNames]. */
        const val DEFAULT_AUTO_SAVE_SOURCE_NAMES = false
        /** GH #211: the .md body keeps the .txt behavior until the user chooses otherwise. */
        const val DEFAULT_MARKDOWN_EXPORT_CONTENT = "TRANSCRIPT"
        const val DEFAULT_VAD_ENABLED = false
        /** GH #67: opt-in; see [freezeProtectionEnabled]. */
        const val DEFAULT_FREEZE_PROTECTION_ENABLED = false
        const val DEFAULT_PROGRESSIVE_TRANSCRIPTION = true
        /** TASK-186: the extra head decode is opt-in. */
        const val DEFAULT_EARLY_PREVIEW = false
        /** TASK-684: on by default (the honest-failure principle). */
        const val DEFAULT_INTERRUPTED_RUN_NOTIFICATIONS = true

        const val DEFAULT_PROMPT_VALUE = ""

        /**
         * Character cap shared by every prompt editor and saver (TASK-485:
         * the 500 literal had drifted across 7 unlinked take() sites).
         */
        const val DEFAULT_BIASING_SCORE = 1.5f
        const val MIN_BIASING_SCORE = 1.5f
        const val MAX_BIASING_SCORE = 5.0f
        const val PROMPT_CAP = 500
        /** TASK-276: the AUTO mode trusts the per-model punctuatesOutput flag. */
        const val DEFAULT_PUNCTUATION_MODE = "auto"
        /** TASK-121.4: opt-in; a second inference per long transcript must be a choice. */
        const val DEFAULT_SUMMARIZE_ENABLED = false

        /** TASK-993: the untouched preset key (the built-in recap). */
        const val DEFAULT_SUMMARY_PRESET = "summary"
        const val DEFAULT_THEME = "DEFAULT"
        const val DEFAULT_THEME_MODE = "SYSTEM"
        const val DEFAULT_TEXT_SCALE = "SYSTEM"
        /** TASK-1200: the in-place reading sheet is the shipped default. */
        const val DEFAULT_READING_MODE = "NOTIFICATION"
        const val DEFAULT_TRANSCRIPTION_BACKEND = "sherpa-onnx"

        // Backend id for user-imported sherpa-onnx transducer models (Strada B sideload).
        // Default model architecture type for custom imports. Covers GigaAM-ru and Parakeet.
        // A wrong modelType causes an uncatchable native exit(255); user can change it in the import UI.
        const val DEFAULT_CUSTOM_TRANSDUCER_MODEL_TYPE = "nemo_transducer"
        const val DEFAULT_LANGUAGE = "system"
        /**
         * The untouched default. TASK-457 removed the app-locale pinning it used
         * to carry: "system" now resolves exactly like "auto" (model-side
         * detection), and survives only as the stored default so existing
         * installs keep resolving without a preference migration; see
         * TranscriptionLanguagePolicy.
         */
        const val DEFAULT_TRANSCRIPTION_LANGUAGE = "system"
        const val DEFAULT_SWIPE_ACTION_MODE = "REVEAL"

        /** The Logs swipe dropdown's exact option set (SettingsTab + the test SPI both pin to this). */
        val SWIPE_ACTION_MODES = com.antivocale.app.ui.tabs.SwipeActionMode.NAMES
        const val DEFAULT_INFERENCE_PROVIDER = "auto"
        const val DEFAULT_GROUP_LOGS_BY_CONVERSATION = true
        /** TASK-616: the technical line is diagnostic detail; hidden unless asked for. */
        const val DEFAULT_SHOW_TECHNICAL_DETAILS = false
        const val DEFAULT_ADVANCED_SHARING_ENABLED = false
        const val DEFAULT_SHOW_RETRANSCRIBE_BUTTON = true
        /** TASK-939: the word-tap seek surface ships off; users opt in. */
        const val DEFAULT_WORD_TAP_SEEK = false
        /** TASK-800 (GH #128 pt 3): the advanced Share… format picker on
         *  the result row. TASK-990: ON by default (a Play reviewer could
         *  not find .srt; the toggle was a discoverability wall). Existing
         *  users who explicitly turned it OFF keep their choice (DataStore). */
        const val DEFAULT_ADVANCED_SHARE_FORMATS = true
        /** TASK-631: protection is opt-in; by default the app never refuses a load on its own. */
        const val DEFAULT_MEMORY_PROTECTION = false
        /** TASK-274: the automation receivers are opt-in; off, they answer with the error
         *  naming this setting instead of running the request. */
        const val DEFAULT_EXTERNAL_AUTOMATION_ENABLED = false

        /** TASK-735: the identity listener ships off; both gates must be on. */
        const val DEFAULT_VOICE_NOTE_IDENTITY_ENABLED = false
        /** TASK-785: the Open Transcribe provider ships off; on, it is an
         *  experimental external surface for contract clients. */
        const val DEFAULT_OPEN_TRANSCRIBE_ENABLED = false

        /** TASK-271: detection ships off; the runtime permission is the second gate. */
        const val DEFAULT_VOICE_NOTE_DETECTION_ENABLED = false
        /** TASK-1187: the received-only gate ships off; off means zero pipeline change. */
        const val DEFAULT_VOICE_NOTE_INCOMING_ONLY = false
        /** TASK-681: LAN offload is opt-in; off, no audio ever leaves the device. */
        const val DEFAULT_REMOTE_OMNIVOICE_ENABLED = false
        /** TASK-670: speaker identities are off until the maintainer signs the
         *  privacy wording; the flag is the whole switch. */
        const val DEFAULT_SPEAKER_ID_ENABLED = false
        /** TASK-1095: the sensitivity step's stored default (BALANCED = the
         *  shipped diarization params, by construction). */
        const val DEFAULT_SPEAKER_SENSITIVITY =
            com.antivocale.app.transcription.diarization.SpeakerSensitivity.DEFAULT_NAME
        const val DEFAULT_REMOTE_OMNIVOICE_ENDPOINT = ""
        const val DEFAULT_REMOTE_OMNIVOICE_API_KEY = ""
        /** One source with the backend's own default (the field the server resolves). */
        const val DEFAULT_REMOTE_OMNIVOICE_MODEL =
            com.antivocale.app.transcription.RemoteOmnivoiceBackend.DEFAULT_MODEL
        const val DEFAULT_COMPACT_RESULT_ACTIONS = true
        /** TASK-546: the chip mitigates invisible wrong-language detection; on by default. */
        const val DEFAULT_LANGUAGE_CHIP_ENABLED = true

        /** TASK-1125 tranche 6: the entity-chips master switch, OFF by default (the maintainer decision). */
        const val DEFAULT_ENTITY_CHIPS_ENABLED = false

        /**
         * The maintained community index, published from this repo.
         * TASK-643: version-scoped (index-<versionName>.json, derived by
         * gradle from the release bump). Apps <=1.13.x keep reading the
         * unsuffixed index.json, which is frozen: new entries land only in
         * the newest version's file, so an entry never reaches an app older
         * than the modelType it requires.
         */
        val DEFAULT_EXTERNAL_CATALOG_URL: String get() = BuildConfig.CATALOG_INDEX_URL
    }
}
