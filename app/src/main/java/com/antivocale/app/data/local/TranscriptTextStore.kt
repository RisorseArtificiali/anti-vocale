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
 * TASK-1122 increment 2: the SAME law governs the cues payload. The cues
 * JSON ([LogEntity.segments]) grows at the same rate as the text in the
 * same row (the measured 3.9KB/min basis includes the segment timings), so
 * spilling only the text leaves the wall standing for diarized marathon
 * runs. [fullCuesOf] / [fullCuesFlow] reassemble the cues through the
 * kind-scoped 'cues' parts under the [LogEntity.segmentsInParts] flag, with
 * the same prefix-only degradation; a null cues column stays null on both
 * arms (null means the row carries no cues, the [TimedSegmentsConverter]
 * contract, not an empty payload).
 *
 * WRITE LAW: the spill lands parts FIRST and the flag LAST, in ONE
 * transaction ([withLanded]); text at or below the threshold writes
 * exactly the legacy inline shape (flag 0, no parts rows ever); the cues
 * spill is independent (sub-threshold cues write no cue parts even when
 * the text spills). A failure inside a spill transaction (disk full at the
 * parts insert) falls back to the legacy inline landing of BOTH payloads
 * in full, flags 0, with no orphan parts (the transaction rolled back):
 * the honest pre-parts outcome, never a silently truncated row. A landing
 * whose row was deleted mid-flight (the column-scoped write reports zero
 * rows) removes the parts it just wrote: no row, no parts.
 *
 * The spike numbers this shape answers (2026-12-04): a row whose heaviest
 * column read exceeds ~2MB kills every read that names it with
 * SQLiteBlobTooBigException (the CursorWindow wall behind GH #190), while
 * writes never fail on size alone. Parts of [PART_CHARS] chars and a prefix
 * of [SPILL_THRESHOLD_CHARS] chars stay comfortably under the window; the
 * valve/ceiling conversion is a later increment of the task.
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
            cleanupOrphanParts(taskId, TranscriptPartEntity.KIND_TEXT)
            return meta.result
        }
        return assembleFullText(taskId, meta.result, meta.resultInParts, partsDao.byTaskId(taskId, TranscriptPartEntity.KIND_TEXT))
    }

    /**
     * TASK-1122 increment 2: the row's full cues JSON under the same law.
     * Null when the row is absent or carries no cues (a flag-0 null column
     * passes through; null never reassembles to an empty string, the
     * has-cues gates key on it), and the prefix alone when a torn state
     * degrades.
     */
    suspend fun fullCuesOf(taskId: String): String? {
        val meta = logDao.getSegmentsMetaByTaskId(taskId) ?: return null
        if (!meta.segmentsInParts) {
            cleanupOrphanParts(taskId, TranscriptPartEntity.KIND_CUES)
            return meta.segments
        }
        return assembleCues(taskId, meta.segments, meta.segmentsInParts, partsDao.byTaskId(taskId, TranscriptPartEntity.KIND_CUES))
    }

    /**
     * Lazy orphan cleanup on the read path: a torn or legacy state must not
     * pin storage forever. Best effort; a failure logs and leaves the law
     * intact (the parts stay invisible).
     */
    private suspend fun cleanupOrphanParts(taskId: String, kind: String) {
        if (partsDao.countByTaskId(taskId, kind) > 0) {
            runCatching { partsDao.deleteByTaskId(taskId, kind) }
                .onFailure { Log.w(TAG, "orphan $kind parts cleanup failed for $taskId", it) }
        }
    }

    /**
     * The observed variant for the expanded detail: re-emits when either
     * the logs row or the parts change (the join tracks both tables).
     * Orphan cleanup is deliberately absent here (a Flow arm must be
     * side-effect free); flag-0 invisibility alone carries the law.
     */
    fun fullTextFlow(rowId: String): Flow<String> =
        combine(logDao.getResultMeta(rowId), partsDao.byRowIdFlow(rowId, TranscriptPartEntity.KIND_TEXT)) { meta, parts ->
            if (meta == null) ""
            else assembleFullText(meta.taskId, meta.result, meta.resultInParts, parts)
        }

    /**
     * TASK-1122 increment 2: the observed variant for the full cues (the
     * expanded row's raw cue JSON: the timed-format share arms and the
     * word-tap chain). Same join, cues kind, same law; null passes through.
     */
    fun fullCuesFlow(rowId: String): Flow<String?> =
        combine(logDao.getSegmentsMeta(rowId), partsDao.byRowIdFlow(rowId, TranscriptPartEntity.KIND_CUES)) { meta, parts ->
            if (meta == null) null
            else assembleCues(meta.taskId, meta.segments, meta.segmentsInParts, parts)
        }

    /**
     * TASK-1122 increment 2: the two-payload landing. [text] spills under
     * [resultInParts]; [cues] spills independently under the cues flag
     * (null cues stays null, sub-threshold cues land inline with no cue
     * parts even when the text spills). One transaction carries both spills
     * so the flags land together, last. [rowWrite] receives the inline
     * columns and the flags, and answers whether the write LANDED (a
     * column-scoped UPDATE reporting zero affected rows: the row was
     * deleted out from under the landing; the spill arm then removes the
     * parts it just wrote).
     */
    suspend fun withLanded(
        taskId: String,
        text: String,
        cues: String?,
        rowWrite: suspend (
            resultColumn: String,
            resultInParts: Boolean,
            cuesColumn: String?,
            cuesInParts: Boolean,
        ) -> Boolean,
    ) {
        val textSpills = text.length > SPILL_THRESHOLD_CHARS
        val cuesSpills = cues != null && cues.length > SPILL_THRESHOLD_CHARS
        if (!textSpills && !cuesSpills) {
            landInline(taskId, text, cues, rowWrite)
            return
        }
        try {
            db.withTransaction {
                // Parts first, flag last: a crash inside this block rolls
                // the whole landing back to nothing, never to a flagged row
                // without its parts. ONE invariant across every landing
                // shape (this arm, [landInline], and [importRows]): a
                // stored row's parts are exactly what its last landing
                // spilled, so both kinds clear before either payload
                // re-spills.
                partsDao.deleteAllByTaskId(taskId)
                val landed = rowWrite(
                    if (textSpills) spillRemainder(taskId, TranscriptPartEntity.KIND_TEXT, text) else text,
                    textSpills,
                    if (cuesSpills) spillRemainder(taskId, TranscriptPartEntity.KIND_CUES, cues) else cues,
                    cuesSpills,
                )
                if (!landed) {
                    // The row is gone (the enqueued close raced a delete).
                    // No row, no parts: leave nothing behind for it.
                    partsDao.deleteAllByTaskId(taskId)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "parts spill failed for $taskId; landing the full payloads inline instead", e)
            // The rollback restored the PREVIOUS landing's committed parts;
            // an inline landing owns none, so clear them here too (the same
            // invariant the no-spill path keeps).
            landInline(taskId, text, cues, rowWrite)
        }
    }

    /**
     * The flags-0 landing shared by the no-spill path and the spill-failure
     * fallback: the whole payloads go inline and the row ends up owning no
     * parts. A crash between the write and the clear leaves flag-0 parts
     * that readers and the search arm both ignore by the reader law, never
     * surfaced text.
     */
    private suspend fun landInline(
        taskId: String,
        text: String,
        cues: String?,
        rowWrite: suspend (
            resultColumn: String,
            resultInParts: Boolean,
            cuesColumn: String?,
            cuesInParts: Boolean,
        ) -> Boolean,
    ): Boolean {
        val landed = rowWrite(text, false, cues, false)
        partsDao.deleteAllByTaskId(taskId)
        return landed
    }

    /**
     * The ONE spill-shape decision: stores the payload's remainder past the
     * threshold as parts of [kind] and returns the inline prefix.
     * [withLanded] and [importRows] share it so the threshold and split
     * rule live in a single site for the later increments of this task.
     */
    private suspend fun spillRemainder(taskId: String, kind: String, payload: String): String {
        partsDao.insertAll(splitParts(taskId, kind, payload.substring(SPILL_THRESHOLD_CHARS)))
        return payload.substring(0, SPILL_THRESHOLD_CHARS)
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
     * re-import): each payload spills independently past the threshold, the
     * rest exactly as stored. One transaction per chunk, mirroring the
     * single-statement insert the path used before parts existed.
     */
    suspend fun importRows(rows: List<LogEntity>) {
        if (rows.isEmpty()) return
        db.withTransaction {
            rows.forEach { row ->
                // ONE invariant with withLanded: a stored row's parts are
                // exactly what its last landing spilled. Re-importing a
                // taskId whose payload shrank below the threshold must
                // clear the old parts, so both kinds go before either
                // payload re-spills.
                partsDao.deleteAllByTaskId(row.taskId)
                var landed = row.copy(resultInParts = false, segmentsInParts = false)
                if (row.result.length > SPILL_THRESHOLD_CHARS) {
                    landed = landed.copy(
                        result = spillRemainder(row.taskId, TranscriptPartEntity.KIND_TEXT, row.result),
                        resultInParts = true)
                }
                val segments = row.segments
                if (segments != null && segments.length > SPILL_THRESHOLD_CHARS) {
                    landed = landed.copy(
                        segments = spillRemainder(row.taskId, TranscriptPartEntity.KIND_CUES, segments),
                        segmentsInParts = true)
                }
                logDao.insert(landed)
            }
        }
    }

    /**
     * The backup export's paged read: lean rows (never a big single SELECT;
     * the row-sum of the length-scaling TEXT columns is what breaks the
     * CursorWindow) with the heavy non-result columns fetched one payload
     * per row read. `result` is deliberately NOT filled here (the archive
     * writes the assembled full text through [fullTextOf]); `segments` is
     * the assembled full cues through [fullCuesOf] since increment 2.
     */
    suspend fun pageExportRows(beforeTimestamp: Long, limit: Int): List<LogEntity> =
        logDao.pageExportLean(beforeTimestamp, limit).map { row ->
            row.copy(
                rawTranscript = logDao.rawTranscriptOf(row.id),
                segments = fullCuesOf(row.taskId),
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
        internal fun splitParts(taskId: String, kind: String, remainder: String): List<TranscriptPartEntity> =
            remainder.chunked(PART_CHARS).mapIndexed { index, chunk ->
                TranscriptPartEntity(taskId = taskId, kind = kind, partIndex = index, text = chunk)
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
            label: String = "result",
        ): String {
            if (!resultInParts) return prefix
            fun degrade(reason: String): String {
                Log.w(TAG, "$label degraded to the inline prefix for task $taskId ($reason)")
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

        /**
         * The cues arm of the same core: null stays null (the row's honest
         * no-cues shape), a torn state degrades to the prefix, a whole
         * assembly reassembles. Never doubles the cues.
         */
        private fun assembleCues(
            taskId: String,
            prefix: String?,
            cuesInParts: Boolean,
            parts: List<TranscriptPartEntity>,
        ): String? {
            if (!cuesInParts) return prefix
            if (prefix == null) {
                Log.w(TAG, "degraded to no cues for task $taskId (flag set but the column is null)")
                return null
            }
            return assembleFullText(taskId, prefix, true, parts, label = "cues")
        }
    }
}
