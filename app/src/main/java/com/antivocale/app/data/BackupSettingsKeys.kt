package com.antivocale.app.data

/**
 * TASK-843: the portable-settings whitelist for the backup archive (GH #158).
 * Safe by default: a DataStore key NOT listed here never leaves the device,
 * so every future preference key forces a conscious classification (the
 * ReservedNotificationIdContractTest pattern, applied to privacy instead of
 * notification ids).
 *
 * Classes deliberately EXCLUDED (evaluator classification, 2026-10-14):
 * - device-bound: output_folder_uri, voice_note_tree_uri,
 *   voice_note_business_tree_uri and voice_note_watched_tree_uri (persisted
 *   SAF grants are per-install and arrive dead), voice_note_watermark and
 *   voice_note_business_watermark (each names THIS install's note
 *   history for its client; restored elsewhere it would
 *   wrongly suppress that install's catch-up), the TASK-1187 skip counters
 *   and skip ledger (this install's received-only trace and dedup state,
 *   the same watermark class), scheduled_folders_json (carries
 *   a device-derived file-snapshot dedup memory), external_models_json
 *   (references this device's sandbox dirs; models travel via the bundle),
 *   all *_model_path keys, measured_model_memory and demoted_backends
 *   (device-derived), healed_path_drift (the TASK-1358 one-shot drift flag:
 *   this install's heal history, meaningless on another device),
 *   inference_provider (NNAPI is device-dependent,
 *   issue #26 crash class), partial_transcription_* and pending_backend_load
 *   (transient), external_migration_done and custom_transducer_* (migration
 *   markers), remote_omnivoice_* (endpoint + BEARER API KEY: the #1 leak
 *   risk).
 *
 * Name-gated only: the value TYPES ride the runtime classes (the codec tags
 * them b/i/s at export and reconstructs them at import), so a mistyped
 * classification cannot corrupt a restore. /simplify 2026-10-15 verified
 * every entry against the real key declarations.
 */
object BackupSettingsKeys {

    private val BOOLEAN = setOf(
        "advanced_share_formats",
        // GH #223 (TASK-1195): a naming-behavior choice, portable like the
        // export-format key next to it in the STRING set.
        "auto_save_source_names",
        "advanced_sharing_enabled",
        "benchmark_results",
        "external_catalog_url",
        "auto_copy_enabled",
        "compact_result_actions",
        "early_preview_enabled",
        // TASK-1125 tranche 6: the entity-chips master switch, a portable
        // user choice like every other boolean gate here.
        "entity_chips_enabled",
        "external_automation_enabled",
        "group_logs_by_conversation",
        "interrupted_run_notifications",
        "language_chip_enabled",
        "memory_protection",
        "onboarding_completed",
        "refinement_model_backend_id",
        "remote_omnivoice_enabled",
        "open_transcribe_enabled",
        "progressive_transcription",
        "refinement_enabled",
        "settings_transcription_advanced_expanded",
        "show_retranscribe_button",
        "show_technical_details",
        "signature_enabled",
        "speaker_id_enabled",
        "speaker_labels_enabled",
        "summarize_enabled",
        "freeze_protection_enabled",
        "vad_advisory_dismissed",
        "vad_enabled",
        "voice_note_business_detection_enabled",
        "voice_note_detection_enabled",
        "voice_note_identity_enabled",
        "voice_note_watched_detection_enabled",
        // TASK-1187: the received-only gates are user preferences (the
        // skip counters and the skip ledger stay device-bound: this
        // install's trace and dedup state, the watermark class).
        "voice_note_incoming_only",
        "voice_note_business_incoming_only",
        "word_tap_seek",
    )

    private val STRING = setOf(
        "default_prompt",
        "language_preference",
        "model_filter_language",
        "punctuation_mode",
        // TASK-1200: the reading-mode preference rides with its UI family.
        "reading_mode",
        "keyword_biasing",
        "punctuation_prompt",
        "signature_position",
        "signature_text",
        "summary_prompt",
        // TASK-993: rides with its prompt (both shape the summary pass).
        "summary_preset",
        // TASK-1095: rides with its speaker family (labels + identities).
        "speaker_sensitivity",
        "swipe_action_mode",
        "theme_mode",
        "theme_preference",
        "transcript_export_format",
        /** GH #211: the Markdown content choice is a user preference: portable. */
        "markdown_export_content",
        "transcription_backend",
        "transcription_language",
    )

    private val INT = setOf(
        "keep_alive_timeout_v2",
        "subtitle_choice_timeout",
        "text_scale",
        "thread_count",
    )

    val PORTABLE: Set<String> = BOOLEAN + STRING + INT

    fun isPortable(name: String): Boolean = PORTABLE.contains(name)
}
