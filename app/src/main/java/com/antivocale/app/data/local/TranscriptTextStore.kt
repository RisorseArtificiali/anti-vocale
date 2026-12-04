package com.antivocale.app.data.local

import android.util.Log
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import javax.inject.Inject
import javax.inject.Singleton

/**
 * TASK-1122 (GH #190): the transcript-parts seam, the ONE owner of the
 * hybrid inline/parts storage.
 *
 * READER LAW (every full-text consumer goes through [fullTextOf] or
 * [fullTextFlow]; list, preview and notification surfaces read the inline
 * prefix in their lean projections and never reassemble):
 * - flag = 0: `result` is the whole text. Orphan parts under a flag-0 row
 *   are INVISIBLE (the flag, not the parts table, decides the shape) and
 *   lazily deleted on the next [fullTextOf].
 * - flag = 1: `result` is the prefix; the full text is prefix + parts
 *   concatenated by [partIndex] ascending. A torn state (missing or short
 *   parts, an index gap, a prefix that is not exactly
 *   [SPILL_THRESHOLD_CHARS]) DEGRADES to the prefix, surfaced with a Log.w
 *   naming the taskId, never a crash and never doubled text.
 *
 * WRITE LAW: the spill lands parts FIRST and the flag LAST, in ONE
 * transaction ([withLandedText]); text at or below the threshold writes
 * exactly the legacy inline shape (flag 0, no parts rows ever). A failure
 * inside the spill transaction (disk full at the parts insert) falls back
 * to the legacy inline landing of the FULL text, flag 0, with no orphan
 * parts (the transaction rolled back): the honest pre-parts outcome, never
 * a silently truncated row. A landing whose row was deleted mid-flight (the
 * column-scoped write reports zero rows) removes the parts it just wrote:
 * no row, no parts.
 *
 * The spike numbers this shape answers (2026-12-04): a row whose result
 * column exceeds ~2MB kills every read that names it with
 * SQLiteBlobTooBigException (the CursorWindow wall behind GH #190), while
 * writes never fail on size alone. Parts of [PART_CHARS] chars and a
 * prefix of [SPILL_THRESHOLD_CHARS] chars stay comfortably under the
 * window; the valve/ceiling conversion is a later increment of the task.
 */
@Singleton
class TranscriptTextStore @Inject constructor(
    private val db: AppDatabase,
    private val logDao: LogDao,
    private val partsDao: TranscriptPartDao,
) {

    /**
     * The row's full transcript. Returns "" for an absent row (the caller's
     * row usually exists; an empty string is the honest degradation, not a
     * crash).
     */
    suspend fun fullTextOf(taskId: String): String {
        val meta = logDao.getResultMetaByTaskId(taskId) ?: return ""
        if (!meta.resultInParts) {
            // Lazy orphan cleanup: a torn or legacy state must not pin
            // storage forever. Best effort; a failure logs and leaves the
            // law intact (the parts stay invisible).
            if (partsDao.countByTaskId(taskId) > 0) {
                runCatching { partsDao.deleteByTaskId(taskId) }
                    .onFailure { Log.w(TAG, "orphan parts cleanup failed for $taskId", it) }
            }
            return meta.result
        }
        return assembleFullText(taskId, meta.result, meta.resultInParts, partsDao.byTaskId(taskId))
    }

    /**
     * The observed variant for the expanded detail: re-emits when either
     * the logs row or the parts change (the join tracks both tables).
     * Orphan cleanup is deliberately absent here (a Flow arm must be
     * side-effect free); flag-0 invisibility alone carries the law.
     */
    fun fullTextFlow(rowId: String): Flow<String> =
        combine(logDao.getResultMeta(rowId), partsDao.byRowIdFlow(rowId)) { meta, parts ->
            if (meta == null) ""
            else assembleFullText(meta.taskId, meta.result, meta.resultInParts, parts)
        }

    /**
     * Lands a terminal result column: [rowWrite] receives the text to store
     * in `result` and the flag to store beside it, with the spill policy
     * applied, and answers whether the write LANDED (a column-scoped UPDATE
     * reporting zero affected rows: the row was deleted out from under the
     * landing). The caller's write runs INSIDE the spill transaction so the
     * flag and the parts are atomic; when it reports no landing, the spill
     * arm removes the parts it just wrote (a row that no longer exists must
     * not keep slices alive).
     */
    suspend fun withLandedText(
        taskId: String,
        text: String,
        rowWrite: suspend (resultColumn: String, resultInParts: Boolean) -> Boolean,
    ) {
        if (text.length <= SPILL_THRESHOLD_CHARS) {
            rowWrite(text, false)
            return
        }
        try {
            db.withTransaction {
                // Parts first, flag last: a crash inside this block rolls
                // the whole landing back to nothing, never to a flagged row
                // without its parts.
                partsDao.deleteByTaskId(taskId)
                partsDao.insertAll(splitParts(taskId, text.substring(SPILL_THRESHOLD_CHARS)))
                if (!rowWrite(text.substring(0, SPILL_THRESHOLD_CHARS), true)) {
                    // The row is gone (the enqueued close raced a delete).
                    // No row, no parts: leave nothing behind for it.
                    partsDao.deleteByTaskId(taskId)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "parts spill failed for $taskId; landing the full text inline instead", e)
            rowWrite(text, false)
        }
    }

    /**
     * TASK-1122: the list rows' reassembly for full-text consumers: flag-1
     * rows swap their list prefix for the assembled text, flag-0 rows pass
     * through untouched (only the spilling minority pays a read). The
     * History ViewModel's similar arm and the SPI search oracle share this
     * ONE shape, so the pinned one-ranking contract
     * ([com.antivocale.app.transcription.TranscriptFuzzySearch]) cannot
     * diverge between the shipped ranking and the device trial.
     */
    suspend fun reassembledRows(rows: List<LogEntity>): List<LogEntity> =
        rows.map { row ->
            if (row.resultInParts) row.copy(result = fullTextOf(row.taskId)) else row
        }

    /**
     * The backup import's batch write (REPLACE semantics, idempotent on
     * re-import): rows past the threshold land spilled, the rest exactly as
     * stored. One transaction per chunk, mirroring the single-statement
     * insert the path used before parts existed.
     */
    suspend fun importRows(rows: List<LogEntity>) {
        if (rows.isEmpty()) return
        db.withTransaction {
            rows.forEach { row ->
                if (row.result.length > SPILL_THRESHOLD_CHARS) {
                    partsDao.deleteByTaskId(row.taskId)
                    partsDao.insertAll(splitParts(row.taskId, row.result.substring(SPILL_THRESHOLD_CHARS)))
                    logDao.insert(row.copy(
                        result = row.result.substring(0, SPILL_THRESHOLD_CHARS),
                        resultInParts = true))
                } else {
                    logDao.insert(row.copy(resultInParts = false))
                }
            }
        }
    }

    /**
     * The backup export's paged read: lean rows (never a big single SELECT;
     * the row-sum of the length-scaling TEXT columns is what breaks the
     * CursorWindow) with the three heavy non-result columns fetched one
     * column per row read. `result` is deliberately NOT filled here: the
     * archive writes the assembled full text through [fullTextOf].
     */
    suspend fun pageExportRows(beforeTimestamp: Long, limit: Int): List<LogEntity> =
        logDao.pageExportLean(beforeTimestamp, limit).map { row ->
            row.copy(
                rawTranscript = logDao.rawTranscriptOf(row.id),
                segments = logDao.segmentsOf(row.id),
                firstPassTranscript = logDao.firstPassTranscriptOf(row.id),
            )
        }

    companion object {
        private const val TAG = "TranscriptTextStore"

        /** Text longer than this lands as prefix + parts. 1MB in chars. */
        const val SPILL_THRESHOLD_CHARS = 1_000_000

        /** Slice size of the spilled remainder. ~100k chars per part. */
        const val PART_CHARS = 100_000

        /** The writer's shape, shared by the landing and the import. */
        internal fun splitParts(taskId: String, remainder: String): List<TranscriptPartEntity> =
            remainder.chunked(PART_CHARS).mapIndexed { index, chunk ->
                TranscriptPartEntity(taskId = taskId, partIndex = index, text = chunk)
            }

        /**
         * The reader law's pure core (JVM-testable without a database).
         * Every degradation returns the prefix exactly once.
         */
        internal fun assembleFullText(
            taskId: String,
            prefix: String,
            resultInParts: Boolean,
            parts: List<TranscriptPartEntity>,
        ): String {
            if (!resultInParts) return prefix
            fun degrade(reason: String): String {
                Log.w(TAG, "degraded to the inline prefix for task $taskId ($reason)")
                return prefix
            }
            if (prefix.length != SPILL_THRESHOLD_CHARS) return degrade("prefix is ${prefix.length} chars, expected $SPILL_THRESHOLD_CHARS")
            if (parts.isEmpty()) return degrade("flag set but no parts stored")
            parts.forEachIndexed { index, part ->
                if (part.partIndex != index) return degrade("part index ${part.partIndex} at position $index")
                if (part.text.isEmpty()) return degrade("part $index is empty")
                if (index < parts.lastIndex && part.text.length != PART_CHARS) {
                    return degrade("part $index is ${part.text.length} chars, expected $PART_CHARS")
                }
            }
            val sb = StringBuilder(prefix.length + parts.sumOf { it.text.length })
            sb.append(prefix)
            parts.forEach { sb.append(it.text) }
            return sb.toString()
        }
    }
}
