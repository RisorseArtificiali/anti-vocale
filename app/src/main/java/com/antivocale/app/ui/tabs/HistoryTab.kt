package com.antivocale.app.ui.tabs

import com.antivocale.app.service.ResultNotificationFactory
import com.antivocale.app.util.launchDocumentPick
import com.antivocale.app.ui.TestTags
import com.antivocale.app.ui.components.TranscriptWordTaps
import com.antivocale.app.ui.components.VariantSwitchedNote
import com.antivocale.app.ui.components.EngineFallbackNote
import com.antivocale.app.util.SubtitleFormatter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import com.antivocale.app.entities.EntityChipFormatter
import com.antivocale.app.entities.EntityType
import com.antivocale.app.entities.ExtractedEntity
import com.antivocale.app.util.EntityActionLauncher
import java.time.ZoneId
import java.util.Locale
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.*
import androidx.compose.material3.CardDefaults
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.antivocale.app.MainActivity
import com.antivocale.app.R
import com.antivocale.app.ui.onboarding.tourRevealable
import com.antivocale.app.transcription.DualRefinementPolicy
import com.antivocale.app.transcription.SummaryPolicy
import com.antivocale.app.transcription.TranscriptionLanguagePolicy
import com.antivocale.app.transcription.diarization.SpeakerTimeline
import com.antivocale.app.data.local.FailureContextJson
import com.antivocale.app.data.local.ProcessingContextConverter
import com.antivocale.app.util.AppInfoUtils
import com.antivocale.app.util.AudioDurationFormat
import com.antivocale.app.util.ClipboardWriter
import com.antivocale.app.util.DecodedOfTotalFormat
import com.antivocale.app.util.SharedAudioHandler
import com.antivocale.app.util.TranscriptLanguageHeuristic
import com.antivocale.app.util.formatProcessingTime
import com.antivocale.app.data.PreferencesManager
import androidx.compose.animation.Crossfade
import com.antivocale.app.ui.components.SkeletonTranscriptionCard
import com.antivocale.app.ui.components.PlaybackCueGaps
import com.antivocale.app.ui.components.ResultPlaybackController
import com.antivocale.app.ui.components.playbackFileExists
import com.antivocale.app.ui.components.rememberResultPlayback
import com.antivocale.app.ui.components.languageOptionLabel
import com.antivocale.app.ui.components.transcriptionSentinelLabels
import com.antivocale.app.ui.components.transcriptionPickerFor
import com.antivocale.app.util.LocaleManager
import com.antivocale.app.ui.components.SkeletonTranscriptionPreview
import com.antivocale.app.ui.components.SwipeAction
import com.antivocale.app.ui.components.VadAdvisoryCard
import com.antivocale.app.ui.components.SwipeToRevealBox
import com.antivocale.app.ui.components.rememberSwipeToRevealState
import com.antivocale.app.util.ToastCompat
import com.antivocale.app.util.FeedbackHelper
import com.antivocale.app.util.LanguageNames
import com.antivocale.app.ui.viewmodel.LogEntry
import com.antivocale.app.ui.onboarding.TourStep
import com.antivocale.app.ui.components.CappedTranscriptText
import com.antivocale.app.ui.components.highlightText
import com.antivocale.app.data.local.HistoryRecoveryLedger
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.saveable.rememberSaveable
import com.antivocale.app.ui.viewmodel.LogsViewModel
import androidx.compose.runtime.produceState
import com.antivocale.app.ui.dialogs.LongAudioWarningDialog
import com.antivocale.app.ui.dialogs.RetranscribeDialog
import androidx.hilt.navigation.compose.hiltViewModel
import java.text.SimpleDateFormat
import java.util.*

/**
 * TASK-737: the sender sub-group inside a conversation section. Rows the
 * notification-identity cache matched at share time (TASK-736) nest under
 * their sender; everything else stays directly under the app section, so
 * pre-v13 rows and unmatched shares never meet an "Unknown" bucket.
 */
internal data class SenderGroup(
    val senderName: String,
    val logs: List<LogEntry>
)

internal data class ConversationGroup(
    val packageName: String?,
    val appName: String,
    override val logs: List<LogEntry>,
    // Sender sub-groups (newest-first by their newest row) plus the rows
    // with no sender label (which render directly under the section).
    // Both are explicit on purpose: a defaulted unlabeledLogs == logs with
    // non-empty senderGroups would render every labeled row twice, silently.
    // The builder owns the invariant; the require turns a violation (a
    // partition that drops or doubles rows) into a crash at construction
    // instead of an invisible count/render mismatch (737 review F4).
    val senderGroups: List<SenderGroup>,
    val unlabeledLogs: List<LogEntry>
) : LogGroup {
    init {
        require(logs.size == senderGroups.sumOf { it.logs.size } + unlabeledLogs.size) {
            "partition mismatch: logs=${logs.size} vs senders=${senderGroups.sumOf { it.logs.size }} + unlabeled=${unlabeledLogs.size}"
        }
    }
}

/**
 * TASK-737 review F1: within a section, whichever block holds the NEWEST
 * row renders first, so a fresh unlabeled share never lands below older
 * sender groups. With no unlabeled rows the senders lead (the messaging
 * feel); with no labeled rows the single block's order is irrelevant.
 * TASK-750: [buildHistoryRows] is the single consumer now, so render and
 * index math agree by construction, not by discipline.
 */
private fun unlabeledBlockFirst(group: ConversationGroup): Boolean {
    // Order-independent (737 review: deriving "newest" from list positions
    // silently assumed the builder's sorts; maxOf drops the assumption).
    val newestSender = group.senderGroups.maxOfOrNull { sg ->
        sg.logs.maxOfOrNull { it.timestamp } ?: Long.MIN_VALUE
    } ?: Long.MIN_VALUE
    val newestUnlabeled = group.unlabeledLogs.maxOfOrNull { it.timestamp } ?: Long.MIN_VALUE
    return newestUnlabeled > newestSender
}

/**
 * TASK-750 (737 review F3): the flat render model. One ordered list of
 * everything the LazyColumn shows (the advisory, section and sender
 * headers, and the log rows), built by ONE walk of the groups; the render
 * loop maps rows to composables and the scroll math maps task ids to row
 * positions over the SAME list, so a structural change cannot land in one
 * and silently miss the other (the drift class that fixed item counts and
 * duplicated block-order walks used to keep alive).
 */
internal sealed interface HistoryRow {
    /** The LazyColumn item key (stable across recompositions). */
    val key: String

    /** The pinned advisory card; always row 0 (the old FIXED_ITEMS_ABOVE_GROUPS
     *  pin lived only in the index math and drifted invisibly). */
    data object AdvisoryRow : HistoryRow {
        override val key = "vad_advisory"
    }

    data class ConversationHeaderRow(
        val group: ConversationGroup,
        val groupKey: String,
    ) : HistoryRow {
        override val key = "conv_$groupKey"
    }

    data class SenderHeaderRow(
        val groupKey: String,
        val sender: SenderGroup,
        // The expansion-set key, stored so consumers read the model instead
        // of re-deriving the formula (750 simplify: one derivation site).
        val senderKey: String = senderGroupKey(groupKey, sender.senderName),
        // TASK-898: precomputed so the header composable does not rescan
        // the group's rows per composition.
        val newestTimestamp: Long = sender.logs.maxOf { it.timestamp },
    ) : HistoryRow {
        override val key = "sender_$senderKey"
    }

    data class DateHeaderRow(val label: String, val count: Int) : HistoryRow {
        override val key = "header_$label"
    }

    data class LogRow(val entry: LogEntry) : HistoryRow {
        override val key = entry.id.toString()
    }
}

/**
 * The one walk: expands the groups into rows in exact visual order, honoring
 * both collapsible dimensions (the conversation sections and the sender
 * sub-sections; collapsed bodies contribute their HEADER only, never rows).
 */
internal fun buildHistoryRows(
    groups: List<LogGroup>,
    isSectionExpanded: (String) -> Boolean = { true },
    isSenderExpanded: (String) -> Boolean = { true },
): List<HistoryRow> = buildList {
    add(HistoryRow.AdvisoryRow)
    for (group in groups) {
        when (group) {
            is ConversationGroup -> {
                val groupKey = conversationGroupKey(group.packageName)
                add(HistoryRow.ConversationHeaderRow(group, groupKey))
                if (!isSectionExpanded(groupKey)) continue
                val emitUnlabeled = {
                    group.unlabeledLogs.forEach { add(HistoryRow.LogRow(it)) }
                }
                val emitSenders = {
                    for (sender in group.senderGroups) {
                        val senderRow = HistoryRow.SenderHeaderRow(groupKey, sender)
                        add(senderRow)
                        if (isSenderExpanded(senderRow.senderKey)) {
                            sender.logs.forEach { add(HistoryRow.LogRow(it)) }
                        }
                    }
                }
                if (unlabeledBlockFirst(group)) {
                    emitUnlabeled()
                    emitSenders()
                } else {
                    emitSenders()
                    emitUnlabeled()
                }
            }
            is DateGroup -> {
                add(HistoryRow.DateHeaderRow(group.label, group.logs.size))
                group.logs.forEach { add(HistoryRow.LogRow(it)) }
            }
        }
    }
}

/**
 * The expansion-set key for a conversation section (rows with no source app
 * share the unknown bucket). One named derivation for the builder, the
 * highlight auto-expand, and any future writer, the senderGroupKey pattern.
 */
internal fun conversationGroupKey(packageName: String?): String =
    packageName ?: UNKNOWN_GROUP_KEY

/**
 * The one mode switch (750 altitude): which grouping feeds the flat model.
 * Conversation mode falls back to dates when it yields nothing, so the
 * composition and the highlight path cannot disagree on the fallback.
 */
internal fun historyGroupsFor(
    logs: List<LogEntry>,
    groupByConversation: Boolean,
    context: Context,
): List<LogGroup> {
    if (!groupByConversation) return groupLogsByDate(logs, context)
    val conversation = groupLogsByConversation(logs, context)
    return if (conversation.isNotEmpty()) conversation else groupLogsByDate(logs, context)
}

/** Sealed (750 altitude): the builder's when is exhaustive and a third
 *  grouping cannot be added without touching it (the old open interface
 *  forced a silent fallback projection of the header fact). */
internal sealed interface LogGroup {
    val logs: List<LogEntry>
}


/**
 * TASK-374: opens the feedback email pre-filled with this entry's facts and a
 * TRUNCATED excerpt (the user reviews/edits before sending; full transcripts
 * are never auto-attached).
 */
private fun reportTranscription(context: Context, log: LogEntry) {
    FeedbackHelper.sendOrCopy(
        context,
        FeedbackHelper.transcriptFeedbackSubject(log.taskId),
        FeedbackHelper.buildTranscriptFeedbackBody(
            FeedbackHelper.TranscriptFacts(
                taskId = log.taskId,
                modelName = log.modelName ?: "-",
                audioDurationSeconds = log.audioDurationSeconds,
                // TASK-568: durationMs on ERROR rows is decoded-at-failure
                // audio, not processing time; the email field keeps its meaning.
                processingTimeMs = if (log.status == LogEntry.Status.SUCCESS) log.durationMs else 0L,
                status = log.status.name,
                excerpt = log.result,
                errorMessage = log.errorMessage,
                failureDiagnostics = FailureContextJson.render(
                    FailureContextJson.fromJson(log.failureContext)),
                appVersion = FeedbackHelper.currentVersionName(context),
                deviceModel = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim(),
                processingLine = ProcessingContextConverter.render(
                    ProcessingContextConverter.fromJson(log.processingContext)),
                isPartial = log.isPartial,
                failedChunkCount = log.failedChunkCount,
                languageLine = listOfNotNull(
                    log.detectedLanguage?.let { "detected=$it" },
                    log.languagePin?.takeIf { it.isNotBlank() }?.let { "pin=$it" }
                ).takeIf { it.isNotEmpty() }?.joinToString(" "),
            ),
            FeedbackHelper.TranscriptLabels(
                task = context.getString(R.string.feedback_label_task),
                model = context.getString(R.string.feedback_label_model),
                duration = context.getString(R.string.feedback_label_duration),
                time = context.getString(R.string.feedback_label_time),
                status = context.getString(R.string.feedback_label_status),
                excerpt = context.getString(R.string.feedback_label_excerpt),
                truncatedNote = context.getString(R.string.feedback_label_truncated),
            ),
        )
    )
}

/**
 * Copies transcription text to clipboard and shows a toast.
 */
private fun copyTranscriptionToClipboard(
    context: Context,
    text: String,
    labelRes: Int = R.string.clipboard_label_transcription,
) {
    // TASK-650 F5: the clipboard is an exit surface here too.
    val sig = com.antivocale.app.util.TranscriptSignature.lastResolved
    // TASK-688: the write itself is the shared ClipboardWriter; the
    // signature above stays here (its single owner).
    ClipboardWriter.copy(
        context,
        context.getString(labelRes),
        com.antivocale.app.util.TranscriptSignature.apply(text, sig.text, sig.position))
    ToastCompat.show(context, context.getString(R.string.copied_to_clipboard))
}

/**
 * Per-task cancel (GH #52 follow-up): tells the service to drop one queued
 * request or abort the in-flight one, leaving the rest of the queue intact.
 */
private fun cancelTask(context: Context, taskId: String) {
    context.startService(com.antivocale.app.service.AudioRequestIntent.cancelTask(context, taskId))
}

/**
 * TASK-1037 phase 4: the History Pause action. Same delivery shape as the
 * notification's button (a control startService on the running service);
 * the History row names the task, and the orchestrator gate turns a stale
 * tap into a logged no-op.
 */
private fun pauseTask(context: Context, taskId: String) {
    context.startService(
        com.antivocale.app.service.AudioRequestIntent.pauseTask(context, taskId))
}

/**
 * TASK-1037 phase 4: the History Resume action on a PAUSED row, the same
 * request shape the paused notification's Resume carries (the service
 * hydrates everything from the session row). The UI is foreground here, so
 * the foreground-service start is unrestricted.
 */
private fun resumeTask(context: Context, taskId: String) {
    // Review round 2: the ONE enqueue path (the repo rule for every
    // transcription origin); a restricted or failed start keeps the row
    // PAUSED, which is the honest visible outcome.
    when (com.antivocale.app.service.InferenceEnqueue.start(
            context, com.antivocale.app.service.AudioRequestIntent.resumeSession(context, taskId))) {
        is com.antivocale.app.service.InferenceEnqueue.Outcome.Started -> Unit
        else -> android.util.Log.w("HistoryTab", "Session resume dispatch did not start for $taskId")
    }
}

/**
 * Shares transcription text via an intent chooser.
 */
private fun shareTranscription(context: Context, text: String) {
    // TASK-650 F5: sharing is an exit surface here too.
    val sig = com.antivocale.app.util.TranscriptSignature.lastResolved
    com.antivocale.app.util.ShareText.plainText(
        context,
        com.antivocale.app.util.TranscriptSignature.apply(text, sig.text, sig.position))
}

/**
 * TASK-800 (GH #128 pt 3): share the row in the chosen export format. The
 * format rides resolveExport (the fail-safe gate: a timed format without
 * usable cues degrades to plain txt, same as the file exports). The STORED
 * transcript goes in (annotatedOrStored reproduces the row's speaker-
 * annotated text for the txt exits; the timed formats stay cue-derived).
 * TXT and TXT_TIMED share as inline text; SRT/VTT share a uniquely named
 * file from cacheDir/share via FileProvider, written off the main thread
 * and guarded (a share tap must never crash).
 *
 * GH #185: [outputFileName] forces the FILE arm with that exact name (the
 * audio-derived txt options; null keeps the per-format behavior above).
 *
 * TASK-1122 (GH #190): [transcript] is a provider because the stored text
 * of a spilled row is prefix-only; the caller's seam resolves the full
 * text off-main inside the existing IO launch.
 */
private fun shareInFormat(
    scope: kotlinx.coroutines.CoroutineScope,
    context: Context,
    format: com.antivocale.app.util.SubtitleFormatter.Format,
    transcript: suspend () -> String,
    segmentsJson: String?,
    failedChunkCount: Int,
    outputFileName: String? = null,
    /** GH #223 (TASK-1195): the row's audio path; when it carries a REAL
     *  display name, the timed FILE arms are named after its stem (the
     *  suffix follows the RESOLVED format, so a degraded TXT_TIMED is not
     *  named _timed). A plain-txt resolution still shares inline, exactly
     *  as before. */
    audioStemSourcePath: String? = null,
) {
    scope.launch(kotlinx.coroutines.Dispatchers.IO) {
        // Review F1: parse + render + sign ALL run off-main (a streamed
        // transcript's cue list is thousands of entries); only the chooser
        // hops back to the main thread.
        val sig = com.antivocale.app.util.TranscriptSignature.lastResolved
        val outcome = runCatching {
            val transcriptText = transcript()
            val segments = com.antivocale.app.data.local.TimedSegmentsConverter.fromJson(segmentsJson)
            val decision = com.antivocale.app.util.SubtitleFormatter.resolveExport(
                format, transcriptText, segments, failedChunkCount)
            // Review F6: ONE signature-assembly path; signedExport covers
            // both the inline-txt and the file arms.
            val signed = com.antivocale.app.util.TranscriptFileSaver.signedExport(
                decision, sig.text, sig.position)
            val timedFile = decision.format == com.antivocale.app.util.SubtitleFormatter.Format.SRT ||
                decision.format == com.antivocale.app.util.SubtitleFormatter.Format.SRT_WORD ||
                decision.format == com.antivocale.app.util.SubtitleFormatter.Format.VTT
            // GH #223: the audio-stem name applies to the RESOLVED timed
            // SUBTITLE arms only; a degraded plain-txt resolution keeps
            // today's inline share, and sandbox-named rows keep null here.
            val stemName = audioStemSourcePath
                ?.let { com.antivocale.app.util.ExportFileNamer.shareStemFileName(it, decision.format) }
                ?.takeIf { timedFile }
            if (outputFileName == null && stemName == null && !timedFile) {
                return@runCatching ShareOutcome.Inline(signed)
            }
            // GH #223 (d): every share write stages in its OWN subdirectory,
            // so a second share can never replace a staged file a receiving
            // app may still be reading (stem-named files collide by design;
            // the FileProvider cache-path entry covers subdirectories).
            // Simplify review: the subdirs are stage-once artifacts, so
            // prune stale entries at next use (the OS reclaims cacheDir only
            // under storage pressure, which many OEM setups never trigger).
            // Seven days: far beyond any live handoff (a chooser or a
            // deferred client read is minutes-to-hours, never a week), yet
            // tighter than the old layout only by design; the floor cannot
            // race a live handoff, the fresh entry is always younger than
            // the cutoff, and a prune failure never blocks the share. The
            // sweep takes stale FILES too: SharedAudioHandler's share-out
            // staging still writes flat files into this same directory, and
            // pre-subdir leftovers would otherwise never age out.
            runCatching {
                val cutoff = System.currentTimeMillis() - 7 * 24 * 60 * 60 * 1000L
                java.io.File(context.cacheDir, "share").listFiles()
                    ?.forEach { stale ->
                        if (stale.lastModified() < cutoff) {
                            if (stale.isDirectory) stale.deleteRecursively() else stale.delete()
                        }
                    }
            }
            val shareDir = java.io.File(
                java.io.File(context.cacheDir, "share"),
                java.util.UUID.randomUUID().toString()).apply { mkdirs() }
            val file = if (outputFileName != null) {
                // GH #185: the audio-derived name the user picked; the
                // receiving app sees exactly it.
                java.io.File(shareDir, outputFileName)
            } else if (stemName != null) {
                // GH #223: the audio-stem name (unique per subdirectory).
                java.io.File(shareDir, stemName)
            } else {
                // Review F2: real uniqueness (createTempFile), not a
                // second-granularity stamp two fast shares would share.
                java.io.File.createTempFile(
                    "transcript_", ".${decision.format.extension}", shareDir)
            }
            file.writeText(signed)
            ShareOutcome.File(
                androidx.core.content.FileProvider.getUriForFile(
                    context, context.packageName + ".fileprovider", file),
                decision.format.mime)
        }
        dispatchShareOutcome(context, outcome)
    }
}

/** The chooser dispatch both share arms share: the intent build and the one hop back to main. */
private suspend fun dispatchShareOutcome(context: Context, outcome: kotlin.Result<ShareOutcome>) {
    outcome.onSuccess { result ->
        val sendIntent = Intent().apply {
            action = Intent.ACTION_SEND
            when (result) {
                is ShareOutcome.Inline -> {
                    putExtra(Intent.EXTRA_TEXT, result.text)
                    type = "text/plain"
                }
                is ShareOutcome.File -> {
                    putExtra(Intent.EXTRA_STREAM, result.uri)
                    type = result.mime
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
        }
        withContext(kotlinx.coroutines.Dispatchers.Main) {
            context.startActivity(
                Intent.createChooser(sendIntent, context.getString(R.string.share_transcription)))
        }
    }.onFailure {
        android.util.Log.w("HistoryTab", "format share failed", it)
    }
}

/** The share dispatch shape after the off-main rework. */
private sealed interface ShareOutcome {
    data class Inline(val text: String) : ShareOutcome
    data class File(val uri: android.net.Uri, val mime: String) : ShareOutcome
}

@Composable
private fun ShareFormatOption(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
        Text(label)
    }
}

/**
 * TASK-840 (GH #157 pt 1): the row's play/pause + speed controls. This is
 * the ONLY place that reads the controller's state, so the 200ms progress
 * tick recomposes just these controls, never the whole row. The speed
 * button appears only while THIS row is the now-playing one.
 */
@Composable
private fun RowScope.PlaybackControls(
    playback: ResultPlaybackController,
    taskId: String,
    filePath: String?,
    compact: Boolean,
    cuesJson: String? = null,
) {
    // TASK-898: the row's own slice: the 5Hz progress tick recomposes
    // only the playing row (the shared flow recomposed every rendered row).
    val now by playback.stateFor(taskId).collectAsState(initial = null)
    val mine = now != null
    val filePresent = remember(filePath) {
        playbackFileExists(filePath)
    }
    // TASK-841: the row's cues, parsed once per payload; the skip toggle is
    // OFFERED only when a skippable gap exists (rows without one never see
    // the button - hiding a useless control beats explaining it).
    // TASK-898: the parse is OFF-MAIN (a streamed transcript's cue list is
    // thousands of entries; the share path was moved off-main for the same
    // reason, review F1): produceState keeps the row composable cheap and
    // swaps in the parsed list when it lands.
    val cues by produceState(
        initialValue = emptyList(),
        cuesJson,
    ) {
        value = withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.antivocale.app.data.local.TimedSegmentsConverter.fromJson(cuesJson)
        }
    }
    val skippable = remember(cues) { PlaybackCueGaps.hasSkippableGap(cues) }
    val skipSilences by playback.skipSilences.collectAsState()
    // The read-along flow: play starts from a COLLAPSED row (lean read, no
    // segments) and the row expands while listening; push the now-parsed
    // cues into the active playback the moment they exist (guarded to this
    // row's taskId inside the controller).
    LaunchedEffect(mine, cues) {
        if (mine) playback.attachCues(taskId, cues)
    }
    // TASK-980: the play button stays PRESSABLE when the audio is gone;
    // tapping it shows the explanation overlay (the ~24h sweep) instead of
    // doing nothing. The muted tint (ResultActionButton's disabled styling
    // is gone; we pass the tint ourselves below) signals unavailability.
    val audioContext = androidx.compose.ui.platform.LocalContext.current
    var showAudioGone by remember { mutableStateOf(false) }
    if (showAudioGone) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showAudioGone = false },
            title = { Text(stringResource(R.string.result_play_audio)) },
            text = { Text(stringResource(R.string.audio_swept_explanation)) },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = { showAudioGone = false }) {
                    Text(stringResource(android.R.string.ok))
                }
            },
        )
    }
    // TASK-1159: the block emits its buttons straight into the actions Row
    // (no container to tag), so the tag rides the play/pause button, the
    // anchor that is present whenever the block renders.
    ResultActionButton(
        compact = compact,
        enabled = true,
        onClick = {
            if (filePresent) playback.toggle(taskId, filePath, cues)
            else showAudioGone = true
        },
        icon = if (mine && now?.playing == true) Icons.Default.Pause else Icons.Default.PlayArrow,
        labelRes = if (mine && now?.playing == true) R.string.result_pause_audio
        else R.string.result_play_audio,
        modifier = Modifier.testTag(TestTags.historyPlayback(taskId)),
    )
    if (mine && skippable) {
        // TASK-841: a Switch-role toggle (the TASK-384 pattern: color alone
        // does not carry state to TalkBack); the primary tint is the visual
        // ON state.
        Icon(
            Icons.Default.FastForward,
            contentDescription = null,
            modifier = Modifier
                .size(24.dp)
                .toggleable(
                    value = skipSilences,
                    role = Role.Switch,
                    onValueChange = { playback.toggleSkipSilences() },
                )
                .testTag(TestTags.historySkip(taskId)),
            tint = if (skipSilences) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (mine) {
        // Compact ALWAYS (icon-only): in labeled mode a sixth weighted
        // TextButton re-opens the TASK-345 label-overflow class on long
        // localized labels. The description carries the CURRENT rate so
        // TalkBack users hear the change, not a static phrase.
        val rate = when (now?.speed) {
            1.25f -> "1.25x"
            1.5f -> "1.5x"
            else -> "1x"
        }
        IconButton(
            onClick = { playback.cycleSpeed() },
            modifier = Modifier.testTag(TestTags.historySpeed(taskId)),
        ) {
            Icon(
                Icons.Default.Speed,
                contentDescription = stringResource(R.string.result_playback_speed, rate),
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** TASK-840: the now-playing row's thin progress bar (see PlaybackControls
 *  for the scoping rationale). */
@Composable
private fun PlaybackProgressBar(
    playback: ResultPlaybackController,
    taskId: String,
) {
    val playing by playback.stateFor(taskId).collectAsState(initial = null)
    val current = playing
    if (current != null) {
        val fraction = if (current.durationMs > 0) {
            (current.positionMs.toFloat() / current.durationMs).coerceIn(0f, 1f)
        } else 0f
        LinearProgressIndicator(
            progress = { fraction },
            modifier = Modifier
                .fillMaxWidth()
                .height(2.dp),
        )
        Spacer(modifier = Modifier.height(4.dp))
    }
}

/**
 * A result-card action rendered either as a compact icon-only button (localized
 * contentDescription) or as a labeled TextButton, per the user preference.
 */
@Composable
private fun RowScope.ResultActionButton(
    compact: Boolean,
    onClick: () -> Unit,
    icon: ImageVector,
    labelRes: Int,
    contentDescriptionRes: Int = labelRes,
    // TASK-840: the playback button renders DISABLED (visible, with its
    // play wording) when the row's sandbox audio is gone: the honest limit
    // of the ~24h sweep beats a button that vanishes. rateLabel overrides
    // the labeled text (the speed button shows the CURRENT rate, not the
    // long localized phrase).
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    if (compact) {
        // TASK-381: no explicit size, IconButton defaults to 48dp touch target
        IconButton(onClick = onClick, enabled = enabled, modifier = modifier) {
            Icon(
                icon,
                contentDescription = stringResource(contentDescriptionRes),
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    } else {
        TextButton(
            onClick = onClick,
            modifier = modifier.weight(1f),
            enabled = enabled,
        ) {
            Icon(
                icon,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(stringResource(labelRes))
        }
    }
}

/**
 * Long-press context menu actions for a log entry (GH #52). Kept as a pure
 * function so the gating mirrors [buildSwipeActions] and stays unit-tested.
 */
enum class ContextMenuAction { RETRANSCRIBE, CANCEL, COPY, REPORT, DELETE }

/** Shared "Queued" label (collapsed and expanded views render it identically). */
@Composable
private fun QueuedStatusLabel() {
    Text(
        text = stringResource(R.string.logs_status_queued),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.tertiary
    )
}

/**
 * TASK-1037 phase 4: the PAUSED row's own label, distinct from the
 * processing one (the parked run is waiting for the user, not working).
 */
@Composable
private fun PausedStatusLabel() {
    Text(
        text = stringResource(R.string.session_paused_label),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.tertiary
    )
}

fun buildContextMenuActions(log: LogEntry, canRetranscribe: Boolean): List<ContextMenuAction> {
    val actions = mutableListOf<ContextMenuAction>()
    // In-flight entries (queued, processing or paused) can be cancelled
    // (GH #52 follow-up); Cancel leads while the item is in flight, it is
    // the primary action there. PAUSED rides the in-flight arms (code
    // review): a parked run is still live work the user may want to stop.
    if (log.status == LogEntry.Status.QUEUED ||
        log.status == LogEntry.Status.PROCESSING ||
        log.status == LogEntry.Status.PAUSED) {
        actions.add(ContextMenuAction.CANCEL)
    }
    if (canRetranscribe) actions.add(ContextMenuAction.RETRANSCRIBE)
    // TASK-711 (GH #123): Copy also unlocks on the interim state (PROCESSING
    // with text: mid-ASR progressive saves or the post-ASR summary tail; it
    // copies exactly what the row displays, which may be partial).
    if (log.hasCopyableResult) actions.add(ContextMenuAction.COPY)
    // TASK-374: report entry available on EVERY entry (errors are the most
    // valuable reports and have no completed result).
    actions.add(ContextMenuAction.REPORT)
    actions.add(ContextMenuAction.DELETE)
    return actions
}

/**
 * TASK-1060.6: whether the expanded row offers the "Identify speakers"
 * chip. Pure and unit-tested like [buildContextMenuActions]. The gates:
 * an AUDIO row whose source still has a stored path (the click-time
 * existence probe is reTranscribe's own), a delivered SUCCESS transcript
 * (a failed row's re-run is Retry's job), NOT already speaker-labeled
 * ([speakerAnnotated] is the same detectable signal the VoicesChip gates
 * on; the labeled row tunes the count there instead), and not a
 * subtitle-sourced row (its text was not ASR output; re-running would
 * REPLACE it, which this action's name does not promise). Rows whose pass
 * skipped honestly (the speakerSkipReason tokens) stay offered: the
 * windowed arm can succeed where the original run's arm refused.
 */
fun showsIdentifySpeakersAction(log: LogEntry, speakerAnnotated: String?): Boolean =
    log.type == LogEntry.Type.AUDIO &&
        log.filePath != null &&
        log.status == LogEntry.Status.SUCCESS &&
        speakerAnnotated == null &&
        !ProcessingContextConverter.isSubtitleSourced(log.processingContext)

/**
 * TASK-809 (GH #146) + TASK-1417 #1: the one-line language advisory's
 * whole decision, pure and unit-tested like [showsIdentifySpeakersAction].
 * Fires ONLY on the auto-detect path (the chip convention: null OR the
 * PREF_AUTO sentinel the orchestrator persists), never on subtitle-sourced
 * rows (no model ran), and only when the transcript reads CLEARLY in a
 * language the device does not use: the guess must differ from EVERY
 * locale the phone lists and be honestly distinguishable from the device
 * language (the heuristic's canDistinguish: same-script or
 * unrepresentable device languages stay silent). The model's own detected
 * language does NOT veto: the latch case agrees with its own output by
 * construction, and the chip is facts-only for conditioning-less models.
 * TASK-1417 #1: the advisory ALSO requires the user's CURRENT pin to be
 * an auto sentinel. Since TASK-1409 B1-fix4 a row records "auto" both
 * when the user had no pin AND when the row's model could not apply the
 * one they had, so the row alone cannot tell the two apart; telling a
 * user who already pinned in Settings (a forced-language import, a
 * detection-only backend) to "pick the language in Settings" states a
 * cure they already applied.
 */
fun showsLanguageAdvisory(
    log: LogEntry,
    userLanguagePin: String,
    deviceLanguages: List<String>,
): Boolean {
    if (log.type != LogEntry.Type.AUDIO) return false
    if (log.status != LogEntry.Status.SUCCESS) return false
    if (ProcessingContextConverter.isSubtitleSourced(log.processingContext)) return false
    if (log.languagePin != null && log.languagePin != TranscriptionLanguagePolicy.PREF_AUTO) return false
    if (!TranscriptionLanguagePolicy.isAutoDetect(userLanguagePin)) return false
    val guessed = TranscriptLanguageHeuristic.detect(log.result) ?: return false
    if (guessed in deviceLanguages) return false
    val deviceLang = deviceLanguages.firstOrNull() ?: return false
    return TranscriptLanguageHeuristic.canDistinguish(guessed, deviceLang)
}

/**
 * Builds the list of swipe actions for a log entry.
 * Copy appears whenever a transcript exists, final or interim (TASK-711,
 * GH #123); Share only on completed results. Delete always appears.
 */
private fun buildSwipeActions(
    log: LogEntry,
    context: Context,
    viewModel: LogsViewModel,
    /** TASK-598 F3 (review TASK-711): the collected annotated text, like the
     * menu path: reading the flow's .value at click time races a just-finished
     * diarized row (the combine needs a DAO round-trip before it emits). */
    speakerAnnotated: String?,
    onDeleted: (LogEntry) -> Unit,
    copyLabel: String,
    shareLabel: String,
    deleteLabel: String,
    colors: ColorScheme
): List<SwipeAction> {
    val actions = mutableListOf<SwipeAction>()

    if (log.hasCopyableResult) {
        actions.add(
            SwipeAction(
                icon = Icons.Default.ContentCopy,
                label = copyLabel,
                tint = colors.onPrimaryContainer,
                background = colors.primaryContainer,
                onClick = {
                    // GH #107/TASK-598 F3: the swipe copy hands off the
                    // speaker-annotated text when the row carries labels.
                    // TASK-1122: through the seam, so a spilled row copies
                    // its whole text, not the list projection's prefix.
                    viewModel.launchFullText(log, speakerAnnotated) { text ->
                        copyTranscriptionToClipboard(context, text)
                    }
                }
            )
        )
    }
    if (log.hasCompletedResult) {
        actions.add(
            SwipeAction(
                icon = Icons.Default.Share,
                label = shareLabel,
                tint = colors.onSecondaryContainer,
                background = colors.secondaryContainer,
                onClick = {
                    // TASK-1122: same seam as the copy action.
                    viewModel.launchFullText(log, speakerAnnotated) { text ->
                        shareTranscription(context, text)
                    }
                }
            )
        )
    }

    actions.add(
        SwipeAction(
            icon = Icons.Default.Delete,
            label = deleteLabel,
            tint = colors.onErrorContainer,
            background = colors.errorContainer,
            onClick = { onDeleted(log); viewModel.deleteLog(log.id) }
        )
    )

    return actions
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryTab(
    onNavigateToSettings: (() -> Unit)? = null,
    /** TASK-617: the chip's own destination (transcription section), NOT
     *  the auto-save hint's export page: one callback cannot serve both. */
    onOpenLanguageSetting: (() -> Unit)? = null,
    viewModel: LogsViewModel = hiltViewModel(),
    /** TASK-992: on-device Q&A over history (Gemma-gated). */
    askViewModel: com.antivocale.app.ui.viewmodel.AskTranscriptsViewModel = hiltViewModel(),
    highlightTaskId: String? = null,
    tourRevealState: com.svenjacobs.reveal.RevealState,
) {
    // TASK-898: DAO-backed streams use the lifecycle-aware collection so
    // Room observation + entity mapping stop while the app is STOPPED
    // (the preference/dataStore streams stay on plain collectAsState: they
    // are in-memory StateFlows, no background work to pause).
    val logs by viewModel.logs.collectAsStateWithLifecycle()
    val filteredLogs by viewModel.filteredLogs.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsState()
    val searchMode by viewModel.searchMode.collectAsState()
    val context = LocalContext.current
    val swipeActionMode by viewModel.swipeActionMode
        .collectAsState(initial = PreferencesManager.DEFAULT_SWIPE_ACTION_MODE)
    val showVadAdvisory by viewModel.showVadAdvisory.collectAsState()
    val groupByConversation by viewModel.groupLogsByConversation.collectAsState()

    // Lifted expanded state — tracks which taskIds are expanded
    var expandedTaskIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var expandedConversationGroups by remember { mutableStateOf<Set<String>>(emptySet()) }
    // TASK-737: sender sub-section expansion, keyed "<pkg>|<sender>" so two
    // apps can carry the same sender name without colliding.
    var expandedSenderGroups by remember { mutableStateOf<Set<String>>(emptySet()) }
    var revealedLogId by remember { mutableStateOf<String?>(null) }

    // TASK-1315: hoisted from a composable-local remember into the
    // ViewModel so the debug SPI can open, confirm and cancel the dialog;
    // the rendering and the user experience are unchanged.
    val showClearDialog by viewModel.clearHistoryDialogOpen.collectAsState()
    // TASK-1315: the share-format and voices pickers' open targets, hoisted
    // at the tab (one collector each, the TASK-546-AC3 convention) and
    // threaded to the rows; the debug SPI drives them.
    val shareFormatTarget by viewModel.shareFormatTarget.collectAsState()
    val voicesTarget by viewModel.voicesTarget.collectAsState()
    // TASK-992: the Ask answer dialog state. Searching/Generating render a
    // progress dialog too: the first Ask loads Gemma (10-30s) and silence
    // for that long reads as a dead feature.
    val askState by askViewModel.state.collectAsState()
    if (askState !is com.antivocale.app.ui.viewmodel.AskTranscriptsViewModel.AskState.Idle) {
        val askQuestion by askViewModel.lastQuestion.collectAsState()
        androidx.compose.material3.AlertDialog(
            onDismissRequest = askViewModel::reset,
            title = { Text(stringResource(R.string.ask_transcripts_title)) },
            text = {
                androidx.compose.foundation.layout.Column(
                    Modifier.verticalScroll(rememberScrollState())
                ) {
                    Text(
                        askQuestion,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                    )
                    androidx.compose.foundation.layout.Spacer(Modifier.height(8.dp))
                    when (askState) {
                        is com.antivocale.app.ui.viewmodel.AskTranscriptsViewModel.AskState.Searching,
                        is com.antivocale.app.ui.viewmodel.AskTranscriptsViewModel.AskState.Generating,
                        -> androidx.compose.foundation.layout.Row(
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            androidx.compose.material3.CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                            )
                            androidx.compose.foundation.layout.Spacer(
                                Modifier.width(8.dp))
                            Text(
                                stringResource(R.string.ask_transcripts_working),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        is com.antivocale.app.ui.viewmodel.AskTranscriptsViewModel.AskState.Answer -> {
                            val st = askState as com.antivocale.app.ui.viewmodel.AskTranscriptsViewModel.AskState.Answer
                            if (st.sourceCount == 0) {
                                Text(
                                    stringResource(R.string.ask_transcripts_no_matches),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                // Model-generated text of unbounded length: the
                                // capped render surface (TASK-506 class), same
                                // as the summary/original rows.
                                CappedTranscriptText(
                                    text = st.text,
                                    searchQuery = "",
                                )
                                Text(
                                    stringResource(R.string.ask_transcripts_sources, st.sourceCount),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 8.dp),
                                )
                            }
                        }
                        is com.antivocale.app.ui.viewmodel.AskTranscriptsViewModel.AskState.Error -> {
                            val st = askState as com.antivocale.app.ui.viewmodel.AskTranscriptsViewModel.AskState.Error
                            Text(
                                stringResource(R.string.ask_transcripts_error, st.message),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        else -> {}
                    }
                }
            },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = askViewModel::reset) {
                    Text(stringResource(android.R.string.ok))
                }
            },
        )
    }
    var recentlyDeletedEntry by remember { mutableStateOf<LogEntry?>(null) }
    var retranscribeTarget by remember { mutableStateOf<LogEntry?>(null) }
    val pendingLongAudioWarning by viewModel.pendingLongAudioWarning.collectAsState()
    val showRetranscribeButton by viewModel.showRetranscribeButton.collectAsState()
    val compactActions by viewModel.compactResultActions.collectAsState()
    // TASK-1125 tranche 6: the entity chips' master switch (default off).
    // Collected here at the tab (one collector, the TASK-546 convention) and
    // threaded down; OFF means the rows never enter the extraction branch.
    val entityChipsEnabled by viewModel.entityChipsEnabled.collectAsState()
    val advancedShare by viewModel.advancedShareFormats.collectAsState()
    // TASK-898: the three row-wide preference flags hoisted OUT of
    // LogEntryWithSwipe (they were collected per row: a fling registered
    // and tore down three collectors per recycled row, and one emission
    // recomposed every visible row at once). Passed down as parameters.
    val showLanguageChip by viewModel.languageChipEnabled.collectAsState()
    // TASK-1417 #1: the user's CURRENT decode-language pin rides the same
    // hoisting rule (the advisory's suppression reads it; one tab-wide
    // collector, never one per recycled row).
    val userLanguagePin by viewModel.userLanguagePin.collectAsState()
    // TASK-1037 phase 4: the pausable stint id rides the same hoisting
    // rule (one tab-wide collector; the serial queue means at most one
    // pausable row at a time).
    val pausableTaskId by viewModel.pausableTaskId.collectAsState()
    val reRunLanguages by viewModel.offeredLanguageCodes.collectAsState()
    val showTechnicalDetails by viewModel.showTechnicalDetails.collectAsState()
    val wordTapSeekEnabled by viewModel.wordTapSeek.collectAsState()
    // TASK-898: one-minute tick driving the rows' relative-time labels:
    // the per-row remember(timestamp, minuteTick) refreshes the string at
    // most once a minute instead of re-running the formatter per emission.
    val minuteTick by produceState(initialValue = 0L) {
        while (true) {
            value = System.currentTimeMillis() / 60000
            kotlinx.coroutines.delay(60_000)
        }
    }
    // TASK-840 (GH #157 pt 1): the ONE tab-owned audio player for result
    // rows (hoisted above the LazyColumn: a row-local player would die
    // mid-playback when its row recycles out; released with the tab).
    val playbackController = rememberResultPlayback()

    if (retranscribeTarget != null) {
        val retranscribeBackends by produceState(
            initialValue = emptyList<LogsViewModel.BackendOption>(),
            key1 = retranscribeTarget
        ) {
            value = viewModel.getAvailableAudioBackendsWithModels(context)
        }
        RetranscribeDialog(
            availableBackends = retranscribeBackends,
            onBackendSelected = { backendId ->
                retranscribeTarget?.let { entry ->
                    viewModel.reTranscribeWithBackend(entry, backendId, context)
                }
                retranscribeTarget = null
            },
            onDismiss = { retranscribeTarget = null }
        )
    }

    // Long-audio advisory (TASK-432): renders only after the retranscribe gate
    // decides a warning is warranted; state lives in the view model so
    // Confirm/Cancel survive recomposition.
    pendingLongAudioWarning?.let { warning ->
        LongAudioWarningDialog(
            durationMinutes = warning.durationMinutes,
            estimateMinutes = warning.estimateMinutes,
            isRough = warning.isRough,
            modelDisplayName = warning.modelDisplayName,
            speakerLabelsAtRisk = warning.speakerLabelsAtRisk,
            onConfirm = { viewModel.confirmLongAudioWarning() },
            onCancel = { viewModel.cancelLongAudioWarning() }
        )
    }

    // Undo deletion via Snackbar
    val snackbarHostState = remember { SnackbarHostState() }
    // The undo prompt fires from a non-composable coroutine, so both
    // strings resolve here in composition; rememberUpdatedState keeps the
    // coroutine reading the latest strings across recompositions
    // (TASK-898: a locale change mid-snackbar must not show stale text).
    val entryDeletedMessage = stringResource(R.string.logs_entry_deleted)
    val undoLabel = stringResource(R.string.logs_undo)
    val currentEntryDeletedMessage by rememberUpdatedState(entryDeletedMessage)
    val currentUndoLabel by rememberUpdatedState(undoLabel)
    LaunchedEffect(recentlyDeletedEntry) {
        val entry = recentlyDeletedEntry ?: return@LaunchedEffect
        val result = snackbarHostState.showSnackbar(
            message = currentEntryDeletedMessage,
            actionLabel = currentUndoLabel,
            duration = SnackbarDuration.Short
        )
        if (result == SnackbarResult.ActionPerformed) {
            viewModel.addLog(entry)
        }
        recentlyDeletedEntry = null
    }

    // TASK-750: the flat render model both the LazyColumn and the scroll
    // math consume (see buildHistoryRows). remember, not a bare derivation:
    // the body reads unrelated state (dialogs, banners), and a fresh list
    // instance per recomposition would defeat the LazyColumn content
    // lambda's memoization and recompose every visible row (750 efficiency).
    // Expansion toggles legitimately rebuild: collapsed sections drop rows.
    val historyRows = remember(filteredLogs, groupByConversation, expandedConversationGroups, expandedSenderGroups, context) {
        buildHistoryRows(
            historyGroupsFor(filteredLogs, groupByConversation, context),
            isSectionExpanded = { it in expandedConversationGroups },
            isSenderExpanded = { it in expandedSenderGroups },
        )
    }

    // Clear-all confirmation dialog (outside Scaffold so it overlays everything)
    if (showClearDialog) {
        AlertDialog(
            modifier = TestTags.dialogRootTag(TestTags.DIALOG_CLEAR_HISTORY),
            onDismissRequest = viewModel::cancelClearHistoryDialog,
            title = { Text(stringResource(R.string.logs_clear)) },
            text = { Text(stringResource(R.string.logs_clear_confirmation)) },
            confirmButton = {
                TextButton(onClick = viewModel::confirmClearHistoryDialog) {
                    Text(stringResource(R.string.logs_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::cancelClearHistoryDialog) {
                    Text(stringResource(R.string.logs_cancel))
                }
            }
        )
    }

    // TASK-500: browse-audio FAB. The system document picker returns a
    // content URI with a transient read grant; the ViewModel copies it
    // through the same shared-audio path as the share receiver and enqueues
    // transcription, so no storage permission is needed. TASK-927: the
    // multi contract sets EXTRA_ALLOW_MULTIPLE (checkboxes in the picker);
    // every picked URI enqueues through the same per-file path. Review V1:
    // the intakes run SEQUENTIALLY, so a duplicate dialog resolves before
    // the next file starts. The snackbar is a pick-time claim (review V7):
    // it announces the SELECTION, not completed enqueues. The template
    // resolves in composition (the count is only known at result time;
    // TASK-898's rememberUpdatedState keeps the coroutine reading the
    // latest locale).
    val batchEnqueuedTemplate = stringResource(R.string.batch_enqueued)
    val currentBatchEnqueuedTemplate by rememberUpdatedState(batchEnqueuedTemplate)
    val browseScope = rememberCoroutineScope()
    val browseLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        // Review W3: the intake starts immediately; showSnackbar suspends
        // until dismissal, so awaiting it first idled a 20-file pick for
        // the snackbar's whole display duration.
        viewModel.transcribeLocalFiles(context, uris)
        if (uris.size > 1) {
            browseScope.launch {
                // Review W6: the explicit locale keeps the count's digits on
                // the app's language, not the device's (Arabic-Indic
                // numerals inside a pinned-English UI otherwise).
                snackbarHostState.showSnackbar(
                    String.format(
                        LocaleManager.effectiveLocale(),
                        currentBatchEnqueuedTemplate,
                        uris.size))
            }
        }
    }
    // TASK-842 browse arm: the open-or-reprocess dialog (the same four
    // strings and arms as the share flow's platform dialog; open rides the
    // IN-PROCESS highlight - what MainActivity does with the deep link,
    // without the activity roundtrip).
    val pendingDuplicate by viewModel.pendingBrowseDuplicate.collectAsState()
    pendingDuplicate?.let { hit ->
        // Round-3 review: the dialog is app STATE: it re-presents here on
        // every recomposition, so there is deliberately no disposal hook (a
        // config-change recreation must not cancel a live dialog).
        com.antivocale.app.ui.dialogs.DuplicateFoundDialog(
            modelName = hit.modelName,
            onOpen = { viewModel.onBrowseDuplicateOpen(hit) },
            onReprocess = { viewModel.reprocessPendingBrowseDuplicate(hit) },
        )
    }
    // Lifecycle-aware (code review F1): collect only while RESUMED, so a
    // failure while the activity is STOPPED finds zero subscribers and the
    // ViewModel routes it to a notification instead of an invisible host.
    val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val job = lifecycleOwner.lifecycleScope.launch {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                viewModel.historyError.collect {
                    snackbarHostState.showSnackbar(it)
                }
            }
        }
        onDispose { job.cancel() }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        floatingActionButton = {
            FloatingActionButton(
                onClick = {
                    launchDocumentPick(
                        context, browseLauncher, arrayOf("audio/*", "video/*"))
                },
                modifier = Modifier
                    .navigationBarsPadding()
                    .tourRevealable(TourStep.BrowseFab.key, tourRevealState),
            ) {
                Icon(
                    imageVector = Icons.Default.Add,
                    contentDescription = stringResource(R.string.browse_audio_content_description),
                )
            }
        },
    ) { padding ->
        // Scaffold insets are zeroed above (edge-to-edge list); consume the param
        // explicitly so lint does not flag it as an ignored safety contract.
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            val interruptedText by viewModel.interruptedTranscription.collectAsState()

            if (interruptedText != null) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = MaterialTheme.shapes.small
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Default.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.transcription_interrupted_title),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                            Text(
                                text = interruptedText!!.take(200),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                maxLines = 3
                            )
                        }
                        TextButton(onClick = { viewModel.dismissInterruptedTranscription() }) {
                            Text(stringResource(R.string.action_dismiss))
                        }
                    }
                }
            }

            // TASK-662 (Reddit r/droidappshowcase): the search field is PINNED
            // above the content switch, not an item inside the result list. It
            // used to live as the list's first item, so a query matching
            // nothing replaced the whole list (field included) with the
            // no-results state: no field, no clear button, no way back to the
            // transcripts until app restart. Pinned here, every state keeps
            // the one-tap clear path. TASK-564: same 16dp inset and surface as
            // the Settings search field. The emptiness test lives ONCE, in
            // this switch: empty history shows the placeholder and no field;
            // every other state shows the field (review: two adjacent gates
            // drift apart by convention only).
            if (logs.isEmpty()) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 32.dp)
                        .testTag(TestTags.HISTORY_EMPTY_STATE),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            Icons.Default.History,
                            contentDescription = null,
                            modifier = Modifier.size(64.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = stringResource(R.string.logs_empty),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = stringResource(R.string.logs_empty_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { viewModel.onSearchQueryChanged(it) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp)
                        .testTag(TestTags.HISTORY_SEARCH_FIELD),
                    placeholder = { Text(stringResource(R.string.logs_search_placeholder)) },
                    leadingIcon = {
                        Icon(Icons.Default.Search, contentDescription = null)
                    },
                    shape = MaterialTheme.shapes.medium,
                    trailingIcon = {
                        // Search-clear when a query is active; history-clear
                        // otherwise, sharing the trailing slot. isBlank like
                        // the chip below: a whitespace-only query is still a
                        // query, and offering the destructive sweep under it
                        // is the affordance mismatch TASK-911 review named.
                        if (!searchQuery.isBlank()) {
                            IconButton(onClick = { viewModel.clearSearch() }) {
                                Icon(
                                    Icons.Default.Clear,
                                    contentDescription = stringResource(R.string.clear_search)
                                )
                            }
                        } else {
                            IconButton(onClick = viewModel::openClearHistoryDialog) {
                                Icon(
                                    Icons.Default.DeleteSweep,
                                    contentDescription = stringResource(R.string.logs_clear),
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    },
                    singleLine = true
                )
                // TASK-911: the similar-words mode is offered only while a
                // query is active. isBlank, not isNotEmpty: the ViewModel's
                // blank arm serves the unfiltered list regardless of mode,
                // so a whitespace-only query would show a chip that does
                // nothing. With an empty field there is also nothing to
                // widen yet, and the chip would sit next to the clear-all
                // icon implying it wipes something.
                if (!searchQuery.isBlank()) {
                    FilterChip(
                        selected = searchMode == LogsViewModel.SearchMode.SIMILAR,
                        onClick = viewModel::toggleSearchMode,
                        modifier = Modifier.padding(start = 16.dp, top = 4.dp),
                        label = { Text(stringResource(R.string.logs_search_mode_similar)) },
                    )
                    // TASK-992: the Ask chip appears only when a query is
                    // active AND Gemma is configured (the feature is not
                    // assumed for every user; without the model the chip
                    // never renders and the feature is invisible).
                    val gemmaReady by askViewModel.gemmaAvailable.collectAsState()
                    if (gemmaReady) {
                        FilterChip(
                            selected = false,
                            onClick = { askViewModel.ask(searchQuery) },
                            modifier = Modifier.padding(start = 8.dp, top = 4.dp),
                            label = { Text(stringResource(R.string.ask_transcripts_chip)) },
                            leadingIcon = {
                                Icon(
                                    Icons.Default.QuestionAnswer,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                            },
                        )
                    }
                }
                if (filteredLogs.isEmpty()) {
                // Search yielded no results
                Box(
                    // TASK-662 maintainer trial round 2: TOP-anchored, right
                    // below the pinned field (fillMaxWidth keeps the horizontal
                    // centering). The vertical-center first pass landed the
                    // block at ~67% height, inside the zone the IME covers;
                    // under the field it is always visible whatever the
                    // keyboard does.
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.TopCenter
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(top = 64.dp)
                    ) {
                        Icon(
                            Icons.Default.SearchOff,
                            contentDescription = null,
                            modifier = Modifier.size(64.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = stringResource(R.string.logs_search_no_results),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = stringResource(R.string.logs_search_no_results_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                val listState = rememberLazyListState()
                val listScope = rememberCoroutineScope()

                fun collapseAndScrollTo(taskId: String) {
                    expandedTaskIds = expandedTaskIds - taskId
                    // The collapse flips the TASK expansion only, so the
                    // composition-captured rows still match the layout.
                    val idx = historyRows.indexOfTaskId(taskId)
                    if (idx >= 0) listScope.launch { listState.animateScrollToItem(idx) }
                }

                // TASK-737: the one row emission (three inline copies were
                // drift bait); TASK-750 closed over historyRows like the
                // other locals instead of threading it as a parameter.
                val renderLogRow: @Composable (LogEntry) -> Unit = { log ->
                    LogEntryWithSwipe(
                        log = log,
                        searchQuery = searchQuery,
                        pausableTaskId = pausableTaskId,
                        shareFormatTarget = shareFormatTarget,
                        voicesTarget = voicesTarget,
                        isExpandedProvider = { log.taskId in expandedTaskIds },
                        swipeActionMode = swipeActionMode,
                        revealedLogIdProvider = { revealedLogId },
                        onRevealedLogIdChange = { revealedLogId = it },
                        onExpandChange = { expanded ->
                            expandedTaskIds = if (expanded) {
                                expandedTaskIds + log.taskId
                            } else {
                                expandedTaskIds - log.taskId
                            }
                        },
                        onSwipeCollapse = { collapseAndScrollTo(log.taskId) },
                        onDeleted = { entry -> recentlyDeletedEntry = entry },
                        onDeleteLog = { id -> viewModel.deleteLog(id) },
                        viewModel = viewModel,
                        playback = playbackController,
                        onRetranscribe = if (showRetranscribeButton && log.type == LogEntry.Type.AUDIO && log.filePath != null) {{ retranscribeTarget = log }} else null,
                        compactActions = compactActions,
                        advancedShareFormats = advancedShare,
                        entityChipsEnabled = entityChipsEnabled,
                        showLanguageChip = showLanguageChip,
                        userLanguagePin = userLanguagePin,
                        reRunLanguages = reRunLanguages,
                        showTechnicalDetails = showTechnicalDetails,
                        wordTapSeek = wordTapSeekEnabled,
                        minuteTick = minuteTick,
                        onNavigateToSettings = onNavigateToSettings,
                        onOpenLanguageSetting = onOpenLanguageSetting,
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
                    )
                }

                // Scroll to and expand the highlighted entry
                LaunchedEffect(highlightTaskId) {
                    val taskId = highlightTaskId ?: return@LaunchedEffect
                    // Clear active search so entry is visible. The identity
                    // lookup below deliberately reads the UNFILTERED list:
                    // filteredLogs is stateIn, so first()-style waits return
                    // the stale still-filtered snapshot (737 review F2: the
                    // old "wait for propagation" line was a no-op), and the
                    // post-clear layout equals the unfiltered one anyway.
                    if (searchQuery.isNotEmpty()) {
                        val preClear = filteredLogs
                        viewModel.clearSearch()
                        // Deterministic-enough wait for the cleared layout
                        // (737 review F3): the query state must land empty in
                        // composition and the list must have moved off the
                        // filtered snapshot; bounded, then best-effort like
                        // the old immediate scroll.
                        withTimeoutOrNull(250) {
                            snapshotFlow { searchQuery.isEmpty() && filteredLogs != preClear }.first { it }
                        }
                    }
                    expandedTaskIds = expandedTaskIds + taskId
                    val allLogs = viewModel.logs.value
                    // TASK-750: the index comes from the SAME builder the
                    // render loop uses, over the fresh (post-search-clear)
                    // groups and the POST-update expansion state of BOTH
                    // collapsible dimensions (sections and senders: the row
                    // hides inside its sender sub-section until that opens
                    // too, 737 review).
                    // The section/sender auto-expand is conversation-mode
                    // only (750 review F1): touching the expansion sets in
                    // date mode would pre-open the section whenever the user
                    // LATER switches to grouping by app, besides rebuilding
                    // the remembered rows for nothing.
                    val flatIndex = if (groupByConversation) {
                        val entry = allLogs.find { it.taskId == taskId }
                        val groupKey = conversationGroupKey(entry?.sourcePackageName)
                        val updatedSections = expandedConversationGroups + groupKey
                        expandedConversationGroups = updatedSections
                        val senderKey = entry?.senderName?.takeIf { it.isNotBlank() }
                            ?.let { senderGroupKey(groupKey, it) }
                        // setOfNotNull(null) is empty: the addition is the identity
                        val updatedSenders = expandedSenderGroups + setOfNotNull(senderKey)
                        expandedSenderGroups = updatedSenders
                        indexOfTaskIdInGroups(
                            historyGroupsFor(allLogs, groupByConversation, context),
                            taskId,
                            isSectionExpanded = { it in updatedSections },
                            isSenderExpanded = { it in updatedSenders },
                        )
                    } else {
                        indexOfTaskIdInGroups(
                            historyGroupsFor(allLogs, groupByConversation, context),
                            taskId,
                        )
                    }
                    if (flatIndex >= 0) {
                        listState.animateScrollToItem(flatIndex)
                    }
                    viewModel.clearHighlight()
                }

                // TASK-886: notice after a History DB corruption recovery.
                // The ledger is a StateFlow set by the open-helper wrapper
                // (a recovery can fire mid-session, on a lazily opened
                // secondary connection, so a first-composition snapshot
                // would miss it); dismissal keys on the STAMP, so a second
                // recovery re-surfaces the notice.
                var dbRecoveryDismissedStamp by rememberSaveable {
                    mutableStateOf<Long?>(null)
                }
                val dbRecovery by HistoryRecoveryLedger.lastRecovery.collectAsState()
                dbRecovery?.let { recovery ->
                    if (recovery.stamp != dbRecoveryDismissedStamp) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(
                                    if (recovery.preservedAside) R.string.history_db_recovered
                                    else R.string.history_db_recovered_unpreserved),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(onClick = { dbRecoveryDismissedStamp = recovery.stamp }) {
                                Icon(
                                    Icons.Default.Close,
                                    contentDescription = null,
                                )
                            }
                        }
                    }
                }

                LazyColumn(
                    state = listState,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(
                        // TASK-500: FAB clearance so the floating button never
                        // sits on the last row's action buttons at list end.
                        bottom = 96.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                    )
                ) {
                    // TASK-750: one items() call over the flat render model.
                    // Every structural decision (block order, what a collapsed
                    // section contributes, the fixed advisory row) lives in
                    // buildHistoryRows; this block only maps a row to its
                    // composable, so the list and the scroll math cannot
                    // disagree. The contentType split lets Compose reuse
                    // compositions between header kinds and log rows.
                    items(
                        historyRows,
                        key = { it.key },
                        // TASK-898: four visual kinds, not two: the advisory
                        // card and the date header share nothing with the
                        // collapsible group skeletons, so recycling across
                        // them re-filled mismatched slots on fast scroll.
                        contentType = { row ->
                            when (row) {
                                is HistoryRow.LogRow -> "log"
                                is HistoryRow.AdvisoryRow -> "advisory"
                                is HistoryRow.SenderHeaderRow,
                                is HistoryRow.ConversationHeaderRow -> "group_header"
                                else -> "date_header"
                            }
                        },
                    ) { row ->
                        when (row) {
                            is HistoryRow.AdvisoryRow -> VadAdvisoryCard(
                                visible = showVadAdvisory,
                                onDismiss = { viewModel.dismissVadAdvisory() },
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                            )
                            is HistoryRow.ConversationHeaderRow -> {
                                val isGroupExpanded = row.groupKey in expandedConversationGroups
                                ConversationGroupHeader(
                                    appName = row.group.appName,
                                    count = row.group.logs.size,
                                    lastTimestamp = row.group.logs.first().timestamp,
                                    expanded = isGroupExpanded,
                                    onToggle = {
                                        expandedConversationGroups = if (isGroupExpanded) {
                                            expandedConversationGroups - row.groupKey
                                        } else {
                                            expandedConversationGroups + row.groupKey
                                        }
                                    }
                                )
                            }
                            is HistoryRow.SenderHeaderRow -> {
                                val isSenderExpanded = row.senderKey in expandedSenderGroups
                                SenderGroupHeader(
                                    senderName = row.sender.senderName,
                                    count = row.sender.logs.size,
                                    lastTimestamp = row.newestTimestamp,
                                    expanded = isSenderExpanded,
                                    onToggle = {
                                        expandedSenderGroups = if (isSenderExpanded) {
                                            expandedSenderGroups - row.senderKey
                                        } else {
                                            expandedSenderGroups + row.senderKey
                                        }
                                    }
                                )
                            }
                            is HistoryRow.DateHeaderRow -> DateGroupHeader(label = row.label, count = row.count)
                            is HistoryRow.LogRow -> renderLogRow(row.entry)
                        }
                    }
                }
            }
            }
        }
    }
}

@Composable
private fun DateGroupHeader(label: String, count: Int) {
    // TASK-566 follow-up: a container from the brand ramp (not the old
    // indigo chip): surfaceContainerHigh sits one step below the cards,
    // so the group reads as a section without a third color family.
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.small
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "($count)",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

internal data class DateGroup(val label: String, override val logs: List<LogEntry>) : LogGroup

private fun groupLogsByDate(logs: List<LogEntry>, context: Context): List<DateGroup> {
    val now = System.currentTimeMillis()
    val todayStart = startOfDay(now)
    val yesterdayStart = startOfDay(now - 86_400_000)

    val today = mutableListOf<LogEntry>()
    val yesterday = mutableListOf<LogEntry>()
    val older = mutableListOf<LogEntry>()

    logs.forEach { log ->
        when {
            log.timestamp >= todayStart -> today.add(log)
            log.timestamp >= yesterdayStart -> yesterday.add(log)
            else -> older.add(log)
        }
    }

    val result = mutableListOf<DateGroup>()
    if (today.isNotEmpty()) {
        result.add(DateGroup(context.getString(R.string.today), today))
    }
    if (yesterday.isNotEmpty()) {
        result.add(DateGroup(context.getString(R.string.yesterday_label), yesterday))
    }
    if (older.isNotEmpty()) {
        // Group older entries by date
        val olderByDate = older.groupBy { log ->
            val date = Date(log.timestamp)
            val cal = Calendar.getInstance().apply { time = date }
            "${cal.get(Calendar.MONTH) + 1}/${cal.get(Calendar.DAY_OF_YEAR)}"
        }
        olderByDate.forEach { (dateKey, dateLogs) ->
            val date = Date(dateLogs.first().timestamp)
            val cal = Calendar.getInstance().apply { time = date }
            val month = cal.getDisplayName(Calendar.MONTH, Calendar.SHORT, Locale.ENGLISH)
            val day = cal.get(Calendar.DAY_OF_MONTH)
            val year = cal.get(Calendar.YEAR)
            val label = if (year == Calendar.getInstance().get(Calendar.YEAR)) {
                "$month $day"
            } else {
                "$month $day, $year"
            }
            result.add(DateGroup(label, dateLogs))
        }
    }

    return result
}

private fun startOfDay(timestamp: Long): Long {
    val cal = Calendar.getInstance().apply { timeInMillis = timestamp }
    cal.set(Calendar.HOUR_OF_DAY, 0)
    cal.set(Calendar.MINUTE, 0)
    cal.set(Calendar.SECOND, 0)
    cal.set(Calendar.MILLISECOND, 0)
    return cal.timeInMillis
}

/** The expansion/index key for rows with no source app; conversationGroupKey
 *  is the one derivation, so writers cannot disagree on it. */
private const val UNKNOWN_GROUP_KEY = "__unknown__"

/** TASK-737: the one key builder for sender sub-sections (render, index math,
 *  and the highlight auto-expand all derive the key here, so the format
 *  cannot drift between the writers and the readers of the expansion set). */
internal fun senderGroupKey(groupKey: String, senderName: String): String = "$groupKey|$senderName"

internal fun indexOfTaskIdInGroups(
    groups: List<LogGroup>,
    taskId: String,
    // TASK-737 review: BOTH collapsible dimensions hide rows from the list,
    // so the flat index must skip them. isSectionExpanded receives the
    // conversation group key, isSenderExpanded the senderGroupKey; the
    // defaults treat all as expanded (the legacy math for flat call sites).
    isSectionExpanded: (String) -> Boolean = { true },
    isSenderExpanded: (String) -> Boolean = { true },
): Int = buildHistoryRows(groups, isSectionExpanded, isSenderExpanded).indexOfTaskId(taskId)

/** The one taskId-to-position query over the flat model (750 simplify:
 *  the predicate had been pasted at every consumer). */
private fun List<HistoryRow>.indexOfTaskId(taskId: String): Int =
    indexOfFirst { it is HistoryRow.LogRow && it.entry.taskId == taskId }

/**
 * Inline warning shown in the expanded view when a transcription completed but one or
 * more audio chunks were skipped (e.g. low-RAM OOM). Mirrors the "transcription
 * interrupted" banner language: errorContainer surface + Warning icon.
 */
@Composable
private fun PartialTranscriptionBanner(failedChunkCount: Int) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.errorContainer,
        shape = MaterialTheme.shapes.small
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Default.Warning,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.onErrorContainer
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = pluralStringResource(R.plurals.transcription_partial, failedChunkCount, failedChunkCount),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
        }
    }
}

/**
 * Stable ids for uiautomator (TASK-1159): localized text must never be an
 * addressing key; the literals are pinned by TestTagContractTest, rename
 * only with a deprecation note in the task.
 *
 * The row Card always carries history_row_<taskId>. The expanded card's
 * blocks are CONDITIONAL and a script must not assume them on every row:
 * history_transcript_<taskId> and history_summary_<taskId> exist only on
 * SUCCESS rows (summary additionally only when a summary was produced);
 * history_playback_/history_skip_/history_speed_<taskId> exist only when
 * the playback block renders (an AUDIO row with readable result audio).
 * Tab-level tags outside this function: history_search_field and
 * history_empty_state.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun LogEntryItem(
    log: LogEntry,
    /** TASK-599: the pre-annotated transcript when this row carries speaker
     *  cues (the expanded detail since TASK-599; the collapsed preview too,
     *  TASK-598 F15); the item stays stateless (no ViewModel). */
    speakerAnnotated: String?,
    /** TASK-601: the first-pass header's display name, pre-derived. */
    firstPassLabel: String = "",
    /** TASK-595: the first-pass transcript via the lean per-row flow. */
    firstPassTranscript: String? = null,
    /** TASK-1132: the pre-punctuation original via the lean per-row flow
     *  (the column left the list projection; same shape as firstPass). */
    rawOriginal: String? = null,
    /** TASK-800: the row's raw cue JSON (lean per-row read). */
    rowSegmentsJson: String? = null,
    searchQuery: String = "",
    expanded: Boolean = false,
    onExpandChange: (Boolean) -> Unit = {},
    playback: ResultPlaybackController? = null,
    onRetranscribe: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
    onCancel: (() -> Unit)? = null,
    /** TASK-1037 phase 4: the Pause action, non-null only while this row's
     *  task owns a live pausable session stint. */
    onPause: (() -> Unit)? = null,
    /** TASK-1037 phase 4: the Resume action, non-null only on PAUSED rows. */
    onResume: (() -> Unit)? = null,
    compactActions: Boolean = PreferencesManager.DEFAULT_COMPACT_RESULT_ACTIONS,
    /** TASK-800: the Share… format-picker button; default OFF. */
    advancedShareFormats: Boolean = PreferencesManager.DEFAULT_ADVANCED_SHARE_FORMATS,
    /** TASK-1125 tranche 6: the entity-chips master switch, tab-hoisted. */
    entityChipsEnabled: Boolean = PreferencesManager.DEFAULT_ENTITY_CHIPS_ENABLED,
    /** TASK-1125 tranche 6: the ViewModel extraction lane, handed in like
     *  resolveFullText so the item stays stateless (no ViewModel param). */
    entityChipsOf: suspend (LogEntry, String?) -> List<ExtractedEntity> = { _, _ -> emptyList() },
    /** TASK-1315: the pickers' open targets (this row's taskId when its
     *  dialog is up) and their open/cancel actions, hoisted so the debug
     *  SPI can open, cancel and pick without a tap. */
    shareFormatTarget: String? = null,
    onOpenShareFormat: (String) -> Unit = {},
    onCancelShareFormat: () -> Unit = {},
    voicesTarget: String? = null,
    onOpenVoices: (String) -> Unit = {},
    onCancelVoices: () -> Unit = {},
    onNavigateToSettings: (() -> Unit)? = null,
    onOpenLanguageSetting: (() -> Unit)? = null,
    /** TASK-546: render the language chip (the Settings flag's value). */
    showLanguageChip: Boolean = false,
    /** TASK-1417 #1: the user's CURRENT decode-language preference (the
     *  advisory's already-pinned suppression reads it). No default, like
     *  reRunLanguages below: a call site that forgets the pass-through must
     *  be a compile error, not a silently re-armed advisory. */
    userLanguagePin: String,
    /** TASK-546 AC3: the languages the active backend offers for the chip's
     *  per-request re-run; empty keeps the chip dialog facts-only. No default,
     *  like the callback below: a call site that forgets the pass-through
     *  must be a compile error, not a silently dead arm. */
    reRunLanguages: Set<String>,
    /** TASK-546 AC3: re-run this row's audio with the chosen language. No
     *  default, like showTechnicalDetails: a call site that forgets the
     *  pass-through must be a compile error. */
    onReRunWithLanguage: (String) -> Unit,
    /** TASK-1084: re-run this row's audio with a declared count of k
     *  speakers (at most k land: a sub-floor declared voice can be
     *  absorbed). No default, same convention: a call site that forgets
     *  it must not compile. */
    onReRunWithSpeakerCount: (Int) -> Unit,
    /** TASK-1060.6: gain speaker labels on this row by re-running its
     *  audio with the pass forced on (LogsViewModel.identifySpeakers).
     *  Null hides the chip (the render gates on it AND
     *  [showsIdentifySpeakersAction]); no default, same convention: a
     *  call site that forgets it must not compile. */
    onIdentifySpeakers: (() -> Unit)?,
    /** TASK-1114 (GH #194): share this row's original audio. No default,
     *  same convention: a call site that forgets the pass-through must be a
     *  compile error, not a silently dead arm. Backed by the app scope (via
     *  the ViewModel), not the row's: the share must outlive the row. */
    onShareOriginalAudio: (String?) -> Unit,
    /** TASK-1122 (GH #190): resolve this row's FULL transcript (the
     *  collected [speakerAnnotated] form wins; a spilled row reassembles
     *  through the parts seam). No default, same convention: a surface
     *  that copies or shares the list projection's prefix alone re-opens
     *  silent truncation on marathon rows. */
    resolveFullText: suspend (String?) -> String,
    /** TASK-1122 review: the copy/share arms' launcher for [resolveFullText].
     *  No default, same convention. Backed by the app scope via the
     *  ViewModel, NOT the row's: the resolution must outlive the row (a
     *  scroll during a spilled row's reassembly must not cancel a copy the
     *  user asked for), the [onShareOriginalAudio] shape. */
    launchFullText: (String?, (String) -> Unit) -> Unit,
    /** TASK-616: render the technical processing-context line. No default:
     *  a call site that forgets the pass-through must be a compile error,
     *  not a silently dropped diagnostics line. */
    showTechnicalDetails: Boolean,
    /** TASK-939: render the word-tap seek read-along surface. No default:
     *  a call site that forgets the pass-through must be a compile error,
     *  not a silently dead arm. */
    wordTapSeek: Boolean,
    /** TASK-898: the tab's one-minute tick, keying the relative-time
     *  remember so the label refreshes at most once a minute. No default,
     *  like its siblings. */
    minuteTick: Long,
) {
    val context = LocalContext.current
    val rowScope = rememberCoroutineScope()
    var contextMenuExpanded by remember { mutableStateOf(false) }
    val menuActions = remember(log.id, log.status, log.result, onRetranscribe) {
        buildContextMenuActions(log, canRetranscribe = onRetranscribe != null)
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .combinedClickable(
                onClick = { onExpandChange(!expanded) },
                onLongClick = { contextMenuExpanded = true }
            )
            .testTag(TestTags.historyRow(log.taskId)),
        // TASK-564: the Models-tab container idiom (the app-wide style
        // reference); matches SectionCard and the curated model cards.
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            // Long-press context menu (GH #52), anchored to the card's top-start.
            // Composed only while open: idle rows carry just the boolean flag.
            if (contextMenuExpanded) DropdownMenu(
                expanded = true,
                onDismissRequest = { contextMenuExpanded = false }
            ) {
                menuActions.forEach { action ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                stringResource(
                                    when (action) {
                                        ContextMenuAction.RETRANSCRIBE -> R.string.retranscribe
                                        ContextMenuAction.CANCEL -> R.string.logs_cancel
                                        ContextMenuAction.COPY -> R.string.copy
                                        ContextMenuAction.REPORT -> R.string.feedback_report_transcription
                                        ContextMenuAction.DELETE -> R.string.logs_delete_entry
                                    }
                                )
                            )
                        },
                        leadingIcon = {
                            Icon(
                                when (action) {
                                    ContextMenuAction.RETRANSCRIBE -> Icons.Default.Refresh
                                    ContextMenuAction.CANCEL -> Icons.Default.Close
                                    ContextMenuAction.COPY -> Icons.Default.ContentCopy
                                    ContextMenuAction.REPORT -> Icons.Default.Mail
                                    ContextMenuAction.DELETE -> Icons.Default.Delete
                                },
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                        },
                        onClick = {
                            contextMenuExpanded = false
                            when (action) {
                                ContextMenuAction.RETRANSCRIBE -> onRetranscribe?.invoke()
                                ContextMenuAction.CANCEL -> onCancel?.invoke()
                                ContextMenuAction.COPY -> launchFullText(speakerAnnotated) { text ->
                                    // GH #107/TASK-598 F3: the stateless row
                                    // already receives the annotated text.
                                    // TASK-1122: through the seam (spilled
                                    // rows copy the whole text).
                                    copyTranscriptionToClipboard(context, text)
                                }
                                ContextMenuAction.REPORT -> reportTranscription(context, log)
                                ContextMenuAction.DELETE -> onDelete?.invoke()
                            }
                        }
                    )
                }
            }
            // === COLLAPSED VIEW ===
            // Header row: Audio duration + Status icon + Relative time
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Left: Audio duration with mic icon
                // Locale-safe: weight keeps the right-hand status/time column
                // anchored when the source label grows (TASK-345)
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Default.Mic,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = AudioDurationFormat.format(log.audioDurationSeconds),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (log.type == LogEntry.Type.AUDIO) {
                        // TASK-898: remembered per package: the uncensured
                        // fallback in AppInfoUtils is a PackageManager binder
                        // call, and this row recomposes on every interim write.
                        val senderApp = remember(log.sourcePackageName) {
                            log.sourcePackageName?.let { AppInfoUtils.getAppName(context, it) }
                        }
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            // TASK-736: the matched sender leads, the source app follows.
                            text = listOfNotNull(
                                log.senderName,
                                senderApp,
                            ).joinToString(", ").ifEmpty { stringResource(R.string.voice_message_duration) },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            // Locale-safe: ellipsize instead of pushing the timestamp (TASK-345)
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (SharedAudioHandler.isVideoFile(log.filePath)) {
                            Spacer(modifier = Modifier.width(4.dp))
                            Icon(
                                imageVector = Icons.Default.Videocam,
                                contentDescription = stringResource(R.string.source_was_video),
                                modifier = Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }

                // Right: Status icon + Relative time
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        // TASK-1037 phase 4: PAUSED has its own icon and
                        // label (parked, waiting for the user), distinct
                        // from the in-flight hourglass.
                        imageVector = when {
                            log.status == LogEntry.Status.SUCCESS && log.isPartial -> Icons.Default.Warning
                            log.status == LogEntry.Status.SUCCESS -> Icons.Default.CheckCircle
                            log.status == LogEntry.Status.ERROR -> Icons.Default.Error
                            log.status == LogEntry.Status.QUEUED -> Icons.Default.Schedule
                            log.status == LogEntry.Status.PAUSED -> Icons.Default.Pause
                            log.status == LogEntry.Status.PROCESSING -> Icons.Default.HourglassEmpty
                            else -> Icons.Default.CheckCircle
                        },
                        contentDescription = when {
                            log.status == LogEntry.Status.SUCCESS && log.isPartial ->
                                stringResource(R.string.transcription_partial_chip)
                            log.status == LogEntry.Status.SUCCESS ->
                                stringResource(R.string.logs_status_success)
                            log.status == LogEntry.Status.ERROR ->
                                stringResource(R.string.logs_status_error)
                            log.status == LogEntry.Status.QUEUED ->
                                stringResource(R.string.logs_status_queued)
                            log.status == LogEntry.Status.PAUSED ->
                                stringResource(R.string.session_paused_label)
                            log.status == LogEntry.Status.PROCESSING ->
                                stringResource(R.string.logs_status_processing)
                            else -> stringResource(R.string.logs_status_success)
                        },
                        modifier = Modifier.size(14.dp),
                        tint = when {
                            log.status == LogEntry.Status.SUCCESS && log.isPartial -> MaterialTheme.colorScheme.error
                            log.status == LogEntry.Status.SUCCESS -> MaterialTheme.colorScheme.primary
                            log.status == LogEntry.Status.ERROR -> MaterialTheme.colorScheme.error
                            log.status == LogEntry.Status.QUEUED -> MaterialTheme.colorScheme.tertiary
                            log.status == LogEntry.Status.PROCESSING || log.status == LogEntry.Status.PAUSED ->
                                MaterialTheme.colorScheme.secondary
                            else -> MaterialTheme.colorScheme.primary
                        }
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    // TASK-898: remembered per (timestamp, minuteTick, locale):
                    // the Room list re-emits on every interim write, and
                    // unremembered this rebuilt two Calendars plus a
                    // SimpleDateFormat per visible row per emission; the tick
                    // keeps the label fresh (one refresh per minute, not per
                    // emission).
                    val relativeTime = remember(log.timestamp, minuteTick) {
                        formatRelativeTime(log.timestamp, context)
                    }
                    Text(
                        text = relativeTime,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Preview text (transcription preview for successful audio)
            if (log.hasCompletedResult) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = highlightText(
                        // TASK-598 F15: the preview derives from the
                        // annotated form when the row carries labels.
                        getPreviewText(speakerAnnotated ?: log.result),
                        searchQuery,
                        MaterialTheme.colorScheme.tertiary
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurface
                )
            } else if (log.status == LogEntry.Status.ERROR) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = log.errorMessage ?: stringResource(R.string.logs_unknown_error),
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.error
                )
            } else if (log.status == LogEntry.Status.QUEUED) {
                Spacer(modifier = Modifier.height(6.dp))
                QueuedStatusLabel()
            } else if (log.status == LogEntry.Status.PROCESSING || log.status == LogEntry.Status.PAUSED) {
                Spacer(modifier = Modifier.height(6.dp))
                Crossfade(
                    targetState = log.result.isNotEmpty(),
                    label = "pending_skeleton"
                ) { hasResult ->
                    if (hasResult) {
                        Text(
                            text = highlightText(
                                // TASK-598 F15: same annotated derivation
                                // as the completed-row preview above.
                                getPreviewText(speakerAnnotated ?: log.result),
                                searchQuery,
                                MaterialTheme.colorScheme.tertiary
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        SkeletonTranscriptionPreview()
                    }
                }
            }

            // === EXPANDED VIEW ===
            if (expanded) {
                Spacer(modifier = Modifier.height(12.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                Spacer(modifier = Modifier.height(12.dp))

                // TASK-1040: the ORIGINAL message moment, when the source
                // carried one (distinct from the transcription time the
                // collapsed relative label shows). Hidden when null: the
                // value is never fabricated. TASK-1316: a day-only origin
                // renders the date with no time (the flag suppresses the
                // hour; midnight is a storage convention, never shown).
                log.originTimestampMs?.let { originMs ->
                    val originTime = remember(originMs, log.originDayOnly, context) {
                        formatFullTimestamp(originMs, context, log.originDayOnly)
                    }
                    Text(
                        text = stringResource(R.string.history_origin_timestamp, originTime),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                }

                // GH #83/TASK-599: when the cues carry speaker labels, every
                // surface of this row's text uses the turn-annotated form,
                // the same rendering the exports produce; the wrapper passes
                // it pre-derived, unlabeled rows fall back to the stored
                // transcript.
                val displayResult = speakerAnnotated ?: log.result

                // Full transcription result
                when (log.status) {
                    LogEntry.Status.SUCCESS -> {
                        if (log.isPartial) {
                            PartialTranscriptionBanner(failedChunkCount = log.failedChunkCount)
                            Spacer(modifier = Modifier.height(8.dp))
                        }
                        Text(
                            text = stringResource(R.string.logs_result_label),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        // TASK-928: the word-tap timeline, derived off-main
                        // like the cues parse. Every gate is honest: the row's
                        // audio must still exist, every cue must carry word
                        // timing, and the displayed text must align onto the
                        // cues word for word (the punctuation pass breaks
                        // count alignment on some rows; those stay read-only).
                        // TASK-939: the whole surface is opt-in (default off);
                        // while off, the transcript stays plain text.
                        val wordTaps by produceState<TranscriptWordTaps?>(
                            initialValue = null,
                            rowSegmentsJson, displayResult, log.filePath, wordTapSeek,
                        ) {
                            value = withContext(kotlinx.coroutines.Dispatchers.IO) {
                                if (!wordTapSeek ||
                                    playback == null ||
                                    !playbackFileExists(log.filePath)
                                ) {
                                    return@withContext null
                                }
                                val cues =
                                    com.antivocale.app.data.local.TimedSegmentsConverter
                                        .fromJson(rowSegmentsJson)
                                if (cues.isEmpty() ||
                                    cues.any { it.text.isNotBlank() && it.words.isEmpty() }
                                ) {
                                    return@withContext null
                                }
                                // TASK-1079: on a diarized row the displayed text
                                // is the annotated rendering, whose turn prefixes
                                // break that word-count alignment; the taps come from
                                // the same rendering instead, paired with per-token
                                // start times. The equality gate keeps the start
                                // pairing honest: a rendering
                                // that drifted from what is on screen gets no taps.
                                val annotated = SubtitleFormatter.annotatedWithTaps(log.result, cues)
                                if (annotated != null && annotated.text == displayResult) {
                                    TranscriptWordTaps.of(annotated.text, annotated.startsMs)
                                } else {
                                    val aligned = SubtitleFormatter.alignPolishedText(displayResult, cues)
                                        ?: return@withContext null
                                    // Re-split halves carry no measured words:
                                    // the envelope estimate backs their taps
                                    // (the same estimate wordsEstimated rows
                                    // tap on; presentation-only).
                                    TranscriptWordTaps.of(
                                        displayResult,
                                        aligned.flatMap { cue ->
                                            (cue.words.ifEmpty {
                                                com.antivocale.app.transcription.TimedWords
                                                    .proportionalEstimate(cue.text, cue.startMs, cue.endMs)
                                                    .orEmpty()
                                            }).map { it.startMs }
                                        },
                                    )
                                }
                            }
                        }
                        // TASK-1159: the tag container (CappedTranscriptText
                        // takes no modifier; since TASK-1250 it emits ONE
                        // root, but the tag still needs this Column because
                        // the composable accepts no modifier).
                        Column(modifier = Modifier.testTag(TestTags.historyTranscript(log.taskId))) {
                            CappedTranscriptText(
                                text = displayResult,
                                searchQuery = searchQuery,
                                container = MaterialTheme.colorScheme.primaryContainer,
                                onAutoSaveHintClick = onNavigateToSettings,
                                wordTaps = wordTaps,
                                onWordTap = if (wordTapSeek) playback?.let { controller ->
                                    { startMs: Long -> controller.seekTo(log.taskId, log.filePath, startMs) }
                                } else null,
                            )
                        }

                        // TASK-1125 tranche 6: the entity chips, variant A
                        // (TASK-1403): one chip per actionable mention, the
                        // label is the RESOLVED VALUE so the user verifies the
                        // parser's date before tapping. The gate is honest:
                        // the master switch off means this branch never
                        // composes, so no extraction lane starts at all (the
                        // red-proof arm). Extraction runs at ViewModel level,
                        // off the main thread, cache-keyed on the row's
                        // identity; the chips render only where the text is
                        // shown IN FULL (the expanded card), never on the
                        // collapsed preview.
                        if (showsEntityChips(entityChipsEnabled, log)) {
                            EntityChipsRow(
                                log = log,
                                entityChipsOf = entityChipsOf,
                                speakerAnnotated = speakerAnnotated,
                                context = context,
                            )
                        }

                        // TASK-1339 AC#3c: the variant-switch mark sits beside
                        // the transcript it qualifies (relocated from the
                        // metadata tail so the result block says up front that
                        // a sibling model produced this text; one render per
                        // card, the shared component with the notification).
                        if (log.switchedToSibling) {
                            Spacer(modifier = Modifier.height(4.dp))
                            VariantSwitchedNote()
                        }

                        // TASK-1409 B2 (criterion 3): the engine-fallback
                        // mark, same placement discipline as the variant
                        // switch above (the row's own model name already
                        // names the engine that decoded; this says WHY it
                        // was not the requested one).
                        if (log.engineFallbackFrom != null) {
                            Spacer(modifier = Modifier.height(4.dp))
                            EngineFallbackNote()
                        }

                        // TASK-121.4: the AI summary of a long transcript, when the
                        // pass produced one. Metadata only: the result box above stays
                        // the delivered transcript. Shown above the original block
                        // (summary before provenance).
                        log.summary?.let { summary ->
                            // TASK-1159: the tag container (the block emits
                            // several roots; same reasoning as the transcript).
                            Column(modifier = Modifier.testTag(TestTags.historySummary(log.taskId))) {
                                LabeledTranscriptBlock(
                                    label = stringResource(R.string.logs_summary_label),
                                    copyLabelRes = R.string.copy_summary,
                                    text = summary,
                                    searchQuery = searchQuery,
                                )
                            }
                        }

                        // TASK-494: an attended summary attempt that produced
                        // nothing. Silence read as "the app forgot my
                        // summary"; the caption names the real cause. One
                        // mapping for every token, so new reasons cannot
                        // bypass the caption silently.
                        summarySkipCaptionRes(log.summarySkipReason)?.let { captionRes ->
                            SkipCaption(captionRes)
                        }

                        // TASK-1058: a speaker-labels-on run that delivered
                        // unlabeled text. Silence read as "the pass never
                        // ran"; the caption names the real cause. One mapping
                        // for every token, like the summary captions above.
                        speakerSkipCaptionRes(log.speakerSkipReason)?.let { captionRes ->
                            SkipCaption(captionRes)
                        }

                        // TASK-1148 (1102 residue): a two-pass run whose
                        // refinement FAILED and delivered the fast pass's
                        // text. F8 already renames these rows to the FAST
                        // model's display name; the caption explains WHY
                        // the refinement was not applied. Row-only by
                        // precedent: the speaker and summary captions never
                        // reached the result notification.
                        val refinementSkipReason = remember(log.processingContext) {
                            ProcessingContextConverter
                                .fromJson(log.processingContext)?.refinementSkipReason
                        }
                        refinementSkipCaptionRes(refinementSkipReason)?.let { captionRes ->
                            SkipCaption(captionRes)
                        }

                        // TASK-276 AC3: the pre-punctuation original, when the pass
                        // changed the text. Always visible in the expanded card
                        // (the raw ASR output is what the model actually heard).
                        // TASK-1132: the lean per-row flow's collected value (the
                        // column left the list projection; a marathon row's raw
                        // is multi-MB and walls a whole-column read).
                        rawOriginal?.let { original ->
                            LabeledTranscriptBlock(
                                label = stringResource(R.string.logs_original_label),
                                copyLabelRes = R.string.copy_original,
                                text = original,
                                searchQuery = searchQuery,
                            )
                        }

                        // GH #43: the superseded fast first pass, kept copyable
                        // when refinement replaced it with better text.
                        firstPassTranscript?.let { firstPass ->
                            LabeledTranscriptBlock(
                                label = stringResource(
                                    // TASK-601: the wrapper's pre-derived
                                    // display name, never the raw catalog id.
                                    R.string.logs_first_pass_label, firstPassLabel,
                                ),
                                copyLabelRes = R.string.copy_first_pass,
                                text = firstPass,
                                searchQuery = searchQuery,
                            )
                        }

                        // Metadata row. FlowRow, not Row: the model name is
                        // unbounded, so at large font scales the block wraps
                        // to new lines instead of collapsing the name to a
                        // zero-width sliver after the fixed siblings.
                        Spacer(modifier = Modifier.height(8.dp))
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            // Timestamp
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    Icons.Default.Schedule,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = formatFullTimestamp(log.timestamp, context),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            // Processing time
                            if (log.durationMs > 0) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        Icons.Default.Timer,
                                        contentDescription = null,
                                        modifier = Modifier.size(14.dp),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        text = stringResource(R.string.processed_in, formatProcessingTime(log.durationMs)),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            // TASK-512: the processing line (decode path, chunk
                            // coverage, cap, RAM) makes a long-run report
                            // attributable from the card alone. TASK-616: it
                            // stays persisted and rides the feedback report,
                            // but the card parses and renders it only on
                            // opt-in (the list re-emits on every interim write).
                            val renderedProcessing = remember(log.processingContext, showTechnicalDetails) {
                                if (!showTechnicalDetails) {
                                    null
                                } else {
                                    ProcessingContextConverter.render(
                                        ProcessingContextConverter.fromJson(log.processingContext))
                                }
                            }
                            renderedProcessing?.let { rendered ->
                                Text(
                                    text = rendered,
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontFamily = FontFamily.Monospace),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            // TASK-677 (GH #92): subtitle-sourced rows (a handed
                            // .srt/.vtt import, or a video's embedded track) are
                            // honestly labeled with their source: they are not
                            // ASR output and carry no model (AC#5).
                            if (remember(log.processingContext) {
                                    ProcessingContextConverter.isSubtitleSourced(log.processingContext)
                                }) {
                                Text(
                                    text = stringResource(R.string.logs_subtitle_sourced),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else {
                                // Model that produced the transcription (GH #45); null on pre-v4
                                // rows. Long external-import names wrap (TASK-495) instead of
                                // ellipsizing their tail.
                                log.modelName?.let { name ->
                                    Text(
                                        text = stringResource(R.string.logs_model_label, name),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            // TASK-820 (GH #128): the row-scoped auto-save
                            // outcome, persisted for every save attempt (the
                            // subtext rides only the share-only result
                            // notification, so the ROW is the durable surface).
                            // The derivation is the factory's shared
                            // saveOutcomeLine: the two surfaces cannot drift.
                            // TASK-909/904: the variant switch note moved to
                            // the result block (TASK-1339 AC#3c) so the mark
                            // sits beside the transcript it qualifies.
                            val outcomeMessage = ResultNotificationFactory.saveOutcomeMessage(
                                log.savedFolderName, log.savedFileName, log.saveFailureReason)
                            ResultNotificationFactory.saveOutcomeLineSpec(outcomeMessage)?.let { (res, args) ->
                                Text(
                                    text = stringResource(res, *args),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (outcomeMessage is ResultNotificationFactory.SaveOutcomeMessage.Failed) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                )
                            }
                            // TASK-583 (GH #110): error color: the text needs
                            // a human look even though delivery stands.
                            if (remember(log.processingContext) {
                                    ProcessingContextConverter.isRepetitionSuspected(log.processingContext)
                                }) {
                                Text(
                                    text = stringResource(R.string.warning_repetition_suspected),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                            if (showLanguageChip) {
                                LanguageChip(
                                    detected = log.detectedLanguage,
                                    pinned = log.languagePin,
                                    reRunLanguages = reRunLanguages,
                                    onReRunWithLanguage = onReRunWithLanguage,
                                    onOpenSetting = { onOpenLanguageSetting?.invoke() },
                                )
                            }
                            // TASK-1084: the voices re-run, on diarized rows
                            // only (the hint targets a wrong speaker COUNT).
                            // Gate = the row's CUES carry speaker labels: the
                            // stored result is raw text, the SPEAKER prefixes
                            // exist only in the annotated rendering
                            // (speakerAnnotated, non-null iff labeled).
                            if (speakerAnnotated != null) {
                                VoicesChip(
                                    taskId = log.taskId,
                                    onReRunWithCount = onReRunWithSpeakerCount,
                                    open = voicesTarget == log.taskId,
                                    onOpenChange = { open ->
                                        if (open) onOpenVoices(log.taskId) else onCancelVoices()
                                    })
                            }
                            // TASK-1060.6: the identify-speakers chip on an
                            // UNLABELED audio row, the voices chip's
                            // counterpart (labeled rows tune the count
                            // there; unlabeled ones gain labels here). The
                            // re-run is the ordinary retranscribe enqueue
                            // with the pass forced on for that one request
                            // (LogsViewModel.identifySpeakers): it
                            // re-decodes the audio, the same cost the
                            // windowed speaker arm already pays, and lands
                            // as a fresh row.
                            if (onIdentifySpeakers != null &&
                                showsIdentifySpeakersAction(log, speakerAnnotated)
                            ) {
                                RowChipButton(
                                    label = stringResource(R.string.identify_speakers),
                                    onClick = onIdentifySpeakers,
                                    modifier = Modifier.testTag(
                                        TestTags.historyIdentifySpeakers(log.taskId)),
                                )
                            }
                            // TASK-809 (GH #146) + TASK-1417 #1: the one-line
                            // language advisory, whole decision in
                            // [showsLanguageAdvisory] (pure, tested there).
                            val deviceLanguages = remember {
                                LocaleManager.phoneLocalesList(context)
                                    .mapNotNull { it.language.takeIf { l -> l.isNotBlank() } }
                            }
                            val deviceLang = deviceLanguages.firstOrNull()
                            // Every row field the decision reads is a key:
                            // the terminal write flips status, languagePin
                            // and processingContext on the SAME id, and a
                            // final result identical to the last interim
                            // text would otherwise keep a stale verdict
                            // cached from the PROCESSING composition.
                            val showAdvisory = remember(
                                log.id, log.type, log.status, log.processingContext,
                                log.languagePin, log.result, deviceLanguages, userLanguagePin,
                            ) {
                                showsLanguageAdvisory(log, userLanguagePin, deviceLanguages)
                            }
                            if (deviceLang != null && showAdvisory) {
                                // The endonym, like the chip right above
                                // (LanguageNames is the one owner of
                                // code-to-name resolution).
                                Text(
                                    text = stringResource(
                                        R.string.result_language_advisory,
                                        LanguageNames.nativeLanguageName(deviceLang)),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }

                        // Action buttons: compact icon-only actions tucked into the
                        // bottom corner of the card (no labels; localized
                        // contentDescription keeps them accessible). Icon-only also
                        // sidesteps the TASK-345 label-overflow class entirely.
                        // The labeled layout remains available as a user preference.
                        if (log.result.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(if (compactActions) 4.dp else 8.dp))
                            // TASK-840: the thin now-playing bar sits ABOVE the
                            // action row; a fixed height (NOT an intrinsic one),
                            // so the CappedTranscript 262142px class cannot
                            // apply. Rendered only for the one playing row.
                            if (playback != null && log.type == LogEntry.Type.AUDIO) {
                                PlaybackProgressBar(playback = playback, taskId = log.taskId)
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                // TASK-840 (GH #157 pt 1): play/pause with
                                // speed, hoisted to the tab-level controller.
                                if (playback != null && log.type == LogEntry.Type.AUDIO) {
                                    PlaybackControls(
                                        playback = playback,
                                        taskId = log.taskId,
                                        filePath = log.filePath,
                                        compact = compactActions,
                                        cuesJson = rowSegmentsJson ?: log.segments,
                                    )
                                }
                                // Re-transcribe button (audio entries with file)
                                if (onRetranscribe != null) {
                                    ResultActionButton(
                                        compact = compactActions,
                                        onClick = onRetranscribe,
                                        icon = Icons.Default.Refresh,
                                        labelRes = R.string.retranscribe
                                    )
                                }
                                // Copy button
                                ResultActionButton(
                                    compact = compactActions,
                                    // TASK-1122: the seam, not the display
                                    // string (spilled rows copy whole), and
                                    // the app-scoped launch, not the row's.
                                    onClick = {
                                        launchFullText(speakerAnnotated) { text ->
                                            copyTranscriptionToClipboard(context, text)
                                        }
                                    },
                                    icon = Icons.Default.ContentCopy,
                                    labelRes = R.string.copy,
                                    contentDescriptionRes = R.string.copy_transcription
                                )
                                // TASK-800 (GH #128 pt 3, maintainer UX
                                // direction): TWO share entries. The plain
                                // one shares text in a single tap (the
                                // reasonable default); the ellipsis one
                                // opens the format picker (timed/subtitle
                                // formats, the advanced path).
                                // TASK-1315: hoisted per-row open state (the ViewModel's
                                // single target taskId); the SPI can open and cancel, and the
                                // pick dispatch registers into the debug bridge while open.
                                val shareFormatOpen = shareFormatTarget == log.taskId
                                ResultActionButton(
                                    compact = compactActions,
                                    onClick = {
                                        launchFullText(speakerAnnotated) { text ->
                                            shareTranscription(context, text)
                                        }
                                    },
                                    icon = Icons.Default.Share,
                                    labelRes = R.string.share_transcription
                                )
                                if (advancedShareFormats) {
                                    ResultActionButton(
                                        compact = compactActions,
                                        onClick = { onOpenShareFormat(log.taskId) },
                                        icon = Icons.AutoMirrored.Filled.Send,
                                        labelRes = R.string.share_transcription_more,
                                        contentDescriptionRes = R.string.share_format_title
                                    )
                                }
                                if (shareFormatOpen) {
                                    // TASK-1315: the debug SPI's pick dispatch, registered
                                    // while THIS dialog is on screen (the closure carries the
                                    // row context the option buttons close over). Debug-gated
                                    // like the ToastCompat recording: release never writes
                                    // the bridge, and the same format-token semantics the
                                    // static options run (stored text, cue-derived timed).
                                    DisposableEffect(log.taskId) {
                                        if (com.antivocale.app.BuildConfig.DEBUG) {
                                            com.antivocale.app.testing.DialogSpiBridge.pickShareFormat = { format ->
                                                onCancelShareFormat()
                                                if (format == "original_audio") {
                                                    onShareOriginalAudio(log.filePath)
                                                } else {
                                                    shareInFormat(
                                                        rowScope, context,
                                                        com.antivocale.app.util.SubtitleFormatter.Format.valueOf(format),
                                                        { resolveFullText(null) },
                                                        rowSegmentsJson ?: log.segments, log.failedChunkCount)
                                                }
                                                true
                                            }
                                        }
                                        onDispose {
                                            // TASK-1338: gated like the
                                            // register write above, or the null
                                            // write alone keeps the bridge
                                            // reachable in release.
                                            if (com.antivocale.app.BuildConfig.DEBUG) {
                                                com.antivocale.app.testing.DialogSpiBridge.pickShareFormat = null
                                            }
                                        }
                                    }
                                    androidx.compose.material3.AlertDialog(
                                        modifier = TestTags.dialogRootTag(TestTags.DIALOG_SHARE_FORMAT),
                                        onDismissRequest = { onCancelShareFormat() },
                                        title = { Text(stringResource(R.string.share_format_title)) },
                                        text = {
                                            Column {
                                                // TASK-800 trial round 4 (maintainer report):
                                                // picking a timed format on a row without cues
                                                // silently delivered plain text (the fail-safe
                                                // gate). The picker now states the fact: timed
                                                // rows stay enabled (the gate also protects
                                                // failed-chunk rows) but a row with NO stored
                                                // cues gets the reason under its options.
                                                val hasCues = remember(rowSegmentsJson, log.segments) {
                                                    // Same source the dispatch reads: the list
                                                    // projection keeps log.segments null.
                                                    !(rowSegmentsJson ?: log.segments).isNullOrBlank()
                                                }
                                                // GH #223 (TASK-1195): the timed
                                                // subtitle arms carry the row's
                                                // audio path so a real-named row
                                                // shares under the audio stem
                                                // (no new entries for them).
                                                listOf(
                                                    Triple(R.string.share_format_txt, com.antivocale.app.util.SubtitleFormatter.Format.TXT, false),
                                                    Triple(R.string.share_format_timed, com.antivocale.app.util.SubtitleFormatter.Format.TXT_TIMED, false),
                                                    Triple(R.string.share_format_srt, com.antivocale.app.util.SubtitleFormatter.Format.SRT, true),
                                                    Triple(R.string.share_format_srt_word, com.antivocale.app.util.SubtitleFormatter.Format.SRT_WORD, true),
                                                    Triple(R.string.share_format_vtt, com.antivocale.app.util.SubtitleFormatter.Format.VTT, true),
                                                ).forEach { (labelRes, fmt, stemNaming) ->
                                                    ShareFormatOption(
                                                        label = stringResource(labelRes),
                                                    ) {
                                                        onCancelShareFormat()
                                                        // The STORED transcript (review F1): the txt
                                                        // exits re-derive the speaker-annotated form;
                                                        // timed formats are cue-derived regardless.
                                                        shareInFormat(
                                                            rowScope, context, fmt,
                                                            { resolveFullText(null) },
                                                            rowSegmentsJson ?: log.segments, log.failedChunkCount,
                                                            audioStemSourcePath = if (stemNaming) log.filePath else null)
                                                    }
                                                }
                                                // GH #185: the audio-derived txt file names,
                                                // offered only when the row's audio file is
                                                // known (a text entry has nothing to name
                                                // after; the options above stand). The label
                                                // previews the exact name the share carries.
                                                remember(log.filePath) {
                                                    com.antivocale.app.util.ExportFileNamer.txtFileName(
                                                        log.filePath, com.antivocale.app.util.ExportFileNamer.Scheme.AUDIO_NAME) to
                                                        com.antivocale.app.util.ExportFileNamer.txtFileName(
                                                            log.filePath, com.antivocale.app.util.ExportFileNamer.Scheme.AUDIO_NAME_DATE)
                                                }.let { (plainName, datedName) ->
                                                    listOfNotNull(
                                                        plainName?.let {
                                                            R.string.share_format_txt_file_audio_name to it },
                                                        datedName?.let {
                                                            R.string.share_format_txt_file_audio_name_date to it },
                                                    ).forEach { (labelRes, fileName) ->
                                                        ShareFormatOption(
                                                            label = stringResource(labelRes, fileName),
                                                        ) {
                                                            onCancelShareFormat()
                                                            shareInFormat(
                                                                rowScope, context,
                                                                com.antivocale.app.util.SubtitleFormatter.Format.TXT,
                                                                { resolveFullText(null) },
                                                                rowSegmentsJson ?: log.segments, log.failedChunkCount,
                                                                outputFileName = fileName)
                                                        }
                                                    }
                                                }
                                                // GH #223 (TASK-1195): the timed-text
                                                // FILE arm the reporter asked for.
                                                // The preview resolves through
                                                // SubtitleFormatter.resolvedFormat on
                                                // the PARSED cue list (the same input
                                                // the dispatch parses), off-main like
                                                // the readability probe below: a
                                                // previewed name and the delivered
                                                // file cannot disagree about the
                                                // degradation, and a huge cue list
                                                // never parses on main. The option
                                                // stands only where the row's audio
                                                // has a real name.
                                                var timedPreviewName by remember { mutableStateOf<String?>(null) }
                                                LaunchedEffect(
                                                    shareFormatOpen, log.filePath,
                                                    rowSegmentsJson, log.segments, log.failedChunkCount
                                                ) {
                                                    if (!shareFormatOpen) return@LaunchedEffect
                                                    timedPreviewName =
                                                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                                            val segments = com.antivocale.app.data.local.TimedSegmentsConverter.fromJson(
                                                                rowSegmentsJson ?: log.segments)
                                                            val resolved = com.antivocale.app.util.SubtitleFormatter.resolvedFormat(
                                                                com.antivocale.app.util.SubtitleFormatter.Format.TXT_TIMED,
                                                                segments, log.failedChunkCount)
                                                            com.antivocale.app.util.ExportFileNamer.shareStemFileName(
                                                                log.filePath, resolved)
                                                        }
                                                }
                                                timedPreviewName?.let { timedFileName ->
                                                    ShareFormatOption(
                                                        label = stringResource(
                                                            R.string.share_format_txt_timed_file_audio_name,
                                                            timedFileName),
                                                    ) {
                                                        onCancelShareFormat()
                                                        // The EXPLICIT name arm (like the
                                                        // GH#185 options above): the user
                                                        // picked a file, so the previewed
                                                        // name ships as-is even when the
                                                        // fail-safe degrades the body to
                                                        // plain text (the preview already
                                                        // accounted for that degradation).
                                                        shareInFormat(
                                                            rowScope, context,
                                                            com.antivocale.app.util.SubtitleFormatter.Format.TXT_TIMED,
                                                            { resolveFullText(null) },
                                                            rowSegmentsJson ?: log.segments, log.failedChunkCount,
                                                            outputFileName = timedFileName)
                                                    }
                                                }
                                                // TASK-1114 (GH #194): the
                                                // original audio itself,
                                                // offered only while the
                                                // stored source is actually
                                                // readable (reachability is
                                                // checked off-main when the
                                                // dialog opens; a wiped or
                                                // text-only row just omits
                                                // the option). While the
                                                // probe is in flight the
                                                // option renders disabled
                                                // so the list of choices
                                                // never reflows.
                                                var audioReachable by remember { mutableStateOf<Boolean?>(null) }
                                                LaunchedEffect(shareFormatOpen, log.filePath) {
                                                    if (shareFormatOpen) {
                                                        audioReachable = com.antivocale.app.util.SharedAudioHandler.isAudioReadable(
                                                            context, log.filePath)
                                                    }
                                                }
                                                when (audioReachable) {
                                                    null -> ShareFormatOption(
                                                        label = stringResource(R.string.share_format_original_audio),
                                                        enabled = false,
                                                        onClick = {})
                                                    true -> ShareFormatOption(
                                                        label = stringResource(R.string.share_format_original_audio)
                                                    ) {
                                                        onCancelShareFormat()
                                                        onShareOriginalAudio(log.filePath)
                                                    }
                                                    false -> {}
                                                }
                                                if (!hasCues) {
                                                    Text(
                                                        stringResource(R.string.share_format_no_cues),
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    )
                                                }
                                            }
                                        },
                                        confirmButton = {},
                                        dismissButton = {
                                            TextButton(onClick = { onCancelShareFormat() }) {
                                                Text(stringResource(android.R.string.cancel))
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }
                    LogEntry.Status.ERROR -> {
                        // TASK-568: a failed long run keeps whatever was
                        // transcribed before the stream died (the streaming
                        // catches persist it); show it with a partial
                        // qualifier and, when the failure point is known,
                        // the decoded-of-total line. Empty result renders
                        // exactly as before.
                        if (log.result.isNotEmpty()) {
                            // The salvaged transcript is the run's only
                            // output: the shared block gives it the copy
                            // affordance the summary blocks have (GH #72
                            // rationale), not just a rendered Text.
                            LabeledTranscriptBlock(
                                label = stringResource(R.string.partial_transcript_label),
                                copyLabelRes = R.string.copy,
                                text = log.result,
                                searchQuery = searchQuery,
                            )
                            if (log.durationMs > 0) {
                                Spacer(modifier = Modifier.height(4.dp))
                                DecodedOfTotalFormat
                                    .format(context, log.durationMs / 1000.0, log.audioDurationSeconds)
                                    ?.let {
                                        Text(
                                            text = it,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                        }
                        Text(
                            text = stringResource(R.string.logs_error_label),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = log.errorMessage ?: stringResource(R.string.logs_unknown_error),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.3f),
                                    shape = MaterialTheme.shapes.small
                                )
                                .padding(8.dp)
                        )
                        // TASK-570: the structured diagnostics line (backend,
                        // provider, version, chunk coverage, durations) so a
                        // screenshot of the failure is actionable alone. The
                        // JSON parse is remembered: list recompositions are
                        // frequent (every interim write re-emits the flow).
                        val renderedDiagnostics = remember(log.failureContext) {
                            FailureContextJson.render(FailureContextJson.fromJson(log.failureContext))
                        }
                        renderedDiagnostics?.let { rendered ->
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = rendered,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    LogEntry.Status.QUEUED -> {
                        QueuedStatusLabel()
                    }
                    // TASK-1037 phase 4: PAUSED keeps the PROCESSING body
                    // (interim text over the cap) but carries its own label
                    // and the Resume action row below.
                    LogEntry.Status.PROCESSING, LogEntry.Status.PAUSED -> {
                        if (log.result.isNotEmpty()) {
                            if (log.status == LogEntry.Status.PAUSED) {
                                PausedStatusLabel()
                            } else {
                                // Interim transcription text during progressive VAD transcription
                                Text(
                                    text = stringResource(R.string.transcription_started),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            // TASK-506 /simplify F-A: the interim streaming
                            // result is the exact surface where a repetition
                            // loop grows; same cap as the completed result.
                            CappedTranscriptText(
                                text = log.result,
                                searchQuery = searchQuery,
                                container = MaterialTheme.colorScheme.primaryContainer,
                                onAutoSaveHintClick = onNavigateToSettings,
                            )
                        } else {
                            SkeletonTranscriptionCard()
                            Spacer(modifier = Modifier.height(8.dp))
                        }
                        // TASK-1037 phase 4: the batch controls. Pause on a
                        // pausable in-flight session row; Resume on a parked
                        // one (the parked row keeps its Cancel affordance:
                        // it closes the session as partial).
                        if (onPause != null || onResume != null) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                onResume?.let { resume ->
                                    TextButton(onClick = resume) {
                                        Icon(
                                            Icons.Default.PlayArrow,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(stringResource(R.string.session_resume_action))
                                    }
                                }
                                onPause?.let { pause ->
                                    TextButton(onClick = pause) {
                                        Icon(
                                            Icons.Default.Pause,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(stringResource(R.string.session_pause_action))
                                    }
                                }
                            }
                        }
                        // PiP button — only on devices that support PiP
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                TextButton(onClick = {
                                    (context as? MainActivity)?.enterPipMode()
                                }) {
                                    Icon(
                                        Icons.Default.PictureInPictureAlt,
                                        contentDescription = stringResource(R.string.pip_enter_description),
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(stringResource(R.string.pip_enter_button))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// Format relative time: "5 min ago", "Yesterday 14:32", "Mar 2, 14:32"
private fun formatRelativeTime(timestamp: Long, context: Context): String {
    val now = System.currentTimeMillis()
    // Clamp future timestamps (clock skew, imported data) to "now": a negative
    // diff fell into the seconds branch and rendered raw "-46213s ago"
    // (maintainer trial 2026-09-13, TASK-507).
    val diff = (now - timestamp).coerceAtLeast(0)
    val locale = context.resources.configuration.locales.get(0)
    return when {
        diff < 60_000 -> context.getString(R.string.time_seconds_ago, diff / 1000)
        diff < 3_600_000 -> context.getString(R.string.time_minutes_ago, diff / 60_000)
        diff < 86_400_000 -> context.getString(R.string.time_hours_ago, diff / 3_600_000)
        else -> {
            val date = Date(timestamp)
            val today = Date(now)
            val cal1 = Calendar.getInstance().apply { time = date }
            val cal2 = Calendar.getInstance().apply { time = today }
            val timeFormat = SimpleDateFormat("HH:mm", locale)
            if (cal1.get(Calendar.DAY_OF_YEAR) == cal2.get(Calendar.DAY_OF_YEAR) - 1) {
                context.getString(R.string.yesterday, timeFormat.format(date))
            } else {
                SimpleDateFormat("MMM d, HH:mm", locale).format(date)
            }
        }
    }
}

// Format full timestamp: "Today 14:32" or "Mar 2, 14:32"; day-only (TASK-1316):
// "Today" or "Mar 2", a date with NO time leg (never midnight, never an
// invented hour). A day-only value is the day's UTC START: its calendar day
// is read back in UTC (code-review finding: a device-zone read shifts the
// DATE by one after travel, and the day is the entire payload), while the
// "today" comparison stays the user's own day.
internal fun formatFullTimestamp(timestamp: Long, context: Context, dayOnly: Boolean = false): String {
    val date = Date(timestamp)
    val now = Date(System.currentTimeMillis())
    val dayCal = Calendar.getInstance().apply {
        time = date
        if (dayOnly) timeZone = java.util.TimeZone.getTimeZone("UTC")
    }
    val nowCal = Calendar.getInstance().apply { time = now }
    val locale = context.resources.configuration.locales.get(0)
    return if (dayCal.get(Calendar.DAY_OF_YEAR) == nowCal.get(Calendar.DAY_OF_YEAR) &&
        dayCal.get(Calendar.YEAR) == nowCal.get(Calendar.YEAR)) {
        if (dayOnly) context.getString(R.string.today)
        else "${context.getString(R.string.today)} ${SimpleDateFormat("HH:mm", locale).format(date)}"
    } else {
        if (dayOnly) SimpleDateFormat("MMM d", locale)
            .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
            .format(date)
        else SimpleDateFormat("MMM d, HH:mm", locale).format(date)
    }
}

// Get preview text with ellipsis
private fun getPreviewText(text: String, maxLength: Int = 50): String {
    // TASK-598 F15: a speaker-annotated transcript is one turn per line, so
    // the preview shows its first turn; plain transcripts are single-line
    // and the cut changes nothing for them.
    val firstLine = text.substringBefore('\n')
    if (firstLine.length <= maxLength) return firstLine
    return firstLine.take(maxLength) + "…"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LogEntryWithSwipe(
    log: LogEntry,
    searchQuery: String,
    isExpandedProvider: () -> Boolean,
    swipeActionMode: String,
    revealedLogIdProvider: () -> String?,
    onRevealedLogIdChange: (String?) -> Unit,
    onExpandChange: (Boolean) -> Unit,
    onSwipeCollapse: () -> Unit = {},
    onDeleted: (LogEntry) -> Unit,
    onDeleteLog: (String) -> Unit,
    viewModel: LogsViewModel,
    playback: ResultPlaybackController? = null,
    onRetranscribe: (() -> Unit)? = null,
    compactActions: Boolean = PreferencesManager.DEFAULT_COMPACT_RESULT_ACTIONS,
    advancedShareFormats: Boolean = PreferencesManager.DEFAULT_ADVANCED_SHARE_FORMATS,
    /** TASK-1125 tranche 6: the entity-chips master switch, tab-hoisted. */
    entityChipsEnabled: Boolean = PreferencesManager.DEFAULT_ENTITY_CHIPS_ENABLED,
    showLanguageChip: Boolean = PreferencesManager.DEFAULT_LANGUAGE_CHIP_ENABLED,
    /** TASK-1417 #1: the user's CURRENT decode-language preference, hoisted
     *  to the tab like the flags above (one collector, not one per row). No
     *  default, like the item's own param below: a call site that forgets
     *  the pass-through re-arms the advisory for pinned users silently. */
    userLanguagePin: String,
    reRunLanguages: Set<String> = emptySet(),
    showTechnicalDetails: Boolean = PreferencesManager.DEFAULT_SHOW_TECHNICAL_DETAILS,
    /** TASK-939: the word-tap seek read-along gate; default OFF. */
    wordTapSeek: Boolean = PreferencesManager.DEFAULT_WORD_TAP_SEEK,
    minuteTick: Long = 0L,
    onNavigateToSettings: (() -> Unit)? = null,
    onOpenLanguageSetting: (() -> Unit)? = null,
    /** TASK-1037 phase 4: the live pausable stint's task id (tab-hoisted). */
    pausableTaskId: String? = null,
    /** TASK-1315: the pickers' open targets (this row's taskId when its
     *  dialog is up), tab-hoisted like pausableTaskId. */
    shareFormatTarget: String? = null,
    voicesTarget: String? = null,
) {
    val context = LocalContext.current
    // TASK-546/546-AC3/616 + TASK-898: the three tab-wide flags arrive as
    // parameters, hoisted to the tab (per-row collection churned three
    // collectors per recycled row and recomposed all visible rows on any
    // emission).
    // TASK-599: the row's annotated transcript is collected HERE (the item
    // stays stateless) from the ViewModel's cached per-row flow: no
    // cold-flow-per-recomposition, no flash of unlabeled text, no JSON
    // parse on the composition thread.
    // TASK-598 F15: collected for every composed row, not only the expanded
    // one, because the collapsed one-line preview derives from the annotated
    // form too; WhileSubscribed still stops the query once the row leaves
    // composition.
    val speakerAnnotated = viewModel.speakerAnnotatedFlow(log.id).collectAsState().value
    // TASK-595 F5: the first-pass transcript rides the same lean per-row
    // flow (it left the list projections); collected here, handed down.
    val firstPassTranscript = if (isExpandedProvider()) {
        viewModel.firstPassFlow(log.id).collectAsState().value
    } else {
        null
    }
    // TASK-1132: the raw pre-punctuation original rides the same lean
    // per-row flow (it left the list projection with the other heavy
    // payloads; a marathon row's raw is multi-MB and walls the window).
    val rawOriginal = if (isExpandedProvider()) {
        viewModel.rawTranscriptFlow(log.id).collectAsState().value
    } else {
        null
    }
    // TASK-800: the row's raw cues for the Share-as formats (the list
    // projection keeps the column null; same lean read as firstPass).
    val rowSegmentsJson = if (isExpandedProvider()) {
        viewModel.segmentsFlow(log.id).collectAsState().value
    } else {
        null
    }
    // TASK-601 via TASK-599: the first-pass header's display name, derived
    // here (remembered; the registry lookup rebuilds external descriptors
    // and the list re-emits on every interim write) and handed down as a
    // string: the item stays stateless.
    val firstPassLabel = if (firstPassTranscript != null) {
        // Gated on the transcript actually existing (review F1): the parse
        // and the registry lookup run only for rows that render the block,
        // not for every row entering composition.
        remember(log.processingContext) {
            viewModel.fastBackendDisplayName(
                ProcessingContextConverter.fromJson(log.processingContext)?.refinementPhase?.backendId,
            )
        } ?: ""
    } else {
        ""
    }
    if (SwipeActionMode.from(swipeActionMode) == SwipeActionMode.REVEAL) {
        val revealState = rememberSwipeToRevealState()

        LaunchedEffect(log.id, revealState.isRevealed) {
            if (revealState.isRevealed && revealedLogIdProvider() != log.id) {
                onRevealedLogIdChange(log.id)
            }
        }
        LaunchedEffect(log.id) {
            val revealed = revealedLogIdProvider()
            if (revealed != null && revealed != log.id && revealState.isRevealed) {
                revealState.reset()
            }
        }

        val colorScheme = MaterialTheme.colorScheme
        // Keyed into the remember so a locale change rebuilds the actions.
        val copyLabel = stringResource(R.string.swipe_action_copy_description)
        val shareLabel = stringResource(R.string.swipe_action_share_description)
        val deleteLabel = stringResource(R.string.swipe_action_delete_description)
        val actions = remember(log.id, log.status, log.result, speakerAnnotated, colorScheme, copyLabel, shareLabel, deleteLabel) {
            buildSwipeActions(
                log = log,
                context = context,
                viewModel = viewModel,
                speakerAnnotated = speakerAnnotated,
                onDeleted = onDeleted,
                copyLabel = copyLabel,
                shareLabel = shareLabel,
                deleteLabel = deleteLabel,
                colors = colorScheme
            )
        }
        SwipeToRevealBox(
            state = revealState,
            actions = actions,
            onSwipeStart = {
                if (isExpandedProvider()) onSwipeCollapse()
            }
        ) {
            LogEntryItem(
                log = log,
                speakerAnnotated = speakerAnnotated,
                firstPassLabel = firstPassLabel,
                firstPassTranscript = firstPassTranscript,
                rawOriginal = rawOriginal,
                rowSegmentsJson = rowSegmentsJson,
                searchQuery = searchQuery,
                expanded = isExpandedProvider(),
                onExpandChange = { expanded ->
                    if (revealState.isRevealed) {
                        revealState.reset()
                    } else {
                        onExpandChange(expanded)
                    }
                },
                playback = playback,
                onRetranscribe = onRetranscribe,
                onCancel = { cancelTask(context, log.taskId) },
                onPause = if (log.taskId == pausableTaskId) {
                    { pauseTask(context, log.taskId) }
                } else null,
                onResume = if (log.status == LogEntry.Status.PAUSED) {
                    { resumeTask(context, log.taskId) }
                } else null,
                onDelete = { onDeleted(log); viewModel.deleteLog(log.id) },
                compactActions = compactActions,
                advancedShareFormats = advancedShareFormats,
                entityChipsEnabled = entityChipsEnabled,
                entityChipsOf = viewModel::entityChipsOf,
                shareFormatTarget = shareFormatTarget,
                onOpenShareFormat = viewModel::openShareFormatPicker,
                onCancelShareFormat = viewModel::cancelShareFormatPicker,
                voicesTarget = voicesTarget,
                onOpenVoices = viewModel::openVoicesPicker,
                onCancelVoices = viewModel::cancelVoicesPicker,
                onNavigateToSettings = onNavigateToSettings,
                onOpenLanguageSetting = onOpenLanguageSetting,
                showLanguageChip = showLanguageChip,
                userLanguagePin = userLanguagePin,
                reRunLanguages = reRunLanguages,
                onReRunWithLanguage = { code -> viewModel.reTranscribeWithLanguage(log, code, context) },
                onReRunWithSpeakerCount = { k -> viewModel.reTranscribeWithSpeakerCount(log, k, context) },
                onIdentifySpeakers = { viewModel.identifySpeakers(log, context) },
                onShareOriginalAudio = viewModel::shareOriginalAudio,
                resolveFullText = { annotated -> viewModel.fullTextOf(log, annotated) },
                launchFullText = { annotated, onReady ->
                    viewModel.launchFullText(log, annotated, onReady)
                },
                showTechnicalDetails = showTechnicalDetails,
                wordTapSeek = wordTapSeek,
                        minuteTick = minuteTick,
            )
        }
    } else {
        val dismissState = rememberSwipeToDismissBoxState(
            confirmValueChange = {
                if (it == SwipeToDismissBoxValue.EndToStart) {
                    onDeleted(log)
                    onDeleteLog(log.id)
                    true
                } else false
            }
        )
        SwipeToDismissBox(
            state = dismissState,
            backgroundContent = {
                val color by animateColorAsState(
                    if (dismissState.currentValue == SwipeToDismissBoxValue.EndToStart ||
                        dismissState.targetValue == SwipeToDismissBoxValue.EndToStart
                    ) MaterialTheme.colorScheme.errorContainer
                    else MaterialTheme.colorScheme.surface,
                    label = "swipe_bg"
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(color)
                        .padding(horizontal = 20.dp),
                    contentAlignment = Alignment.CenterEnd
                ) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = stringResource(R.string.logs_delete_entry),
                        tint = MaterialTheme.colorScheme.onErrorContainer
                    )
                }
            },
            enableDismissFromStartToEnd = false
        ) {
            LogEntryItem(
                log = log,
                speakerAnnotated = speakerAnnotated,
                firstPassLabel = firstPassLabel,
                firstPassTranscript = firstPassTranscript,
                rawOriginal = rawOriginal,
                rowSegmentsJson = rowSegmentsJson,
                searchQuery = searchQuery,
                expanded = isExpandedProvider(),
                onExpandChange = onExpandChange,
                playback = playback,
                onRetranscribe = onRetranscribe,
                onCancel = { cancelTask(context, log.taskId) },
                onPause = if (log.taskId == pausableTaskId) {
                    { pauseTask(context, log.taskId) }
                } else null,
                onResume = if (log.status == LogEntry.Status.PAUSED) {
                    { resumeTask(context, log.taskId) }
                } else null,
                onDelete = { onDeleted(log); onDeleteLog(log.id) },
                compactActions = compactActions,
                advancedShareFormats = advancedShareFormats,
                entityChipsEnabled = entityChipsEnabled,
                entityChipsOf = viewModel::entityChipsOf,
                shareFormatTarget = shareFormatTarget,
                onOpenShareFormat = viewModel::openShareFormatPicker,
                onCancelShareFormat = viewModel::cancelShareFormatPicker,
                voicesTarget = voicesTarget,
                onOpenVoices = viewModel::openVoicesPicker,
                onCancelVoices = viewModel::cancelVoicesPicker,
                onNavigateToSettings = onNavigateToSettings,
                onOpenLanguageSetting = onOpenLanguageSetting,
                showLanguageChip = showLanguageChip,
                userLanguagePin = userLanguagePin,
                reRunLanguages = reRunLanguages,
                onReRunWithLanguage = { code -> viewModel.reTranscribeWithLanguage(log, code, context) },
                onReRunWithSpeakerCount = { k -> viewModel.reTranscribeWithSpeakerCount(log, k, context) },
                onIdentifySpeakers = { viewModel.identifySpeakers(log, context) },
                onShareOriginalAudio = viewModel::shareOriginalAudio,
                resolveFullText = { annotated -> viewModel.fullTextOf(log, annotated) },
                launchFullText = { annotated, onReady ->
                    viewModel.launchFullText(log, annotated, onReady)
                },
                showTechnicalDetails = showTechnicalDetails,
                wordTapSeek = wordTapSeek,
                        minuteTick = minuteTick,
            )
        }
    }
}

@Composable
private fun ConversationGroupHeader(
    appName: String,
    count: Int,
    lastTimestamp: Long,
    expanded: Boolean,
    onToggle: () -> Unit
) {
    // TASK-566 follow-up: the brand ramp step shared with the date
    // headers, so a collapsed conversation group reads as a section.
    CollapsibleGroupHeader(
        title = appName.ifBlank { stringResource(R.string.conversation_group_unknown) },
        count = count,
        lastTimestamp = lastTimestamp,
        expanded = expanded,
        onToggle = onToggle,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        metaColor = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
    )
}

/**
 * The shared collapsible section-header skeleton (737 review F5: the
 * conversation and sender headers were two hand-maintained copies; the
 * a11y contract and the TASK-345/TASK-507 layout rules live here once).
 * The section and its sender sub-sections differ only in the container
 * step, the meta tint, and the indent, which are explicit parameters.
 */
@Composable
private fun CollapsibleGroupHeader(
    title: String,
    count: Int,
    lastTimestamp: Long,
    expanded: Boolean,
    onToggle: () -> Unit,
    containerColor: Color,
    metaColor: Color,
    modifier: Modifier = Modifier,
    iconSize: Dp = 20.dp,
    rowVerticalPadding: Dp = 8.dp,
) {
    val context = LocalContext.current
    // TASK-384: clickable Surface has no role; announce expand/collapse state to talkback
    val toggleStateDescription = stringResource(
        if (expanded) R.string.a11y_collapse else R.string.a11y_expand
    )
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .semantics {
                role = Role.Button
                stateDescription = toggleStateDescription
            },
        color = containerColor,
        shape = MaterialTheme.shapes.small,
        onClick = onToggle
    ) {
        Row(
            modifier = Modifier
                .padding(horizontal = 12.dp, vertical = rowVerticalPadding)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                if (expanded) Icons.Default.KeyboardArrowDown else Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                modifier = Modifier.size(iconSize),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium,
                // Locale-safe: ellipsize before the count/timestamp column (TASK-345).
                // TASK-507: the ONLY weighted child. The previous pair (this
                // one fill=false + a weighted spacer) leaked the name's
                // unused share past the row end under Arrangement.Start, so
                // the timestamp floated left by (share/2 - nameWidth):
                // short group names visibly misaligned the times across rows.
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = pluralStringResource(R.plurals.conversation_group_count, count, count),
                style = MaterialTheme.typography.labelSmall,
                color = metaColor
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = formatRelativeTime(lastTimestamp, context),
                style = MaterialTheme.typography.labelSmall,
                color = metaColor
            )
            Spacer(modifier = Modifier.width(4.dp))
        }
    }
}

/**
 * TASK-737: the sender sub-section header. One step lighter than the app
 * section (surfaceContainer under its surfaceContainerHigh) and indented,
 * so the nesting reads without a third color family.
 */
@Composable
private fun SenderGroupHeader(
    senderName: String,
    count: Int,
    lastTimestamp: Long,
    expanded: Boolean,
    onToggle: () -> Unit
) {
    CollapsibleGroupHeader(
        title = senderName,
        count = count,
        lastTimestamp = lastTimestamp,
        expanded = expanded,
        onToggle = onToggle,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        metaColor = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 24.dp, top = 2.dp, bottom = 2.dp, end = 8.dp),
        iconSize = 18.dp,
        rowVerticalPadding = 6.dp,
    )
}

private fun groupLogsByConversation(
    logs: List<LogEntry>,
    context: Context
): List<ConversationGroup> {
    return logs
        .groupBy { it.sourcePackageName }
        .map { (packageName, entries) ->
            val sorted = entries.sortedByDescending { it.timestamp }
            // TASK-737: split the section by the sender fact; `sorted` is
            // newest-first, and groupBy preserves encounter order, so each
            // sender's rows and the unlabeled remainder stay chronological.
            val (labeled, unlabeled) = sorted.partition { !it.senderName.isNullOrBlank() }
            val senderGroups = labeled
                .groupBy { it.senderName!! }
                .map { (sender, senderEntries) -> SenderGroup(sender, senderEntries) }
                .sortedByDescending { it.logs.first().timestamp }
            ConversationGroup(
                packageName = packageName,
                appName = packageName?.let { AppInfoUtils.getAppName(context, it) }
                    ?: context.getString(R.string.conversation_group_unknown),
                logs = sorted,
                senderGroups = senderGroups,
                unlabeledLogs = unlabeled
            )
        }
        .sortedByDescending { it.logs.first().timestamp }
}

/** The shared surface of the expanded card's secondary blocks, so the
 *  transcript blocks and the skip-note caption cannot drift apart. */
@Composable
private fun Modifier.transcriptBlockSurface(
    color: Color = MaterialTheme.colorScheme.surfaceVariant,
): Modifier = this
    .fillMaxWidth()
    .background(color.copy(alpha = 0.3f), shape = MaterialTheme.shapes.small)
    .padding(8.dp)

/** The single skip-reason-token to caption mapping (TASK-494); unknown or
 *  null tokens render nothing, pre-v7 rows stay silent. */
/** The shared row-caption shape for skip reasons (reuse round 2026-12-07:
 *  the summary and speaker blocks were byte-identical). */
@Composable
private fun SkipCaption(captionRes: Int) {
    Spacer(modifier = Modifier.height(8.dp))
    Text(
        text = stringResource(captionRes),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.transcriptBlockSurface()
    )
}

private fun summarySkipCaptionRes(reason: String?): Int? = when (reason) {
    SummaryPolicy.SKIP_REASON_GUARDS -> R.string.summary_skipped_guard
    SummaryPolicy.SKIP_REASON_CONTEXT -> R.string.summary_skipped_context
    SummaryPolicy.SKIP_REASON_NO_MODEL -> R.string.summary_skipped_no_model
    SummaryPolicy.SKIP_REASON_FAILED -> R.string.summary_skipped_failed
    SummaryPolicy.SKIP_REASON_TIMEOUT -> R.string.summary_skipped_timeout
    else -> null
}

/** TASK-1058: one caption per skip token, so a new token cannot render
 *  silently as nothing. */
private fun speakerSkipCaptionRes(reason: String?): Int? = when (reason) {
    SpeakerTimeline.SKIP_NO_TIMELINE -> R.string.speaker_skipped_no_timeline
    SpeakerTimeline.SKIP_NATIVE_LABELS -> R.string.speaker_skipped_native_labels
    SpeakerTimeline.SKIP_MEMORY_BUDGET -> R.string.speaker_skipped_memory_budget
    SpeakerTimeline.SKIP_RESUMED_STINT -> R.string.speaker_skipped_resumed_stint
    SpeakerTimeline.SKIP_PASS_FAILED -> R.string.speaker_skipped_pass_failed
    else -> null
}

/** TASK-1148: the refinement-skip twin of the 1058 rule. The dual-refinement
 *  lane persists one stable token per failure shape; every token maps to a
 *  caption, so a new token cannot render silently as nothing (and the
 *  fast-pass delivery is never presented as the selected model's work). */
internal fun refinementSkipCaptionRes(reason: String?): Int? = when (reason) {
    DualRefinementPolicy.SKIP_REFINE_LOAD_FAILED -> R.string.refinement_skipped_load_failed
    DualRefinementPolicy.SKIP_REFINE_INFERENCE_FAILED -> R.string.refinement_skipped_inference_failed
    DualRefinementPolicy.SKIP_REFINE_LOOP -> R.string.refinement_skipped_loop
    DualRefinementPolicy.SKIP_REFINE_COLLAPSED -> R.string.refinement_skipped_collapse
    else -> null
}


/**
 * TASK-546: the language fact of a result, visible (the detection-failure
 * class used to be invisible). Shows the backend-reported language when the
 * run auto-detected, the pin when it was forced; tapping opens the facts and
 * the path to the language setting (the recovery arm: pin there, then
 * re-transcribe the same audio). Hidden entirely when neither fact exists
 * (old rows, text entries) or via the Settings toggle (maintainer directive).
 *
 * TASK-546 AC3: the dialog's second recovery arm, "re-run with a language",
 * a TRANSIENT per-request override (distinct from pinning in Settings, which
 * stays the confirm action). The neutral action renders only when the active
 * backend's offered set is non-empty; otherwise the dialog stays facts-only.
 */
@Composable
private fun LanguageChip(
    detected: String?,
    pinned: String?,
    /** TASK-546 AC3: the languages the ACTIVE backend conditions on; empty hides the neutral action. */
    reRunLanguages: Set<String>,
    /** TASK-546 AC3: re-run this row's audio with the chosen language. */
    onReRunWithLanguage: (String) -> Unit,
    onOpenSetting: () -> Unit,
) {
    val autoDetected = pinned == null || pinned == "auto"
    val code = if (autoDetected) detected else pinned
    if (code.isNullOrBlank()) return
    // TASK-546 AC3: null = hidden; one mode variable instead of two booleans
    // (the hidden/facts/pick space has no fourth state).
    var mode by remember { mutableStateOf<LanguageChipMode?>(null) }
    RowChipButton(
        label = LanguageNames.nativeLanguageName(code) + (if (!autoDetected) "" else " *"),
        onClick = { mode = LanguageChipMode.Facts },
    )
    if (mode != null) {
        // TASK-546 AC3: the SAME picker model the Settings card renders
        // (sentinel-first, locale-collated native names), built from the
        // repository-owned offered set; presentation cannot drift from Settings.
        val context = LocalContext.current
        val picker = remember(reRunLanguages) {
            transcriptionPickerFor(
                reRunLanguages,
                LocaleManager.effectiveLocale(),
                phoneLanguage = LocaleManager.phoneLanguage(context),
            )
        }
        AlertDialog(
            onDismissRequest = { mode = null },
            title = { Text(stringResource(
                if (mode == LanguageChipMode.Pick) R.string.language_chip_re_run
                else R.string.language_chip_dialog_title)) },
            text = {
                if (mode == LanguageChipMode.Facts) {
                    Column {
                        Text(
                            if (autoDetected)
                                stringResource(
                                    R.string.language_chip_detected_body,
                                    LanguageNames.nativeLanguageName(detected ?: code))
                            else
                                stringResource(
                                    R.string.language_chip_pinned_body,
                                    LanguageNames.nativeLanguageName(code))
                        )
                        // TASK-546 AC3: the neutral action, full-width below the
                        // facts (M3 dialogs carry two button slots, both taken).
                        // A SINGLE offered language hides the arm too: a
                        // single-language variant (Distil-IT) forces its own
                        // code at the engine regardless of the config, so the
                        // re-run could reload the recognizer and pin a
                        // language that never governed the decode (review F1).
                        if (reRunLanguages.size > 1) {
                            Spacer(modifier = Modifier.height(8.dp))
                            TextButton(
                                onClick = { mode = LanguageChipMode.Pick },
                                contentPadding = PaddingValues(horizontal = 8.dp),
                                modifier = Modifier.align(Alignment.Start)
                            ) { Text(stringResource(R.string.language_chip_re_run)) }
                        }
                    }
                } else {
                    // Capped and scrollable: the Whisper multilingual variant
                    // offers ~100 codes and a dialog's text slot never scrolls
                    // by itself, so the tail would be unreachable.
                    Column(
                        modifier = Modifier
                            .heightIn(max = 384.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        picker.options.forEach { option ->
                            DropdownMenuItem(
                                text = { Text(languageOptionLabel(option.code, transcriptionSentinelLabels, picker.optionByCode)) },
                                onClick = {
                                    mode = null
                                    onReRunWithLanguage(option.code)
                                },
                            )
                        }
                    }
                }
            },
            confirmButton = {
                // Picker mode acts on selection; Cancel (dismiss slot) is its only button.
                if (mode == LanguageChipMode.Facts) {
                    TextButton(onClick = {
                        mode = null
                        onOpenSetting()
                    }) { Text(stringResource(R.string.language_chip_open_setting)) }
                }
            },
            dismissButton = {
                TextButton(onClick = { mode = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
}

/**
 * TASK-1084: the voices chip on a diarized History row. One dialog,
 * at-most-k semantics (the dendrogram cut, then the absorption floor),
 * quick picks 1..6 + Cancel; the automatic pass stays the default
 * everywhere else. TASK-1159 slice C: the chip is the tagged tap anchor
 * that opens the tagged dialog.
 */
@Composable
private fun VoicesChip(
    taskId: String,
    onReRunWithCount: (Int) -> Unit,
    /** TASK-1315: the open state is the ViewModel's hoisted target (this
     *  row's taskId when open); the debug SPI can open, pick and cancel. */
    open: Boolean,
    onOpenChange: (Boolean) -> Unit,
) {
    RowChipButton(
        label = stringResource(R.string.voices_chip_label),
        onClick = { onOpenChange(true) },
        modifier = Modifier.testTag(TestTags.historyVoicesChip(taskId)),
    )
    if (open) {
        // The debug SPI's pick dispatch, registered while THIS dialog is on
        // screen; debug-gated like the ToastCompat recording, so release
        // never writes the bridge and the count arms run identically.
        DisposableEffect(taskId) {
            if (com.antivocale.app.BuildConfig.DEBUG) {
                com.antivocale.app.testing.DialogSpiBridge.pickVoices = { count ->
                    onOpenChange(false)
                    onReRunWithCount(count)
                    true
                }
            }
            // TASK-1338: gated like the register write above, or the
            // null write alone keeps the bridge reachable in release.
            onDispose {
                if (com.antivocale.app.BuildConfig.DEBUG) {
                    com.antivocale.app.testing.DialogSpiBridge.pickVoices = null
                }
            }
        }
        AlertDialog(
            modifier = TestTags.dialogRootTag(TestTags.DIALOG_VOICES),
            onDismissRequest = { onOpenChange(false) },
            title = { Text(stringResource(R.string.voices_dialog_title)) },
            text = {
                Column {
                    Text(stringResource(R.string.voices_dialog_body))
                    Spacer(modifier = Modifier.height(12.dp))
                    // Two rows of three: six default-padding OutlinedButtons
                    // in one row need ~368dp and clip inside a dialog on
                    // narrow screens (~312dp at 360dp width, minus margins).
                    (1..6).chunked(3).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            for (k in row) {
                                OutlinedButton(
                                    onClick = {
                                        onOpenChange(false)
                                        onReRunWithCount(k)
                                    },
                                    contentPadding = PaddingValues(horizontal = 12.dp),
                                ) { Text(k.toString()) }
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { onOpenChange(false) }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
}

/**
 * TASK-1125 tranche 6: the entity chips of one expanded History row, the
 * TASK-1403 variant-A decision. The extraction is NOT in composition: the
 * chips ride the ViewModel lane ([LogsViewModel.entityChipsOf], off the
 * main thread, cache-keyed on the row's identity), and this composable only
 * collects the result and renders it. The label is the RESOLVED VALUE
 * ([EntityChipFormatter]) so the user can verify the parser's answer before
 * tapping it; at most [MAX_VISIBLE_CHIPS] chips render, the rest behind one
 * "+N" chip that reveals them in place. Each chip fires its standard intent
 * through [EntityActionLauncher]; a launch with no handler answers the
 * localized toast there.
 *
 * The zone and locale come from the device at render time, the same zone
 * the ViewModel's extraction ran in, so the chip's label and its calendar
 * intent can never disagree about the day.
 */
private const val MAX_VISIBLE_CHIPS = 3

/**
 * TASK-1125 tranche 6: whether the row composes the entity-chips branch at
 * all. The master switch off means FALSE before the extraction lane is ever
 * touched (the lane lives behind this branch, so nothing runs, the cache
 * stays cold and no chip renders); a row without a delivered transcript
 * (ERROR, PROCESSING, PAUSED) has no text to extract. The pure predicate is
 * the IdentifySpeakersActionTest precedent: the compositional gate and its
 * pins cannot drift.
 */
internal fun showsEntityChips(entityChipsEnabled: Boolean, log: LogEntry): Boolean =
    entityChipsEnabled && log.status == LogEntry.Status.SUCCESS

@Composable
internal fun EntityChipsRow(
    log: LogEntry,
    /** The ViewModel extraction lane ([LogsViewModel.entityChipsOf]),
     *  handed in so this composable stays ViewModel-free like the row. */
    entityChipsOf: suspend (LogEntry, String?) -> List<ExtractedEntity>,
    /** The collected annotated rendering: the lane's fullTextOf uses it
     *  as the row's shown text, exactly like every copy/share exit. */
    speakerAnnotated: String?,
    context: android.content.Context,
) {
    // The lane owns its own dispatcher hop (the cache's thread discipline
    // lives in the ViewModel), so this stays a plain suspend call.
    val entities by produceState<List<ExtractedEntity>?>(
        initialValue = null,
        log, speakerAnnotated,
    ) {
        value = entityChipsOf(log, speakerAnnotated)
    }
    val visible = entities.orEmpty()
    if (visible.isEmpty()) return
    val zone = ZoneId.systemDefault()
    val locale = context.resources.configuration.locales.get(0)
    var showAll by remember(log.id) { mutableStateOf(false) }
    val shown = if (showAll) visible else visible.take(MAX_VISIBLE_CHIPS)
    Spacer(modifier = Modifier.height(6.dp))
    // FlowRow, not Row: a row can carry MORE chips than one line holds
    // (three visible plus the reveal chip, and every chip is single-line,
    // tranche 6b), so the overflow wraps chip by chip; the metadata row
    // below the transcript wraps for the same reason. Each wrapped line is
    // one chip tall, so the 28dp chip height survives the wrap.
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        shown.forEachIndexed { index, entity ->
            val label = remember(entity, zone, locale) {
                EntityChipFormatter.label(entity, zone, locale)
            }
            RowChipButton(
                label = label,
                onClick = { EntityActionLauncher.launch(context, entity) },
                modifier = Modifier.testTag(TestTags.historyEntityChip(log.taskId, index)),
                icon = entity.chipIcon(),
                contentDescription = stringContentDescription(entity, label),
                // A resolved value can outgrow any width (the long-URL
                // emulator defect): one line with the ellipsis, the spoken
                // description keeps the whole label (tranche 6b defect D).
                singleLineLabel = true,
            )
        }
        val hidden = visible.size - shown.size
        if (hidden > 0) {
            val moreLabel = stringResource(R.string.entity_chips_more_a11y, hidden)
            RowChipButton(
                label = "+$hidden",
                onClick = { showAll = true },
                modifier = Modifier.testTag(TestTags.historyEntityChip(log.taskId, shown.size)),
                contentDescription = moreLabel,
            )
        }
    }
}

/** One icon per entity type: the action family at a glance, no words. */
private fun ExtractedEntity.chipIcon(): ImageVector = when (type) {
    EntityType.DATE_TIME -> Icons.Default.Event
    EntityType.ADDRESS -> Icons.Default.Place
    EntityType.PHONE -> Icons.Default.Call
    EntityType.EMAIL -> Icons.Default.Email
    EntityType.URL -> Icons.Default.Link
}

/** The a11y verb per type, with the chip's own label as the object. */
@Composable
private fun stringContentDescription(entity: ExtractedEntity, label: String): String =
    when (entity.type) {
        EntityType.DATE_TIME -> stringResource(R.string.entity_chips_calendar_a11y, label)
        EntityType.ADDRESS -> stringResource(R.string.entity_chips_map_a11y, label)
        EntityType.PHONE -> stringResource(R.string.entity_chips_call_a11y, label)
        EntityType.EMAIL -> stringResource(R.string.entity_chips_email_a11y, label)
        EntityType.URL -> stringResource(R.string.entity_chips_url_a11y, label)
    }

/**
 * The History row-chip shell: the compact 28dp chip both contextual re-run
 * controls render (language, voices). The dialogs stay separate; only the
 * visual contract is shared, so a third chip cannot drift. TASK-1092:
 * secondaryContainer/onSecondaryContainer plus shapes.small speak the app's
 * chip language (a filter chip's selected state); the params are
 * load-bearing (TextButton's stock defaults are transparent with primary
 * text and a pill shape), and the secondary border carries the boundary:
 * the tonal fill alone is luminance-indistinguishable from the
 * surfaceVariant row card in the default schemes.
 *
 * TASK-1125 tranche 6: [icon] renders before the label (the entity chips
 * name their type at a glance), [contentDescription] replaces the spoken
 * label when the chip's visible text alone would not carry the action
 * (the a11y verb contract: "Aggiungi al calendario: ...", not just a raw
 * date). Both are optional so the two re-run chips stay untouched.
 * TASK-1125 tranche 6b: [singleLineLabel] clamps the label to one line
 * with a trailing ellipsis (a long resolved URL wraps inside the 28dp chip
 * and renders cut in half); the spoken description keeps the FULL label,
 * and the default keeps the re-run chips' unlimited text exactly as
 * before.
 */
@Composable
private fun RowChipButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    contentDescription: String? = null,
    singleLineLabel: Boolean = false,
) {
    TextButton(
        onClick = onClick,
        contentPadding = PaddingValues(horizontal = 8.dp),
        colors = ButtonDefaults.textButtonColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary),
        shape = MaterialTheme.shapes.small,
        modifier = modifier
            .height(28.dp)
            .semantics { if (contentDescription != null) this.contentDescription = contentDescription }
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.height(14.dp),
            )
            Spacer(modifier = Modifier.width(4.dp))
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            maxLines = if (singleLineLabel) 1 else Int.MAX_VALUE,
            overflow = if (singleLineLabel) TextOverflow.Ellipsis else TextOverflow.Clip,
        )
    }
}

/** TASK-546 AC3: the chip dialog's two bodies (null = closed). */
private enum class LanguageChipMode { Facts, Pick }

/**
 * A labeled secondary transcript block of the expanded log card (summary,
 * pre-punctuation original): labelSmall caption, highlighted body on the
 * subdued surfaceVariant background, and a copy affordance so the block's
 * own text is reachable without re-selecting it by hand (GH #72: the
 * summary is the end result of the two-model pipeline, it must be
 * copyable). Shared so the two blocks cannot drift.
 */
@Composable
private fun LabeledTranscriptBlock(
    label: String,
    @StringRes copyLabelRes: Int,
    text: String,
    searchQuery: String,
) {
    val context = LocalContext.current
    Spacer(modifier = Modifier.height(8.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.weight(1f))
        // The compact action recipe (48dp target, 18dp icon, localized
        // description): reuse it so the card's other copy buttons and this
        // one cannot drift apart.
        ResultActionButton(
            compact = true,
            onClick = { copyTranscriptionToClipboard(context, text, labelRes = copyLabelRes) },
            icon = Icons.Default.ContentCopy,
            labelRes = copyLabelRes,
        )
    }
    Spacer(modifier = Modifier.height(4.dp))
    CappedTranscriptText(
        text = text,
        searchQuery = searchQuery,
        style = MaterialTheme.typography.bodySmall,
        textColor = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
