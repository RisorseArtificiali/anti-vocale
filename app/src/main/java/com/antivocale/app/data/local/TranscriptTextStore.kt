package com.antivocale.app.data.local

import android.util.Log
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.security.MessageDigest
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
 *   parts, an index gap, a prefix that is not the maximal
 *   [SPILL_MAX_INLINE_BYTES]-capped prefix) DEGRADES to the prefix,
 *   surfaced with a Log.w naming the taskId, never a crash and never
 *   doubled text.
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
 * transaction ([withLanded]); text at or below the byte cap writes
 * exactly the legacy inline shape (flag 0, no parts rows ever); the cues
 * spill is independent (sub-cap cues write no cue parts even when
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
 * writes never fail on size alone. The CursorWindow bounds BYTES, and a
 * char count under-counts non-Latin text (Cyrillic 2 bytes per char, CJK
 * 3): a 1M-char Cyrillic prefix is ~2MB UTF-8 and still walls the read, on
 * exactly the marathon rows the spill exists to protect. The cap is
 * therefore the payload's encoded size, with headroom under the window for
 * the row's adjacent columns; each part stays char-sliced ([PART_CHARS]
 * chars are at most ~300KB UTF-8). The valve/ceiling conversion is a later
 * increment of the task.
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
     * TASK-1201: the row-shaped reader law for callers that already hold a
     * full [LogEntity] (the in-place reading hosts): a flag-0 row's columns
     * ARE the payloads, only a spilled row pays the seam's reassembly. The
     * UI-model twin with the leading annotated arm is
     * LogsViewModel.fullTextOf.
     */
    suspend fun fullTextOfRow(entry: LogEntity): String =
        if (!entry.resultInParts) entry.result else fullTextOf(entry.taskId)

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
     * TASK-1133: the crash-recovery seed's one-owner surface. The seed
     * text lives in transcript_parts (kind 'seed' under [SEED_TASK_ID],
     * split at the standard part size so every row read stays far under
     * the CursorWindow), NOT in DataStore: a multi-MB seed made every 5s
     * refresh rewrite the whole preferences file, and the refresher's
     * contract (the 15s staleness gate) forbids throttling. The
     * timestamp stays in DataStore, whose edits are tiny again. One
     * transaction per save, clear-then-insert: a torn save leaves the
     * old seed or the new one, never a mix.
     */
    suspend fun saveSeed(text: String) {
        db.withTransaction {
            partsDao.deleteByTaskId(SEED_TASK_ID, TranscriptPartEntity.KIND_SEED)
            if (text.isNotEmpty()) {
                partsDao.insertAll(splitParts(SEED_TASK_ID, TranscriptPartEntity.KIND_SEED, text))
            }
        }
    }

    /** The armed seed's full text, or null when none is stored. */
    suspend fun seedText(): String? {
        val parts = partsDao.byTaskId(SEED_TASK_ID, TranscriptPartEntity.KIND_SEED)
        if (parts.isEmpty()) return null
        return parts.joinToString("") { it.text }
    }

    /**
     * The seed's half of the recovery-seed clear (store first, then the
     * DataStore keys: a torn clear leaves a fresh timestamp with no text,
     * which the probe reads as no offer).
     */
    suspend fun clearSeed() {
        partsDao.deleteByTaskId(SEED_TASK_ID, TranscriptPartEntity.KIND_SEED)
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
     * (null cues stays null, sub-cap cues land inline with no cue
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
        val textPlan = spillPlan(text)
        val cuesPlan = cues?.let { spillPlan(it) }
        if (textPlan == null && cuesPlan == null) {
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
                    if (textPlan != null) spillRemainder(taskId, TranscriptPartEntity.KIND_TEXT, textPlan) else text,
                    textPlan != null,
                    if (cuesPlan != null) spillRemainder(taskId, TranscriptPartEntity.KIND_CUES, cuesPlan) else cues,
                    cuesPlan != null,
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
     * Stores the plan's remainder as parts of [kind] and returns the inline
     * prefix. [withLanded] and [importRows] share it, so the parts shape has
     * one site.
     */
    private suspend fun spillRemainder(taskId: String, kind: String, plan: SpillPlan): String {
        partsDao.insertAll(splitParts(taskId, kind, plan.payload, plan.cut))
        return plan.prefix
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
     * TASK-1122 increment 3: the throttled interim write's landing. The
     * PROCESSING row needs preview-sized text only, so [text] is trimmed to
     * [PREVIEW_CHARS] and never spills: the throttled rewrite of the GROWING
     * multi-MB accumulated text was the write amplification the increment
     * removes. The PREFIX CONTRACT this write carries (consumed by the
     * orchestrator's cancel-close guard): the stored preview is EXACTLY
     * [text].take([PREVIEW_CHARS]), a verbatim head of the run's accumulated
     * text, so any consumer comparing a full assembly against the stored row
     * with length/startsWith sees the preview as that assembly's prefix. A
     * preview overwrites a spilled parked row's shape too (sub-cap, so the
     * no-spill arm clears any stale parts): the invariant "a stored row's
     * parts are exactly what its last landing spilled" holds.
     */
    suspend fun landPreview(taskId: String, text: String) =
        landInterim(taskId, previewHead(text))

    /**
     * The preview's cut, code-point aware: the prefix contract demands a
     * VERBATIM head, and a cut landing inside a surrogate pair would leave
     * a lone high surrogate that the SQLite binding substitutes ('?'),
     * silently breaking every prefix comparison keyed on the stored row
     * (the orchestrator's cancel-close guard). [verbatimCutIndex] owns the
     * rule, shared with the parts slicing.
     */
    private fun previewHead(text: String): String =
        text.substring(0, verbatimCutIndex(text, PREVIEW_CHARS))

    /**
     * TASK-1122 increment 3: the one-shot full-text interim landing (the
     * two-pass force-write, the park, the close-as-partial, the cancel
     * close, the stream-death write). Spills past the byte cap exactly like
     * the success landing, so a failed, parked or cancelled marathon run
     * never lands an unreadable over-cap inline row.
     */
    suspend fun landFullInterim(taskId: String, text: String) =
        landInterim(taskId, text)

    /** The one interim body the two landings share. */
    private suspend fun landInterim(taskId: String, text: String) {
        // TASK-1136: the interim landing proves work is running, so it also
        // carries the enqueue-race promotion (see promoteQueuedByTaskId).
        withLanded(taskId, text, null) { resultColumn, resultInParts, _, _ ->
            logDao.promoteQueuedByTaskId(taskId)
            logDao.updateInterimResultFlagged(taskId, resultColumn, resultInParts) > 0
        }
    }

    /**
     * The backup import's batch write (REPLACE semantics, idempotent on
     * re-import): each payload spills independently past the byte cap, the
     * rest exactly as stored. One transaction per chunk, mirroring the
     * single-statement insert the path used before parts existed. The
     * TASK-1131 bijection guard keeps the first row per taskId (see the
     * inline comment; the cross-batch layer lives at
     * SettingsViewModel.importBackup).
     */
    suspend fun importRows(rows: List<LogEntity>) {
        if (rows.isEmpty()) return
        // TASK-1131 bijection guard: taskId is the parts namespace key, so
        // the FIRST row per taskId wins and duplicates drop wholesale (a
        // second line's deleteAllByTaskId would tear the first line's
        // spill). This pins one batch; the chunk stream's cross-batch dedup
        // lives at the archive boundary (SettingsViewModel.importBackup).
        val seenTaskIds = HashSet<String>()
        db.withTransaction {
            rows.forEach { rawRow ->
                // Blank taskIds (legacy/foreign lines missing the key) mint
                // their own DETERMINISTIC id (the rationale lives on
                // mintImportTaskId's KDoc).
                val effectiveTaskId = rawRow.taskId.ifBlank { mintImportTaskId(rawRow) }
                if (!seenTaskIds.add(effectiveTaskId)) return@forEach
                val row = rawRow.copy(taskId = effectiveTaskId)
                // ONE invariant with withLanded: a stored row's parts are
                // exactly what its last landing spilled. Re-importing a
                // taskId whose payload shrank below the cap must
                // clear the old parts, so both kinds go before either
                // payload re-spills.
                partsDao.deleteAllByTaskId(row.taskId)
                var landed = row.copy(resultInParts = false, segmentsInParts = false)
                val textPlan = spillPlan(row.result)
                if (textPlan != null) {
                    landed = landed.copy(
                        result = spillRemainder(row.taskId, TranscriptPartEntity.KIND_TEXT, textPlan),
                        resultInParts = true)
                }
                val cuesPlan = row.segments?.let { spillPlan(it) }
                if (cuesPlan != null) {
                    landed = landed.copy(
                        segments = spillRemainder(row.taskId, TranscriptPartEntity.KIND_CUES, cuesPlan),
                        segmentsInParts = true)
                }
                logDao.insert(landed)
            }
        }
    }

    /**
     * TASK-1132: the row's full raw (pre-punctuation, TASK-276) transcript.
     * The column stays INLINE and unbounded (only the terminal write ever
     * touches it, and writes never fail on size), so a whole-column read is
     * the only wall left on this payload: the read walks it in
     * [SLICE_CHARS] SUBSTR slices, each bounded far under the CursorWindow,
     * and reassembles. Null passes through (the row carries no raw).
     */
    suspend fun fullRawTranscriptOf(id: String): String? =
        readSliced(id, "rawTranscript") { start, chars -> logDao.rawTranscriptSlice(id, start, chars) }

    /** TASK-1132: [fullRawTranscriptOf] for the superseded fast first pass
     *  (GH #43). Same sliced law; null passes through. */
    suspend fun fullFirstPassOf(id: String): String? =
        readSliced(id, "firstPassTranscript") { start, chars -> logDao.firstPassTranscriptSlice(id, start, chars) }

    /** TASK-1132: the sliced read's observed arm (the expanded detail's
     *  raw original block). */
    fun fullRawTranscriptFlow(id: String): Flow<String?> =
        slicedTextFlow(id, "rawTranscript", logDao.rawTranscriptLength(id)) { start, chars ->
            logDao.rawTranscriptSlice(id, start, chars)
        }

    /** TASK-1132: [fullRawTranscriptFlow] for the first-pass block. */
    fun fullFirstPassFlow(id: String): Flow<String?> =
        slicedTextFlow(id, "firstPassTranscript", logDao.firstPassTranscriptLength(id)) { start, chars ->
            logDao.firstPassTranscriptSlice(id, start, chars)
        }

    /**
     * The one sliced-column flow (TASK-1132): the length flow re-emits on
     * any logs write; the distinctUntilChanged on the length keeps an
     * unchanged payload from re-running the slice loop, and the map's
     * suspend body pays the loop only for rows that actually carry the
     * payload (the null-skip).
     */
    private fun slicedTextFlow(
        id: String,
        column: String,
        length: Flow<Int?>,
        read: suspend (start: Int, chars: Int) -> String?,
    ): Flow<String?> =
        length.distinctUntilChanged().map { len ->
            if (len == null) null else readSliced(id, column, read)
        }

    /**
     * The ONE sliced-column loop (TASK-1132): reads [SLICE_CHARS] chars at
     * a time from 1-based [start] until a slice comes back short, which is
     * the column's end. A null FIRST read means the column is null (the
     * caller's no-payload shape); a null MID-WALK read means the row
     * changed under us (deleted, or the column rewritten to null between
     * two slices): that is a torn read, logged by row id, column, and
     * slice index, and the prefix read so far is returned (never thrown:
     * the export's row may legitimately vanish mid-archive, and the torn
     * prefix is the honest residue, the same law the parts seam's torn
     * states follow). An empty mid-read also ends the walk.
     */
    private suspend fun readSliced(
        id: String,
        column: String,
        read: suspend (start: Int, chars: Int) -> String?,
    ): String? {
        val first = read(1, SLICE_CHARS) ?: return null
        if (first.length < SLICE_CHARS) return first
        val sb = StringBuilder(first.length * 2).append(first)
        var start = 1 + SLICE_CHARS
        while (true) {
            val slice = read(start, SLICE_CHARS)
            if (slice == null) {
                Log.w(TAG, "Sliced $column read of row $id truncated at slice " +
                    "${(start - 1) / SLICE_CHARS}: the row vanished or the column nulled mid-walk")
                break
            }
            if (slice.isEmpty()) break
            sb.append(slice)
            if (slice.length < SLICE_CHARS) break
            start += SLICE_CHARS
        }
        return sb.toString()
    }

    /**
     * The backup export's paged read: lean rows (never a big single SELECT;
     * the row-sum of the length-scaling TEXT columns is what breaks the
     * CursorWindow) with the heavy non-result columns fetched one payload
     * per row read. `result` is deliberately NOT filled here (the archive
     * writes the assembled full text through [fullTextOf]); `segments` is
     * the assembled full cues through [fullCuesOf] since increment 2, and
     * the raw/first-pass payloads ride the sliced reads since TASK-1132
     * (the former one-column reads died on a marathon row's multi-MB
     * payload).
     * TASK-1131 precondition: one row per taskId. The parts table keys on
     * (taskId, kind, partIndex), so [fullCuesOf] is a namespace read, not
     * a row read; no production path mints a duplicate taskId (every
     * minter is request-fresh: the share prefix, the Tasker receiver's
     * UUID arm, the OpenTranscribe prefix, the orchestrator's per-request
     * ids), so the export keeps the taskId read. A foreign archive or a
     * caller-supplied Tasker task_id can still produce the duplicate in
     * the DB, and its export then carries one shared cue payload for both
     * lines; the import-side bijection guards (here in [importRows] and at
     * the archive boundary) keep any such restore lossless-first instead
     * of torn.
     */
    suspend fun pageExportRows(beforeTimestamp: Long, limit: Int): List<LogEntity> =
        logDao.pageExportLean(beforeTimestamp, limit).map { row ->
            row.copy(
                rawTranscript = fullRawTranscriptOf(row.id),
                segments = fullCuesOf(row.taskId),
                firstPassTranscript = fullFirstPassOf(row.id),
            )
        }

    companion object {
        /**
         * TASK-1133: the seed rows' pseudo-taskId. Never a real run's id
         * (taskIds are minted uuids/spi- ids), and every parts read or
         * cleanup that keys on a real row's taskId passes it by; the seed
         * is reachable only through [saveSeed]/[seedText]/[clearSeed].
         */
        const val SEED_TASK_ID = "__seed__"

        private const val TAG = "TranscriptTextStore"

        /**
         * The blank-taskId mint: a DETERMINISTIC id from stable row
         * content (timestamp, type, result length, and the result's first
         * and last 100 chars), SHA-256 hex truncated to 16 so importing
         * the same archive twice converges on ONE namespace - the second
         * pass's deleteAllByTaskId clears the first pass's spill instead
         * of orphaning it under a fresh random id (the UUID mint leaked
         * one full parts copy per re-import). The price of determinism:
         * two genuinely distinct legacy rows whose content agrees on
         * every input are the SAME row for restore purposes (the second
         * replaces the first); lines carrying no identifier at all have
         * nothing finer to distinguish them.
         */
        internal fun mintImportTaskId(row: LogEntity): String {
            val key = "${row.timestamp}|${row.type}|${row.result.length}" +
                "|${row.result.take(100)}|${row.result.takeLast(100)}"
            val hex = MessageDigest.getInstance("SHA-256")
                .digest(key.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            return "import-" + hex.take(16)
        }

        /** Payloads whose UTF-8 encoding exceeds this land as prefix +
         *  parts. The Android CursorWindow walls reads near 2MB per column
         *  value and bounds bytes, not chars: non-Latin text runs 2 bytes
         *  per char (Cyrillic) to 3 (CJK), so a char cap under-counts
         *  exactly the marathon rows the spill protects. 900k leaves the
         *  window headroom for the row's adjacent columns. */
        const val SPILL_MAX_INLINE_BYTES = 900_000

        /**
         * TASK-1122 increment 3: the PROCESSING row's preview bound. THE
         * write bound and the render threshold's BASELINE are one value:
         * ui/TranscriptRenderCap's MAX_RENDERED_TRANSCRIPT_CHARS aliases
         * this constant. Since TASK-1121 the render side is tier-keyed
         * (ui/TranscriptRenderSizing.sizingFor: downward only, every tier
         * returns this baseline today), so the two may diverge DOWNWARD
         * only and the render threshold is never above this bound (the
         * sizing test pins both directions).
         */
        const val PREVIEW_CHARS = 30_000

        /** Slice size of the spilled remainder. ~100k chars per part, at
         *  most ~300KB UTF-8, inside the read window per part. A part holds
         *  at most [PART_CHARS] chars; a non-last part holds [PART_CHARS]
         *  or [PART_CHARS] - 1. */
        const val PART_CHARS = 100_000

        /**
         * TASK-1132: the sliced point-read's slice size, the raw/first-pass
         * twin of the parts seam's window arithmetic: each SUBSTR result
         * rides the CursorWindow alone, and a BMP-heavy worst case of 3
         * UTF-8 bytes per char stays ~1.2MB, under the ~2MB wall with the
         * same headroom [SPILL_MAX_INLINE_BYTES] keeps (Fable's probe: a
         * lone 1.2M column read fine, a 2.2M one threw).
         */
        const val SLICE_CHARS = 400_000

        /**
         * The writer's shape, shared by the landing and the import. Slicing
         * is code-point aware: a non-last part never ends on a high
         * surrogate, because its low partner would open the next part and
         * each half mangles through real UTF-8 storage, corrupting the
         * reassembly at that position. A pair straddling the
         * [PART_CHARS] boundary moves whole into the next part, so a
         * non-last part is [PART_CHARS] chars or [PART_CHARS] - 1; the
         * reader's torn-state check in [assembleFullText] accepts exactly
         * those two shapes, and the last part may end on anything.
         */
        internal fun splitParts(taskId: String, kind: String, remainder: String): List<TranscriptPartEntity> =
            splitParts(taskId, kind, remainder, 0)

        /**
         * The ONE char-bound cut rule: the largest cut index at or under
         * [bound] that never splits a surrogate pair (a lone half mangles
         * through real UTF-8 storage, or the binding substitutes it,
         * breaking the verbatim contracts the preview and the parts both
         * rely on). [splitParts] and the preview's cut share it; a bound at
         * or past the end is the text's end.
         */
        internal fun verbatimCutIndex(text: String, bound: Int): Int {
            val end = minOf(bound, text.length)
            if (end < text.length && Character.isHighSurrogate(text[end - 1])) return end - 1
            return end
        }

        private fun splitParts(taskId: String, kind: String, payload: String, from: Int): List<TranscriptPartEntity> {
            val parts = ArrayList<TranscriptPartEntity>((payload.length - from) / PART_CHARS + 1)
            var start = from
            var index = 0
            while (start < payload.length) {
                val end = verbatimCutIndex(payload, start + PART_CHARS)
                parts.add(TranscriptPartEntity(
                    taskId = taskId, kind = kind, partIndex = index++,
                    text = payload.substring(start, end)))
                start = end
            }
            return parts
        }

        /**
         * The spill's split, held as (payload, cut) so neither half is
         * copied until used: the prefix materializes for the row write,
         * the parts slice straight off the payload, and a landing whose
         * transaction falls back to inline never copies the remainder at
         * all.
         */
        internal class SpillPlan(internal val payload: String, internal val cut: Int) {
            /** The inline prefix: a verbatim substring, no encoding round trip. */
            val prefix: String get() = payload.substring(0, cut)
        }

        /**
         * The ONE spill decision, on the payload's encoded size: a payload
         * that fits [SPILL_MAX_INLINE_BYTES] inline returns null. The walk
         * accumulates encoded width per char with no payload-sized
         * allocation (toByteArray here copied the whole payload, 3x char
         * count on CJK, on exactly the monster-transcript path) and exits
         * early at the first char that would cross the cap. A surrogate
         * pair is consumed as one 4-byte unit, so no well-formed pair ever
         * straddles the cut BY CONSTRUCTION and the cut needs no byte-wise
         * back-up. A lone high surrogate counts as 1 char, the width of the
         * '?' the JVM encodes it as, so the counted width matches the
         * prefix's real encoding for the reader's maximality check. The
         * prefix is a VERBATIM substring of the payload, no encoding round
         * trip: an unpaired surrogate anywhere in the prefix region is
         * preserved as-is, never substituted, and the never-splits-a-pair
         * guarantee carries over (a straddling pair rides the remainder
         * whole).
         */
        internal fun spillPlan(payload: String): SpillPlan? {
            // A BMP char is at most 3 UTF-8 bytes and a pair is 4 per 2
            // chars, so any payload of at most a third of the cap cannot
            // exceed it: the common sub-300k-char transcript skips the walk.
            if (payload.length <= SPILL_MAX_INLINE_BYTES / 3) return null
            var width = 0
            var i = 0
            while (i < payload.length) {
                val isPair = Character.isHighSurrogate(payload[i]) &&
                    i + 1 < payload.length && Character.isLowSurrogate(payload[i + 1])
                val w = charWidth(payload[i], isPair)
                if (width + w > SPILL_MAX_INLINE_BYTES) {
                    return SpillPlan(payload, i)
                }
                width += w
                i += if (isPair) 2 else 1
            }
            return null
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
            // The byte-side well-formedness contract: the prefix is the
            // MAXIMAL capped prefix [spillPlan] would have written, at most
            // [SPILL_MAX_INLINE_BYTES] and not extendable by even the
            // parts' head code point. The width walk (never an encode) and
            // the head width share [charWidth] with the writer, so the two
            // byte arithmetics cannot drift apart.
            if (parts.isEmpty()) return degrade("flag set but no parts stored")
            val prefixBytes = utf8WidthUpTo(prefix, SPILL_MAX_INLINE_BYTES.toLong())
                ?: return degrade("prefix encodes over the $SPILL_MAX_INLINE_BYTES inline cap")
            val headBytes = headWidth(parts.first().text)
            if (prefixBytes + headBytes <= SPILL_MAX_INLINE_BYTES) {
                return degrade("prefix is $prefixBytes bytes and the head code point still fits the $SPILL_MAX_INLINE_BYTES cap")
            }
            parts.forEachIndexed { index, part ->
                if (part.partIndex != index) return degrade("part index ${part.partIndex} at position $index")
                if (part.text.isEmpty()) return degrade("part $index is empty")
                if (index < parts.lastIndex) {
                    // A non-last part is exactly PART_CHARS chars, or one
                    // char less when [splitParts] moved a surrogate pair
                    // whole past the boundary. Anything shorter is torn.
                    val len = part.text.length
                    if (len != PART_CHARS && len != PART_CHARS - 1) {
                        return degrade("part $index is $len chars, expected $PART_CHARS (or $PART_CHARS - 1 with a pair moved whole)")
                    }
                }
            }
            val sb = StringBuilder(prefix.length + parts.sumOf { it.text.length })
            sb.append(prefix)
            parts.forEach { sb.append(it.text) }
            return sb.toString()
        }

        /**
         * The width one char contributes to a UTF-8 encoding: a surrogate
         * [pair] is one 4-byte unit, a lone high surrogate counts as the 1
         * byte of the '?' the JVM encodes it as, and a BMP char is 1 to 3
         * bytes. Writer ([spillPlan], [splitParts] shape) and reader (the
         * maximality check) share it, so their byte arithmetic can never
         * drift apart.
         */
        private fun charWidth(c: Char, pair: Boolean): Int = when {
            pair -> 4
            Character.isHighSurrogate(c) -> 1
            c.code <= 0x7F -> 1
            c.code <= 0x7FF -> 2
            else -> 3
        }

        /**
         * The encoded width of [text] while it stays within [limit]; null
         * the moment it would exceed. No allocation: the reader's
         * well-formedness check runs this over the stored prefix on every
         * flag-1 read instead of re-encoding ~900KB of it.
         */
        private fun utf8WidthUpTo(text: String, limit: Long): Int? {
            var width = 0
            var i = 0
            while (i < text.length) {
                val isPair = Character.isHighSurrogate(text[i]) &&
                    i + 1 < text.length && Character.isLowSurrogate(text[i + 1])
                val w = charWidth(text[i], isPair)
                if (width + w > limit) return null
                width += w
                i += if (isPair) 2 else 1
            }
            return width
        }

        /**
         * The width of [text]'s leading unit (a pair or a single char), 0
         * when empty. Coherent with the writer's cut arithmetic by
         * [charWidth]: a remainder whose head is a lone high surrogate
         * counted 1 at the cut counts 1 here too.
         */
        private fun headWidth(text: String): Int = when {
            text.isEmpty() -> 0
            else -> charWidth(
                text[0],
                text.length > 1 && Character.isLowSurrogate(text[1]))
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
