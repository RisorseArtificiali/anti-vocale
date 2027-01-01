package com.antivocale.app.data

import com.antivocale.app.data.local.LogEntity
import com.antivocale.app.ui.viewmodel.LogEntry as UiLogEntry
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * TASK-844 (GH #158 part 2): the history payload of the backup archive.
 * One NDJSON entry (history.ndjson, one full-row JSON object per line:
 * streaming-friendly on both ends, one malformed row costs one line, not
 * the whole archive). The codec is column-complete by construction:
 * [rowToJson] writes every LogEntity field and [rowFromJson] reads it
 * back through the same key set, so the projection-completeness trap the
 * lean list queries document (a dropped column reads as its default)
 * cannot happen here: a missing key in the JSON reads the entity's own
 * default, and a key the entity no longer has is ignored.
 *
 * WHAT THE FORMAT DOES NOT DO: no sqlite snapshot (a raw DB file replaces
 * local history and breaks on schema drift; the merge import is the
 * designed semantics), no tombstones or change tracking (a restore is a
 * merge, never a sync), no audio (the sandbox copies are transient by
 * design; imported rows carry filePath for provenance only).
 */
object BackupHistoryCodec {

    const val HISTORY_ENTRY = "history.ndjson"
    private const val PAGE_SIZE = 200

    /**
     * Streams the whole history into the archive: the caller supplies a
     * suspend page fetcher (the store's lean+parts paging) plus the
     * full-text seam ([com.antivocale.app.data.local.TranscriptTextStore.fullTextOf])
     * so the codec never holds more than one page in memory; rows are
     * written one JSON line at a time.
     */
    suspend fun writeHistoryEntry(
        zip: ZipOutputStream,
        pageFetcher: suspend (beforeTimestamp: Long, limit: Int) -> List<LogEntity>,
        fullTextOf: suspend (LogEntity) -> String,
        fullCuesOf: suspend (LogEntity) -> String?,
    ) {
        zip.putNextEntry(ZipEntry(HISTORY_ENTRY))
        val buffer = ByteArrayOutputStream()
        var before = Long.MAX_VALUE
        while (true) {
            val page = pageFetcher(before, PAGE_SIZE)
            if (page.isEmpty()) break
            page.forEach { row ->
                buffer.write(rowToJson(row, fullTextOf(row), fullCuesOf(row)).toString().toByteArray(Charsets.UTF_8))
                buffer.write('\n'.code)
            }
            zip.write(buffer.toByteArray())
            buffer.reset()
            before = page.last().timestamp
            if (page.size < PAGE_SIZE) break
            // Keyset walk: the pager uses timestamp < before, so two rows
            // sharing the exact same timestamp would strand the second one;
            // the nudge keeps the walk total (the timestamp index keeps it
            // cheap).
            before -= 1
        }
        zip.closeEntry()
    }

    /**
     * Parses the history payload. Malformed lines are dropped, not fatal
     * (a one-line corruption costs one row); an empty payload reads as an
     * empty list. Blocking convenience over the suspend walk (the tests'
     * entry point; production rides the chunked variant).
     */
    fun readHistoryEntry(bytes: ByteArray): List<LogEntity> =
        kotlinx.coroutines.runBlocking { readHistoryEntryWithDropped(bytes).first }

    /**
     * TASK-844: the import arm's result: the parsed rows plus how many
     * non-blank lines were dropped (the report the import toast shows).
     * Full-materialization variant for the codec's own API and tests; the
     * import path rides [readHistoryEntryChunked] instead.
     */
    suspend fun readHistoryEntryWithDropped(bytes: ByteArray): Pair<List<LogEntity>, Int> {
        val rows = mutableListOf<LogEntity>()
        val dropped = readHistoryEntryChunked(bytes) { chunk -> rows.addAll(chunk) }
        return rows to dropped
    }

    /**
     * The import's streaming parse: rows flush to [onChunk] in [chunkSize]
     * batches (the insert page; the caller never holds the whole history
     * in the heap, the 256MB lesson) and the return value is the dropped
     * line count. The emitter is suspend because the caller's chunk
     * handler is the DAO insert; each chunk is an INDEPENDENT list (the
     * emitter may retain what it receives). Reads line-by-line: no
     * full-text copy.
     */
    suspend fun readHistoryEntryChunked(
        bytes: ByteArray,
        chunkSize: Int = PAGE_SIZE,
        onChunk: suspend (List<LogEntity>) -> Unit,
    ): Int = readHistoryEntryChunked(
        bytes.inputStream().bufferedReader(Charsets.UTF_8), chunkSize, onChunk)

    /** The [readHistoryEntryChunked] core over a live reader (the zip
     *  stream's, via BackupArchiveCodec.openHistoryReader; closing the
     *  reader closes the stream). */
    suspend fun readHistoryEntryChunked(
        reader: java.io.BufferedReader,
        chunkSize: Int = PAGE_SIZE,
        onChunk: suspend (List<LogEntity>) -> Unit,
    ): Int {
        var dropped = 0
        val chunk = ArrayList<LogEntity>(chunkSize)
        reader.useLines { lines ->
            lines.forEach { line ->
                if (line.isBlank()) return@forEach
                try {
                    chunk.add(rowFromJson(JSONObject(line)))
                } catch (e: Exception) {
                    dropped++
                    return@forEach
                }
                if (chunk.size >= chunkSize) {
                    onChunk(chunk.toList())
                    chunk.clear()
                }
            }
        }
        if (chunk.isNotEmpty()) onChunk(chunk.toList())
        return dropped
    }

    /**
     * Column-complete by construction: every LogEntity field, same key on both ends.
     *
     * TASK-1037 (GH #190): the archive never carries a status the importing
     * build cannot parse. A PAUSED row exports as a partial ERROR row with
     * its text kept: the honest degradation, rendered by the importer like
     * any salvaged mid-stream failure (Status.valueOf on an unknown value
     * would crash the import). Session tables are deliberately excluded
     * from the archive: they describe in-flight work bound to a local file.
     *
     * TASK-1122 (GH #190): [fullText] is the ASSEMBLED transcript (the
     * caller routes it through the parts seam; a spilled row's raw
     * `result` column is only the prefix). The storage-shape flag itself
     * is deliberately NOT exported: the flag describes THIS device's
     * storage, not the row's content, and the import re-derives it from
     * the text length (a flag fabricated on import could lie about parts
     * the archive does not carry).
     *
     * TASK-1122 increment 2: [fullCues] is the assembled cues JSON under
     * the same rule (a cues-spilled row's raw `segments` column is only
     * the prefix; null stays null, the row carries no cues).
     */
    internal fun rowToJson(row: LogEntity, fullText: String, fullCues: String?): JSONObject {
        // The UI enum's name is the row's stored spelling (aliased because
        // this file's LogEntity import is the Room entity).
        val paused = row.status == UiLogEntry.Status.PAUSED.name
        return JSONObject()
            .put("id", row.id)
            .put("timestamp", row.timestamp)
            .put("taskId", row.taskId)
            .put("type", row.type)
            .put("status", if (paused) UiLogEntry.Status.ERROR.name else row.status)
            .put("prompt", row.prompt)
            .put("result", fullText)
            // Code review: a paused row carries a null errorMessage, which
            // renders as "unknown error" on the importing device. The
            // degraded export states the honest reason instead.
            .put("errorMessage", when {
                paused -> "Transcription paused before completion"
                else -> row.errorMessage ?: JSONObject.NULL
            })
            .put("durationMs", row.durationMs)
            .put("filePath", row.filePath ?: JSONObject.NULL)
            .put("audioDurationSeconds", row.audioDurationSeconds)
            .put("sourcePackageName", row.sourcePackageName ?: JSONObject.NULL)
            .put("senderName", row.senderName ?: JSONObject.NULL)
            .put("isPartial", row.isPartial || paused)
            .put("failedChunkCount", row.failedChunkCount)
            .put("modelName", row.modelName ?: JSONObject.NULL)
            .put("rawTranscript", row.rawTranscript ?: JSONObject.NULL)
            .put("summary", row.summary ?: JSONObject.NULL)
            .put("summarySkipReason", row.summarySkipReason ?: JSONObject.NULL)
            // TASK-1058's column joins after the format shipped; a missing key on
            // import reads null (backwards compatible, no version bump).
            .put("speakerSkipReason", row.speakerSkipReason ?: JSONObject.NULL)
            .put("segments", fullCues ?: JSONObject.NULL)
            .put("failureContext", row.failureContext ?: JSONObject.NULL)
            .put("processingContext", row.processingContext ?: JSONObject.NULL)
            .put("firstPassTranscript", row.firstPassTranscript ?: JSONObject.NULL)
            .put("detectedLanguage", row.detectedLanguage ?: JSONObject.NULL)
            .put("languagePin", row.languagePin ?: JSONObject.NULL)
            .put("savedFolderName", row.savedFolderName ?: JSONObject.NULL)
            .put("savedFileName", row.savedFileName ?: JSONObject.NULL)
            .put("saveFailureReason", row.saveFailureReason ?: JSONObject.NULL)
            // TASK-842's column joined after the format shipped; a missing key
            // on import reads null (backwards compatible, no version bump).
            .put("contentHash", row.contentHash ?: JSONObject.NULL)
            // TASK-904's column joined later still (filed as TASK-913 when the
            // review caught it missing here); same backwards-compat story: a
            // missing key on import reads false.
            .put("switchedToSibling", row.switchedToSibling)
            // TASK-1409 B2's column: same story, a missing key on import
            // reads null (the row was not an engine-fallback row).
            .put("engineFallbackFrom", row.engineFallbackFrom ?: JSONObject.NULL)
            // TASK-1040's column joins after the format shipped; a missing
            // key on import reads null (backwards compatible, no version bump).
            .put("originTimestampMs", row.originTimestampMs ?: JSONObject.NULL)
            // TASK-1316's column: same story, false default (a pre-v25
            // export's moments were all full moments).
            .put("originDayOnly", row.originDayOnly)
    }

    /** The inverse: a missing key reads the entity's own default (never a silent 0-vs-null swap). */
    internal fun rowFromJson(o: JSONObject): LogEntity = LogEntity(
        id = o.getString("id"),
        timestamp = o.getLong("timestamp"),
        taskId = o.optString("taskId", ""),
        type = o.optString("type", ""),
        status = o.optString("status", ""),
        prompt = o.optString("prompt", ""),
        result = o.optString("result", ""),
        errorMessage = if (o.isNull("errorMessage")) null else o.optString("errorMessage"),
        durationMs = o.optLong("durationMs", 0),
        filePath = if (o.isNull("filePath")) null else o.optString("filePath"),
        audioDurationSeconds = o.optDouble("audioDurationSeconds", 0.0),
        sourcePackageName = if (o.isNull("sourcePackageName")) null else o.optString("sourcePackageName"),
        senderName = if (o.isNull("senderName")) null else o.optString("senderName"),
        isPartial = o.optBoolean("isPartial", false),
        failedChunkCount = o.optInt("failedChunkCount", 0),
        modelName = if (o.isNull("modelName")) null else o.optString("modelName"),
        rawTranscript = if (o.isNull("rawTranscript")) null else o.optString("rawTranscript"),
        summary = if (o.isNull("summary")) null else o.optString("summary"),
        summarySkipReason = if (o.isNull("summarySkipReason")) null else o.optString("summarySkipReason"),
        speakerSkipReason = if (o.isNull("speakerSkipReason")) null else o.optString("speakerSkipReason"),
        segments = if (o.isNull("segments")) null else o.optString("segments"),
        failureContext = if (o.isNull("failureContext")) null else o.optString("failureContext"),
        processingContext = if (o.isNull("processingContext")) null else o.optString("processingContext"),
        firstPassTranscript = if (o.isNull("firstPassTranscript")) null else o.optString("firstPassTranscript"),
        detectedLanguage = if (o.isNull("detectedLanguage")) null else o.optString("detectedLanguage"),
        languagePin = if (o.isNull("languagePin")) null else o.optString("languagePin"),
        savedFolderName = if (o.isNull("savedFolderName")) null else o.optString("savedFolderName"),
        savedFileName = if (o.isNull("savedFileName")) null else o.optString("savedFileName"),
        saveFailureReason = if (o.isNull("saveFailureReason")) null else o.optString("saveFailureReason"),
        contentHash = if (o.isNull("contentHash")) null else o.optString("contentHash"),
        switchedToSibling = o.optBoolean("switchedToSibling", false),
        engineFallbackFrom = if (o.isNull("engineFallbackFrom")) null else o.optString("engineFallbackFrom"),
        originTimestampMs = if (o.isNull("originTimestampMs")) null else o.optLong("originTimestampMs"),
        originDayOnly = o.optBoolean("originDayOnly", false),
    )
}
