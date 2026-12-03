package com.antivocale.app.data.local

import com.antivocale.app.transcription.ProcessingContext
import org.json.JSONObject

/**
 * TASK-512: JSON (de)serialization of [ProcessingContext] for the logs
 * table's `processingContext` TEXT column, and its one-line rendering for
 * the History card and the report email. Same converter pattern as
 * [TimedSegmentsConverter] and [FailureContextJson].
 */
object ProcessingContextConverter {

    fun toJson(context: ProcessingContext?): String? = context?.let { c ->
        JSONObject().apply {
            put("decodePath", c.decodePath)
            c.totalChunks?.let { put("totalChunks", it) }
            c.failedChunks?.let { put("failedChunks", it) }
            c.blankChunks?.let { put("blankChunks", it) }
            c.retriedChunks?.let { put("retriedChunks", it) }
            c.speakerPassStats?.let { put("speakerPassStats", it) }
            c.speakerResplit?.let { put("speakerResplit", it) }
            c.repetitionSuspected?.let { put("repetitionSuspected", it) }
            c.transcribedSeconds?.let { put("transcribedSeconds", it) }
            c.chunkCapSeconds?.let { put("chunkCapSeconds", it) }
            c.availableRamBytes?.let { put("availableRamBytes", it) }
            c.vadRequested?.let { put("vadRequested", it) }
            c.backendId?.let { put("backendId", it) }
            c.refinementPhase?.let { put("refinementPhase", toJson(it)) }
            c.refinementSkipReason?.let { put("refinementSkipReason", it) }
            c.refinementLoopMetrics?.let { put("refinementLoopMetrics", it) }
            c.refinementCleanMaxima?.let { put("refinementCleanMaxima", it) }
        }.toString()
    }

    fun fromJson(raw: String?): ProcessingContext? =
        raw?.takeIf { it.isNotBlank() }?.let {
            runCatching {
                val o = JSONObject(it)
                ProcessingContext(
                    decodePath = o.getString("decodePath"),
                    // has() alone is true for explicit JSON nulls; isNull guards
                    // both, so one null field cannot downgrade the whole context.
                    totalChunks = o.optIntOrNull("totalChunks"),
                    failedChunks = o.optIntOrNull("failedChunks"),
                    blankChunks = o.optIntOrNull("blankChunks"),
                    retriedChunks = o.optIntOrNull("retriedChunks"),
                    speakerPassStats = o.optStringOrNull("speakerPassStats"),
                    speakerResplit = o.optStringOrNull("speakerResplit"),
                    repetitionSuspected = o.optBooleanOrNull("repetitionSuspected"),
                    transcribedSeconds = o.optDoubleOrNull("transcribedSeconds"),
                    chunkCapSeconds = o.optIntOrNull("chunkCapSeconds"),
                    availableRamBytes = o.optLongOrNull("availableRamBytes"),
                    vadRequested = o.optBooleanOrNull("vadRequested"),
                    backendId = o.optStringOrNull("backendId"),
                    refinementPhase = fromJson(o.optStringOrNull("refinementPhase")),
                    refinementSkipReason = o.optStringOrNull("refinementSkipReason"),
                    refinementLoopMetrics = o.optStringOrNull("refinementLoopMetrics"),
                    refinementCleanMaxima = o.optStringOrNull("refinementCleanMaxima"),
                )
            }.getOrNull()
        }

    /**
     * TASK-677 (GH #92): true when the row's context marks the transcript
     * subtitle-sourced (a handed .srt/.vtt import, or a video's embedded
     * track). A raw-JSON substring check, not a parse: the History list
     * runs one check per card on every re-emit (TASK-616's parse-off rule),
     * and the fragments are pinned to [toJson]'s compact output by test.
     */
    fun isSubtitleSourced(raw: String?): Boolean = raw != null && (
        raw.contains("\"decodePath\":\"${ProcessingContext.DECODE_PATH_SUBTITLE_IMPORT}\"") ||
            raw.contains("\"decodePath\":\"${ProcessingContext.DECODE_PATH_SUBTITLE_TRACK}\""))

    /** TASK-583 (GH #110): true when the row's context flags the delivered
     *  transcript as a suspected repetition loop (single-model runs). */
    fun isRepetitionSuspected(raw: String?): Boolean =
        raw?.contains("\"repetitionSuspected\":true") == true

    /** One-line human rendering ("pipeline chunks=157 (failed 3) decoded=4620s cap=60s ram=5531MB"). */
    fun render(context: ProcessingContext?): String? = context?.let { c ->
        buildList {
            add(c.decodePath)
            if (c.totalChunks != null) {
                add("chunks=${c.totalChunks}")
                c.failedChunks?.takeIf { it > 0 }?.let { add("(failed $it)") }
                c.blankChunks?.takeIf { it > 0 }?.let { add("(blank $it)") }
            }
            // TASK-664: outside the chunks block so the single-decode path
            // (whole_file) reports its recovery re-feed too.
            c.retriedChunks?.takeIf { it > 0 }?.let { add("retried=$it") }
            c.repetitionSuspected?.takeIf { it }?.let { add("loop-suspected") }
            c.transcribedSeconds?.takeIf { it > 0.0 }?.let { add("decoded=${it}s") }
            c.chunkCapSeconds?.let { add("cap=${it}s") }
            // Integer MB, the app-wide RAM unit (the low-memory toasts): no
            // locale-sensitive formatting, no GB/MB drift between surfaces.
            c.availableRamBytes?.let { add("ram=${it / (1024L * 1024L)}MB") }
            c.vadRequested?.let { add("vad=${if (it) "on" else "off"}") }
            // TASK-1101: the persisted speaker-pass stats and re-split tier
            // counts ride the same line as plain k=v passthroughs (no locale
            // copy: the strings are diagnostics), so a diarized row is
            // diagnosable from the card or report email alone, not just via
            // TEST_SPI or a DB pull.
            // Blank-guarded like fromJson's decode side (a future empty
            // producer must not put a dangling key on every row), and the
            // stats segment is capped: the report email puts the whole line
            // into a mailto URI where some clients truncate long bodies.
            c.speakerPassStats?.takeIf { it.isNotBlank() }?.let {
                add("speaker=" + if (it.length > 200) it.take(200) + ";+" else it)
            }
            c.speakerResplit?.takeIf { it.isNotBlank() }?.let { add("resplit=$it") }
            // GH #43: the refinement facts ride the metadata line (and the
            // report email) without a new field anywhere.
            c.refinementPhase?.backendId?.let { add("refined=$it") }
            c.refinementSkipReason?.let { add("skip=$it") }
            c.refinementLoopMetrics?.let { add("loop=$it") }
            c.refinementCleanMaxima?.let { add("cleanMax=$it") }
        }.joinToString(" ")
    }
}

private fun org.json.JSONObject.optBooleanOrNull(key: String): Boolean? =
    if (has(key) && !isNull(key)) getBoolean(key) else null

private fun org.json.JSONObject.optIntOrNull(key: String): Int? =
    if (has(key) && !isNull(key)) getInt(key) else null

private fun org.json.JSONObject.optDoubleOrNull(key: String): Double? =
    if (has(key) && !isNull(key)) getDouble(key) else null

private fun org.json.JSONObject.optLongOrNull(key: String): Long? =
    if (has(key) && !isNull(key)) getLong(key) else null

private fun org.json.JSONObject.optStringOrNull(key: String): String? =
    if (has(key) && !isNull(key)) optString(key).takeIf { it.isNotBlank() } else null
