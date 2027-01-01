package com.antivocale.app.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.antivocale.app.ui.viewmodel.LogEntry

@Entity(
    tableName = "logs",
    // TASK-1122: taskId carries the reader seam (fullTextOf/fullCuesOf,
    // updateRunTerminal's single-row guard, the parts cascade). Without an
    // index every one of those is a rowid scan over a table whose rows hold
    // up to 1M-char columns; the index turns them into seeks. Added in
    // migration 23 alongside the parts table.
    indices = [Index("timestamp"), Index("contentHash"), Index("taskId")]
)
data class LogEntity(
    @PrimaryKey val id: String,
    val timestamp: Long,
    val taskId: String,
    val type: String,
    val status: String,
    val prompt: String = "",
    val result: String = "",
    val errorMessage: String? = null,
    val durationMs: Long = 0,
    val filePath: String? = null,
    val audioDurationSeconds: Double = 0.0,
    val sourcePackageName: String? = null,
    /** TASK-736: the voice note's sender, matched from the notification identity cache at share time (null on pre-v13 rows and unmatched shares). */
    val senderName: String? = null,
    /** True when transcription completed but one or more audio chunks were skipped (e.g. low-RAM OOM). */
    val isPartial: Boolean = false,
    /** Number of audio chunks that failed (only meaningful when isPartial == true). */
    val failedChunkCount: Int = 0,
    /** Display name of the model that produced this transcription (GH #45; null on pre-v4 rows). */
    val modelName: String? = null,
    /** TASK-276 AC3: the raw ASR text before the punctuation pass, kept when the
     *  pass changed the words' presentation (null when it never fired or made
     *  no change; null on pre-v5 rows). */
    val rawTranscript: String? = null,
    /** TASK-121.4: the AI summary of a long transcript, attached as metadata
     *  (null when the pass never fired or degraded; null on pre-v6 rows).
     *  TASK-1165: under the CLEAN_TEXT preset this column legitimately
     *  carries a transcript-length cleaned copy, not only a short recap. */
    val summary: String? = null,
    /** TASK-494: stable token for why an attended summary attempt produced
     *  none: guards, context limit, no model, or generation failure. Null on
     *  pre-v7 rows, on every clean skip (toggle, short transcript), and on
     *  success. */
    val summarySkipReason: String? = null,
    /** TASK-1058: stable token for why a run with speaker labels on
     *  delivered unlabeled text (SpeakerTimeline's SKIP_* tokens). Null on
     *  pre-v24 rows, on every labeled row, and when labels are off. */
    val speakerSkipReason: String? = null,
    /** GH #92: JSON-serialized [TimedSegment] cues (see [TimedSegmentsConverter]);
     *  null when the request produced no honest timing or predates v8. */
    val segments: String? = null,
    /** TASK-570: structured failure diagnostics (FailureContextJson):
     *  error class, backend, provider, app version, chunk coverage,
     *  metadata-vs-decoded duration at the failure point. Null on
     *  pre-v9 rows and on every non-ERROR write. */
    val failureContext: String? = null,
    /** TASK-512: JSON processing context of a SUCCESS run (decode path,
     *  chunk coverage, cap, RAM; see ProcessingContextConverter). Null on
     *  pre-v10 rows and on text-only entries. */
    val processingContext: String? = null,
    /** GH #43: the superseded fast first-pass transcript, when a two-pass
     *  run refined it (null on single-model rows and pre-v12 rows). */
    val firstPassTranscript: String? = null,
    /** TASK-546: what the backend reported it heard (null when the model
     *  does not report detection, on text entries, and pre-v11 rows). */
    val detectedLanguage: String? = null,
    /** TASK-546/545: the language pin in force at transcription time,
     *  policy-resolved ("auto" when the preference was untouched; the
     *  resolved phone language for the phone pin; the code when pinned). */
    val languagePin: String? = null,
    /** TASK-820 (GH #128): the auto-save outcome row-scoped; see the
     *  LogEntry twins for the contract (at most one of the three set). */
    val savedFolderName: String? = null,
    val savedFileName: String? = null,
    val saveFailureReason: String? = null,
    /**
     * TASK-842 (GH #157 part 3): SHA-256 of the audio content at intake
     * (filePath cannot identify a re-share: sandbox copies get fresh
     * random names). Null on legacy rows and on text-only entries; the
     * duplicate guard matches hash + modelName.
     */
    val contentHash: String? = null,

    /**
     * TASK-909/904: the load retried on a sibling variant and SUCCEEDED
     * (the user's chosen variant was damaged; the sibling took over).
     * Rendered as a note on the success row; the localized text lives in
     * the renderer, not here. False/absent on every ordinary row.
     */
    val switchedToSibling: Boolean = false,
    /**
     * TASK-1409 B2 (criterion 3): the run delivered through the ENGINE
     * fallback after this backend could not serve the note (a TinyASR load
     * failure, or a pack set aside after the engine closed the app at the
     * previous run). The value is the failed backend's id; the row's own
     * model name already names the engine that decoded, so the localized
     * note only needs the WHY. Null on every ordinary row.
     */
    val engineFallbackFrom: String? = null,
    /**
     * TASK-1040 (Bruno Musiu's feedback): when the ORIGINAL voice message
     * was sent/recorded, captured at intake from the source before any
     * staging copy exists (the provider's last-modified for shares, the
     * detection stamp for auto-detected voice notes). Null when the source
     * exposes no honest moment (freshly staged Tasker/API files, legacy
     * rows): never fabricated, never the transcription time, and never
     * the staging copy's mtime (that is the copy time, not the message's).
     *
     * TASK-1316: when [originDayOnly] is true this carries the KNOWN DAY's
     * UTC start (a zone-independent encoding of the calendar day parsed
     * from a WhatsApp share's file name, whose provider offers no moment
     * at all); render surfaces read it back in UTC so no device zone can
     * shift the date. False on every full moment and every pre-v25 row.
     */
    val originTimestampMs: Long? = null,
    /**
     * TASK-1316 slice 2: true when [originTimestampMs] knows the DAY
     * alone (the source offered no time of day; a name/file day mismatch
     * dropped the hour). LAW: a day-only value renders as a date without
     * a time on every surface; no surface may show 00:00 or an invented
     * hour for it, and the stored UTC start is an encoding convention,
     * never a claimed moment.
     */
    val originDayOnly: Boolean = false,
    /**
     * TASK-1122 (GH #190): the storage-shape flag of [result]. 0 (legacy,
     * the migration default): result IS the whole text. 1: result is the
     * inline PREFIX and the full text is prefix + transcript_parts by
     * partIndex ([TranscriptTextStore] owns the reader law). Load-bearing
     * on every whole-row rewrite: a round-trip that drops this to false on
     * a spilled row silently truncates the row to its prefix.
     */
    val resultInParts: Boolean = false,
    /**
     * TASK-1122 increment 2: the storage-shape flag of [segments] (the cues
     * JSON spills under the same law as [result]; the cues grow at the same
     * rate as the text in the same row, so spilling only the text leaves
     * the wall standing for diarized marathon runs). 0: segments IS the
     * whole cues JSON (legacy; the migration default). 1: segments is the
     * inline PREFIX and the full cues are prefix + transcript_parts of kind
     * "cues" ([TranscriptTextStore.fullCuesOf] owns the reader law).
     * Load-bearing on every whole-row rewrite, like its twin above.
     */
    val segmentsInParts: Boolean = false,
)

/**
 * The ONE owner of the raw-status-column mapping (TASK-1207: the reading
 * hosts' lean probe and [LogEntity.toLogEntry] share it). Explicit legacy
 * alias: rows written before the QUEUED/PROCESSING split (GH #51) stored
 * "PENDING" for both meanings. Anything else unknown throws
 * IllegalArgumentException (code review: inside the reading refresh that
 * throw is a retried-then-bounded failure, never an immediate loud crash;
 * other callers still see the exception surface).
 */
fun parseLogStatus(raw: String): LogEntry.Status =
    if (raw == "PENDING") LogEntry.Status.PROCESSING else LogEntry.Status.valueOf(raw)

fun LogEntity.toLogEntry(): LogEntry = LogEntry(
    id = id,
    timestamp = timestamp,
    taskId = taskId,
    type = LogEntry.Type.valueOf(type),
    status = parseLogStatus(status),
    prompt = prompt,
    result = result,
    errorMessage = errorMessage,
    durationMs = durationMs,
    filePath = filePath,
    audioDurationSeconds = audioDurationSeconds,
    sourcePackageName = sourcePackageName,
    senderName = senderName,
    isPartial = isPartial,
    failedChunkCount = failedChunkCount,
    modelName = modelName,
    rawTranscript = rawTranscript,
    summary = summary,
    summarySkipReason = summarySkipReason,
    speakerSkipReason = speakerSkipReason,
    segments = segments,
    failureContext = failureContext,
    processingContext = processingContext,
    firstPassTranscript = firstPassTranscript,
    detectedLanguage = detectedLanguage,
    languagePin = languagePin,
    savedFolderName = savedFolderName,
    savedFileName = savedFileName,
    saveFailureReason = saveFailureReason,
    contentHash = contentHash,
    switchedToSibling = switchedToSibling,
    engineFallbackFrom = engineFallbackFrom,
    originTimestampMs = originTimestampMs,
    originDayOnly = originDayOnly,
    resultInParts = resultInParts,
    segmentsInParts = segmentsInParts,
)

fun LogEntry.toEntity(): LogEntity = LogEntity(
    id = id,
    timestamp = timestamp,
    taskId = taskId,
    type = type.name,
    status = status.name,
    prompt = prompt,
    result = result,
    errorMessage = errorMessage,
    durationMs = durationMs,
    filePath = filePath,
    audioDurationSeconds = audioDurationSeconds,
    sourcePackageName = sourcePackageName,
    senderName = senderName,
    isPartial = isPartial,
    failedChunkCount = failedChunkCount,
    modelName = modelName,
    rawTranscript = rawTranscript,
    summary = summary,
    summarySkipReason = summarySkipReason,
    speakerSkipReason = speakerSkipReason,
    segments = segments,
    failureContext = failureContext,
    processingContext = processingContext,
    firstPassTranscript = firstPassTranscript,
    detectedLanguage = detectedLanguage,
    languagePin = languagePin,
    savedFolderName = savedFolderName,
    savedFileName = savedFileName,
    saveFailureReason = saveFailureReason,
    contentHash = contentHash,
    switchedToSibling = switchedToSibling,
    engineFallbackFrom = engineFallbackFrom,
    originTimestampMs = originTimestampMs,
    originDayOnly = originDayOnly,
    resultInParts = resultInParts,
    segmentsInParts = segmentsInParts,
)
