package com.antivocale.app.ui

import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import com.antivocale.app.BuildConfig

/**
 * TASK-1159: the uiautomator tag formats, one home for the literals the
 * testTag call sites and [TestTagContractTest] share. %s is the row's
 * taskId (History) or the entry id + variant name (Models) or a
 * [com.antivocale.app.transcription.diarization.SpeakerSensitivity] name
 * (the sensitivity chips). The full presence conditions live on
 * LogEntryItem's KDoc; the tag is the automation contract, rename only
 * with a deprecation note in TASK-1159.
 */
object TestTags {
    const val HISTORY_ROW = "history_row_%s"
    const val HISTORY_TRANSCRIPT = "history_transcript_%s"
    const val HISTORY_SUMMARY = "history_summary_%s"
    const val HISTORY_PLAYBACK = "history_playback_%s"
    const val HISTORY_SKIP = "history_skip_%s"
    const val HISTORY_SPEED = "history_speed_%s"
    const val HISTORY_SEARCH_FIELD = "history_search_field"
    const val HISTORY_EMPTY_STATE = "history_empty_state"
    const val MODEL_CARD = "model_card_%s_%s"
    const val MODEL_RECOVERY_BANNER = "model_recovery_banner"

    /**
     * TASK-1159 slice C: the dialog roots; each root carries its own
     * resource-id flag through [dialogRootTag], which owns the why.
     */
    const val DIALOG_LONG_AUDIO_WARNING = "dialog_long_audio_warning"
    const val DIALOG_DUPLICATE_FOUND = "dialog_duplicate_found"

    /** The Models-tab delete confirm, delete arm (delete + cancel). */
    const val DIALOG_DELETE_CONFIRM = "dialog_delete_confirm"

    /** The same dialog's hard-block arm: transcription active on the
     *  entry owning the deleting model (single Understood, no delete). */
    const val DIALOG_DELETE_BLOCKED = "dialog_delete_blocked"

    /** The History clear-all confirm. */
    const val DIALOG_CLEAR_HISTORY = "dialog_clear_history"

    /** The advanced share-format picker on an expanded row. */
    const val DIALOG_SHARE_FORMAT = "dialog_share_format"

    /** The voices re-run count picker. */
    const val DIALOG_VOICES = "dialog_voices"

    /**
     * TASK-1159 slice C: the tap anchors that open or act for the
     * surfaces above. They compose under the MainActivity root, whose
     * resource-id flag already covers them, so a plain testTag suffices.
     * The two row chips carry the row's taskId like the row blocks do.
     */
    const val HISTORY_VOICES_CHIP = "history_voices_chip_%s"
    const val HISTORY_IDENTIFY_SPEAKERS = "history_identify_speakers_%s"
    const val SPEAKER_SENSITIVITY_CHIP = "speaker_sensitivity_%s"

    /** TASK-1125 tranche 6: the entity chips (the row's taskId, then the
     *  chip's zero-based visible index, "+N" included). */
    const val HISTORY_ENTITY_CHIP = "history_entity_chip_%s_%d"

    /**
     * TASK-1159 slice E: the onboarding tour's card and its controls. The
     * tour step lives in composable-local state (MainScreen), so no op can
     * advance it; the tags are the scripted surface, and %s is the step's
     * reveal key minus [TOUR_KEY_PREFIX] (welcome, models_tab, history_tab,
     * browse_fab, reading_mode), so the tag vocabulary and the Reveal keys
     * cannot drift apart.
     */
    const val TOUR_CARD = "tour_card_%s"
    const val TOUR_NEXT = "tour_next_%s"
    const val TOUR_SKIP = "tour_skip_%s"

    /** Every [com.antivocale.app.ui.onboarding.TourStep] reveal key starts
     *  with this; the tour tags keep the suffix alone. */
    internal const val TOUR_KEY_PREFIX = "tour_"

    /** The formatted history tag for [taskId]. */
    fun historyRow(taskId: String) = HISTORY_ROW.format(taskId)
    fun historyTranscript(taskId: String) = HISTORY_TRANSCRIPT.format(taskId)
    fun historySummary(taskId: String) = HISTORY_SUMMARY.format(taskId)
    fun historyPlayback(taskId: String) = HISTORY_PLAYBACK.format(taskId)
    fun historySkip(taskId: String) = HISTORY_SKIP.format(taskId)
    fun historySpeed(taskId: String) = HISTORY_SPEED.format(taskId)
    fun modelCard(entryId: String, variantName: String) = MODEL_CARD.format(entryId, variantName)
    fun historyVoicesChip(taskId: String) = HISTORY_VOICES_CHIP.format(taskId)
    fun historyIdentifySpeakers(taskId: String) = HISTORY_IDENTIFY_SPEAKERS.format(taskId)
    fun historyEntityChip(taskId: String, index: Int) = HISTORY_ENTITY_CHIP.format(taskId, index)
    fun speakerSensitivityChip(stepName: String) = SPEAKER_SENSITIVITY_CHIP.format(stepName)

    /** The formatted tour tags for [stepKey], a TourStep reveal key. */
    fun tourCard(stepKey: String) = TOUR_CARD.format(stepKey.removePrefix(TOUR_KEY_PREFIX))
    fun tourNext(stepKey: String) = TOUR_NEXT.format(stepKey.removePrefix(TOUR_KEY_PREFIX))
    fun tourSkip(stepKey: String) = TOUR_SKIP.format(stepKey.removePrefix(TOUR_KEY_PREFIX))

    /**
     * TASK-1159 slice C: the dialog-root tag. Dialog windows compose their
     * own semantics roots, so the MainActivity root's testTagsAsResourceId
     * flag never reaches a dialog; the root carries the flag beside its
     * own tag, which also resolves the tags of any future tagged child
     * inside the dialog. The whole modifier is debug-gated, the
     * MainActivity convention: release composes no empty config node.
     */
    fun dialogRootTag(tag: String): Modifier = if (BuildConfig.DEBUG) {
        Modifier.semantics { testTagsAsResourceId = true }.testTag(tag)
    } else {
        Modifier
    }
}
