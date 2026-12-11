package com.antivocale.app.ui

/**
 * TASK-1159: the uiautomator tag formats, one home for the literals the
 * testTag call sites and [TestTagContractTest] share. %s is the row's
 * taskId (History) or the entry id + variant name (Models). The full
 * presence conditions live on LogEntryItem's KDoc; the tag is the
 * automation contract, rename only with a deprecation note in TASK-1159.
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

    /** The formatted history tag for [taskId]. */
    fun historyRow(taskId: String) = HISTORY_ROW.format(taskId)
    fun historyTranscript(taskId: String) = HISTORY_TRANSCRIPT.format(taskId)
    fun historySummary(taskId: String) = HISTORY_SUMMARY.format(taskId)
    fun historyPlayback(taskId: String) = HISTORY_PLAYBACK.format(taskId)
    fun historySkip(taskId: String) = HISTORY_SKIP.format(taskId)
    fun historySpeed(taskId: String) = HISTORY_SPEED.format(taskId)
    fun modelCard(entryId: String, variantName: String) = MODEL_CARD.format(entryId, variantName)
}
