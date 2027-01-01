package com.antivocale.app.data.local

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/**
 * TASK-1122 (GH #190): the result column plus its storage-shape flag, the
 * reader law's read-side inputs ([TranscriptTextStore.fullTextOf] /
 * [fullTextFlow]). NEVER read `result` and its parts separately from a
 * full-text consumer: the flag decides the shape, and the seam owns the
 * torn-state degradation.
 */
data class StoredResultMeta(
    val taskId: String,
    val result: String,
    val resultInParts: Boolean,
)

/**
 * TASK-1122 (GH #190): the terminal columns of a run's landing, the ONLY
 * columns [LogDao.updateRunTerminal] writes. A whole-row read-modify-write
 * landing (the pre-1122 shape) reads the just-written 1MB+ result back
 * through a SELECT *, which is the CursorWindow wall itself; this payload
 * carries exactly what the success/error close owns and nothing else.
 */
data class RunTerminalColumns(
    val status: String,
    val result: String,
    val resultInParts: Boolean,
    val durationMs: Long,
    val errorMessage: String?,
    val isPartial: Boolean,
    val failedChunkCount: Int,
    val rawTranscript: String?,
    val summary: String?,
    val summarySkipReason: String?,
    /** TASK-1058: why a speaker-labels-on run delivered unlabeled text. */
    val speakerSkipReason: String?,
    val segments: String?,
    val processingContext: String?,
    val firstPassTranscript: String?,
    val detectedLanguage: String?,
    val languagePin: String?,
    /** TASK-1122 increment 2: the cues spill flag, pre-decided by the store. */
    val segmentsInParts: Boolean,
)

/**
 * TASK-1122 increment 2: the segments column plus its storage-shape flag,
 * the cues reader law's read-side inputs ([TranscriptTextStore.fullCuesOf]
 * / [fullCuesFlow]). Same NEVER-read-the-two-separately rule as
 * [StoredResultMeta]: the flag decides the cues shape, and the seam owns
 * the torn-state degradation.
 */
data class StoredCuesMeta(
    val taskId: String,
    val segments: String?,
    val segmentsInParts: Boolean,
)

@Dao
interface LogDao {

    companion object {
        /**
         * The ONE reader-law guard prefix both parts-EXISTS arms carry
         * (searchAllRaw's @Query literal concatenates it as a compile-time
         * const; searchAnySql's builder interpolates it): a flagged row's
         * text parts, kind-scoped. Order is fixed here so the twin arms
         * textually align.
         */
        private const val PARTS_GUARD_PREFIX =
            "transcript_parts.taskId = logs.taskId AND logs.resultInParts = 1 " +
                "AND transcript_parts.kind = '" + TranscriptPartEntity.KIND_TEXT + "' "

        /**
         * TASK-1134: the part|part boundary window's guard, the same flag +
         * kind law [PARTS_GUARD_PREFIX] states, spelled for the self-join's
         * aliases (a JOIN b needs names; b's conjuncts ride the ON clause).
         * A nested EXISTS could reuse PARTS_GUARD_PREFIX verbatim here; the
         * JOIN is chosen for readability, so the law lives beside its
         * sibling and a reader-law change touches the companion once.
         */
        private const val AB_GUARD =
            "a.taskId = logs.taskId AND logs.resultInParts = 1 " +
                "AND a.kind = '" + TranscriptPartEntity.KIND_TEXT + "' "
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(log: LogEntity)

    @Update
    suspend fun update(log: LogEntity)

    @Query("DELETE FROM logs WHERE id = :id")
    suspend fun deleteById(id: String): Int

    @Query("DELETE FROM logs")
    suspend fun deleteAll()

    /**
     * TASK-842 (GH #157 part 3): the duplicate guard's lookup, newest match
     * first. modelName is the display name the row stores (the only per-row
     * model key): the guard compares against the ACTIVE model's display name
     * and documents that. Null contentHash rows (legacy, text-only) never
     * match: the guard is off for them by construction. SUCCESS-only (review
     * F1): the dialog's copy promises a result to open; a FAILED run must
     * retry naturally and an in-flight duplicate must queue, not prompt.
     *
     * TASK-1130: the only consumer is the dialog's "open this row" arm, so
     * the query returns the taskId alone (TASK-390 column-scoped rule,
     * read side): a SELECT * dragged a marathon row's multi-MB payload
     * through the CursorWindow just to hand the dialog one identifier.
     */
    @Query("SELECT taskId FROM logs WHERE contentHash = :contentHash AND modelName = :modelName " +
        "AND status = 'SUCCESS' ORDER BY timestamp DESC LIMIT 1")
    suspend fun findTaskIdByContentHashAndModel(contentHash: String, modelName: String): String?

    /**
     * TASK-1409 B2-fix (rule 2): the fallback row's own duplicate leg.
     * A fallback delivery stamps the FALLBACK engine's model name, so the
     * guard's keyed lookup (hash + the CONFIGURED model's name) misses it
     * and re-sharing the same note reports no duplicate. This query finds
     * any delivered row the same content produced through the fallback
     * owner, whatever engine actually decoded it.
     */
    @Query("SELECT taskId, modelName FROM logs WHERE contentHash = :contentHash AND engineFallbackFrom IS NOT NULL AND status = 'SUCCESS' ORDER BY timestamp DESC LIMIT 1")
    suspend fun findFallbackRowByContentHash(contentHash: String): FallbackRowByHash?

    /**
     * TASK-842: the automatic voice-note leg. A completed row with the same
     * stable voicenote taskId means this exact note already transcribed
     * (PTT names are unique per note): the silent dedup skips it.
     *
     * TASK-1130: the guard branches on the status alone (TASK-390
     * column-scoped rule, read side); the newest-row LIMIT 1 shape is kept
     * verbatim so the multi-row-per-taskId semantics do not drift into an
     * EXISTS over older terminal rows.
     */
    @Query("SELECT status FROM logs WHERE taskId = :taskId ORDER BY timestamp DESC LIMIT 1")
    suspend fun findLatestStatusByTaskId(taskId: String): String?

    /**
     * Bounded recent-first query for the Logs UI (TASK-340 Fix 2a): the previous
     * unbounded getAll let the whole history pile into the 256MB heap, and the
     * ViewModel remaps the full list into new objects on every interim Room write.
     * 500 = the bounded UI window, and the search query below carries the SAME
     * bound, so both arms see the same recent window (parity pinned by the
     * TASK-911 search-mode note in LogsViewModel).
     *
     * The two queries below list every [LogEntity] column EXCEPT the lean
     * per-row trio `segments`, `firstPassTranscript` and `rawTranscript`: the
     * cues JSON re-copies the transcript per timed row (GH #92), the first
     * pass duplicates it whole (GH #43), and the raw pre-punctuation original
     * duplicates it whole again (TASK-276), while these queries re-emit on
     * every table write (including per-chunk interim updates), so the list
     * paths must not carry them. TASK-1132: the raw column was the last heavy
     * payload still riding the lists; a marathon row's inline result-prefix
     * (up to [TranscriptTextStore.SPILL_MAX_INLINE_BYTES]) plus its multi-MB
     * raw crossed the 2MB CursorWindow and killed the History list
     * (SQLiteBlobTooBigException, Fable's 2026-12-05 probe). Room fills the
     * unselected nullable column with its null default (partial-entity
     * query) and validates each column name at compile time. When a column
     * is added to LogEntity, add it to BOTH lists or it silently reads as
     * its default in the Logs list.
     */
    @Query("SELECT id, timestamp, taskId, type, status, prompt, result, errorMessage, durationMs, " +
        "filePath, audioDurationSeconds, sourcePackageName, isPartial, failedChunkCount, " +
        "senderName, modelName, summary, summarySkipReason, speakerSkipReason, failureContext, processingContext, detectedLanguage, languagePin, savedFolderName, savedFileName, saveFailureReason, contentHash, switchedToSibling, engineFallbackFrom, originTimestampMs, originDayOnly, resultInParts, segmentsInParts FROM logs ORDER BY timestamp DESC LIMIT 500")
    fun getAll(): Flow<List<LogEntity>>

    // TASK-613: RAW query, ESCAPE-clause-aware. Room interfaces cannot give a
    // default-method body the @Query annotation, so the escape is owned HERE.
    // [searchAll] is the caller-facing API (raw text in, literal match out);
    // [searchAllRaw] exists only as its delegate. The type system cannot
    // enforce that (a public @Query member is callable anywhere), so the
    // guarantee is this convention plus review: a future caller reaching for
    // searchAllRaw with user text re-opens the TASK-613 wildcard bug (a bare
    // "%" matching the newest 500 rows regardless of the query).
    // TASK-1122: the EXISTS arm covers the spilled tail (a flag-1 row's
    // `result` column holds only the prefix; without it, a phrase living
    // solely in a part would be unfindable). The same escaped :query binds
    // into both arms, so the literal semantics hold on either side. The arm
    // is scoped to kind 'text': the inline side searches only `result`, so
    // the spilled side must search only the parts of `result`; matching cue
    // parts would make a spilled row findable through segment JSON that its
    // inline twin never exposes. The resultInParts = 1 guard applies the
    // reader law: only a flagged row consults its parts, so parts left
    // stale under a row that re-landed inline can never surface a match.
    // TWIN ARM: [searchAnySql] builds the same EXISTS over transcript_parts
    // with the same reader-law guards ([PARTS_GUARD_PREFIX]); only the LIKE
    // tail differs (this arm binds one concatenated :query, that arm binds
    // N positional args), so the guard prefix is shared below and the tail
    // is review-enforced - edit both tails.
    // TASK-1134: a term straddling ONE seam (the prefix|part0 boundary or
    // any part|part boundary) lives wholly in neither side, so the
    // per-side LIKEs miss it; the window concat of the left side's last
    // length-1 chars and the right side's first length-1 chars holds a
    // single-seam straddler whole. A term longer than one entire middle
    // part (PART_CHARS chars) spans two seams and no window holds it; it
    // also misses pre-fix, and typed queries never reach that bound.
    // The p0 arm rides [PARTS_GUARD_PREFIX] un-aliased (one
    // transcript_parts instance in its own EXISTS); the self-join arm
    // rides [AB_GUARD]. The length > 1 conjunct drops the degenerate
    // single-char case: one char cannot straddle a between-chars boundary
    // and substr at length 0 has no window to build. On the literal arm
    // length(:query) measures the ESCAPED text (searchAll hands the
    // literal here), a superset window of the raw term's; benign by the
    // same argument.
    @Query("SELECT id, timestamp, taskId, type, status, prompt, result, errorMessage, durationMs, " +
        "filePath, audioDurationSeconds, sourcePackageName, isPartial, failedChunkCount, " +
        "senderName, modelName, summary, summarySkipReason, speakerSkipReason, failureContext, processingContext, detectedLanguage, languagePin, savedFolderName, savedFileName, saveFailureReason, contentHash, switchedToSibling, engineFallbackFrom, originTimestampMs, originDayOnly, resultInParts, segmentsInParts FROM logs " +
        "WHERE (result LIKE '%' || :query || '%' ESCAPE '\\' " +
        "OR EXISTS (SELECT 1 FROM transcript_parts WHERE " + PARTS_GUARD_PREFIX +
        "AND transcript_parts.text LIKE '%' || :query || '%' ESCAPE '\\') " +
        "OR EXISTS (SELECT 1 FROM transcript_parts WHERE " + PARTS_GUARD_PREFIX +
        "AND transcript_parts.partIndex = 0 AND length(:query) > 1 " +
        "AND substr(logs.result, -length(:query) + 1) || substr(transcript_parts.text, 1, length(:query) - 1) " +
        "LIKE '%' || :query || '%' ESCAPE '\\') " +
        "OR EXISTS (SELECT 1 FROM transcript_parts a JOIN transcript_parts b " +
        "ON b.taskId = a.taskId AND b.kind = a.kind AND b.partIndex = a.partIndex + 1 " +
        "WHERE " + AB_GUARD + "AND length(:query) > 1 " +
        "AND substr(a.text, -length(:query) + 1) || substr(b.text, 1, length(:query) - 1) " +
        "LIKE '%' || :query || '%' ESCAPE '\\')) " +
        "ORDER BY timestamp DESC LIMIT 500")
    fun searchAllRaw(query: String): Flow<List<LogEntity>>

    /** TASK-613: raw-text History search; LIKE wildcards match literally. */
    fun searchAll(query: String): Flow<List<LogEntity>> = searchAllRaw(likeLiteral(query))

    /** TASK-992 review: ONE scan for the Ask retrieval: rows matching ANY
     *  of the terms (OR of literal LIKEs, wildcards escaped per term); the
     *  caller counts per-term hits in memory over this union instead of
     *  re-scanning the table once per term. */
    @androidx.room.RawQuery(observedEntities = [LogEntity::class])
    abstract suspend fun searchAnyRaw(query: androidx.sqlite.db.SupportSQLiteQuery): List<LogEntity>

    /** The OR-of-LIKEs SQL for [searchAnyRaw]; one literal-escaped LIKE per term.
     *  TASK-1130: the ONLY consumer (AskTranscriptsViewModel.retrieve) reads
     *  taskId, timestamp, senderName, result and resultInParts off the hits
     *  (reassembledRows swaps the prefix for the full text via the parts
     *  seam), so the projection names those five columns and leaves the
     *  heavy rawTranscript / firstPassTranscript / segments payloads out of
     *  the window: a SELECT * here died on the first 12h two-pass marathon
     *  row the term scan matched. `id` and the identity columns ride along
     *  because LogEntity's non-null String fields get NO partial-row
     *  fallback (Room honors JVM-default primitives only: durationMs, a
     *  Long, is droppable; prompt, a non-null String, is not - the
     *  generated converter errors on a missing column). The same rule the
     *  list projections already carry. */
    fun searchAnySql(terms: List<String>): androidx.sqlite.db.SupportSQLiteQuery {
        // Review finding (TASK-1134 round, pre-existing hole this function
        // already carried): an empty terms list built "WHERE ( OR ...)",
        // a SQLite parse error; an all-short-words Ask question landed in
        // Error with the parser's message instead of the empty result the
        // caller's fallback expects.
        if (terms.isEmpty()) return androidx.sqlite.db.SimpleSQLiteQuery(
            "SELECT id, timestamp, taskId, type, status, prompt, result, senderName, resultInParts FROM logs WHERE 0")
        // TASK-1130: a spilled row's `result` column holds only the inline
        // prefix, so the WHERE also carries the TASK-1122 EXISTS arm over
        // transcript_parts, the twin of searchAllRaw's EXISTS arm (same
        // reader-law guards via [PARTS_GUARD_PREFIX]; only the LIKE tail
        // differs by binding shape). The terms' text-LIKEs OR-group INSIDE
        // one EXISTS instead of one EXISTS per term: identical match
        // semantics, one seek per row instead of one per term.
        // logs.resultInParts = 1 leads the non-join conjuncts: a plain
        // outer read with no seek, and spilled rows are the minority, so
        // most rows bail before the parts index lookup.
        val patterns = terms.map { "%" + likeLiteral(it) + "%" }
        val inlineLikes = patterns.joinToString(" OR ") { "result LIKE ? ESCAPE '\\'" }
        val partsLikes = patterns.joinToString(" OR ") { "transcript_parts.text LIKE ? ESCAPE '\\'" }
        // TASK-1134: the boundary-window EXISTS arms, positional twins of
        // searchAllRaw's (the window concat per seam; the pattern binds
        // into the window LIKE the same way it binds into the per-side
        // ones). Only terms that CAN straddle build arms at all (more
        // than one CODE POINT, counted the way SQLite's length()/substr()
        // count: a lone surrogate pair is one char there and cannot
        // straddle a code-point-aligned seam), so the SQL needs no length
        // guard and the args stay two parallel pairs in textual ? order:
        // per-side (inline, parts), then the two windows. Each window
        // pattern binds its term three times: the two length() reads want
        // the RAW term, the LIKE the escaped pattern.
        val windowTerms = terms.filter { it.codePointCount(0, it.length) > 1 }
        val windowPatterns = windowTerms.map { "%" + likeLiteral(it) + "%" }
        fun windowLikes(left: String, right: String) = windowPatterns.indices
            .joinToString(" OR ") {
                "substr($left, -length(?) + 1) || substr($right, 1, length(?) - 1) LIKE ? ESCAPE '\\'"
            }
        val windowArgs = windowTerms.flatMapIndexed { i, t ->
            listOf(t, t, windowPatterns[i])
        }
        val args = (patterns + patterns + windowArgs + windowArgs).toTypedArray()
        val windowArms = if (windowTerms.isEmpty()) "" else
            " OR EXISTS (SELECT 1 FROM transcript_parts WHERE $PARTS_GUARD_PREFIX" +
                "AND transcript_parts.partIndex = 0 AND (${windowLikes("logs.result", "transcript_parts.text")})) " +
                "OR EXISTS (SELECT 1 FROM transcript_parts a JOIN transcript_parts b " +
                "ON b.taskId = a.taskId AND b.kind = a.kind AND b.partIndex = a.partIndex + 1 " +
                "WHERE $AB_GUARD AND (${windowLikes("a.text", "b.text")}))"
        return androidx.sqlite.db.SimpleSQLiteQuery(
            "SELECT id, timestamp, taskId, type, status, prompt, result, senderName, resultInParts FROM logs " +
                "WHERE ($inlineLikes OR EXISTS (SELECT 1 FROM transcript_parts " +
                "WHERE $PARTS_GUARD_PREFIX AND ($partsLikes))$windowArms) " +
                "ORDER BY timestamp DESC", args)
    }

    /** TASK-613: escapes SQL LIKE wildcards for [searchAllRaw]'s ESCAPE clause. */
    private fun likeLiteral(query: String): String =
        query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    /** TASK-1122 increment 2: the cues reader law's inputs, by taskId
     *  (suspend arm; superseded [getSegments], the raw column read a
     *  spilled row's consumer cannot reassemble from). */
    @Query("SELECT taskId, segments, segmentsInParts FROM logs WHERE taskId = :taskId LIMIT 1")
    suspend fun getSegmentsMetaByTaskId(taskId: String): StoredCuesMeta?

    /** TASK-1122 increment 2: the cues reader law's inputs, observed by row
     *  id (the detail view's flow arm; Room tracks `logs` for invalidation). */
    @Query("SELECT taskId, segments, segmentsInParts FROM logs WHERE id = :id LIMIT 1")
    fun getSegmentsMeta(id: String): Flow<StoredCuesMeta?>

    /**
     * TASK-1132: the heavy payload point reads, SLICED. A whole-column read
     * of a marathon row's multi-MB raw or first pass dies on the same 2MB
     * CursorWindow the list projections hit (Fable's probe: a lone 2.2M
     * column throws); SUBSTR hands the window a bounded slice while SQLite
     * decodes the full value in engine memory. [TranscriptTextStore] owns
     * the reassembly loop (one shape for both columns); :start is 1-based
     * chars, null means the column is null.
     */
    @Query("SELECT SUBSTR(rawTranscript, :start, :chars) FROM logs WHERE id = :id")
    suspend fun rawTranscriptSlice(id: String, start: Int, chars: Int): String?

    @Query("SELECT SUBSTR(firstPassTranscript, :start, :chars) FROM logs WHERE id = :id")
    suspend fun firstPassTranscriptSlice(id: String, start: Int, chars: Int): String?

    /**
     * TASK-1132: the sliced reads' observed arms. LENGTH is computed in
     * engine memory (the window carries an Int), the flow re-emits on any
     * logs write, and distinctUntilChanged on the length keeps an unchanged
     * payload from re-running the slice loop; null = the column is null.
     * The payload is rewritten wholesale by the terminal landing (never
     * edited in place), so length equality is value equality here.
     */
    @Query("SELECT LENGTH(rawTranscript) FROM logs WHERE id = :id")
    fun rawTranscriptLength(id: String): Flow<Int?>

    @Query("SELECT LENGTH(firstPassTranscript) FROM logs WHERE id = :id")
    fun firstPassTranscriptLength(id: String): Flow<Int?>

    /** TASK-820 (GH #128): records the auto-save outcome on the row (at
     *  most one of the three fields set; null folder+file+reason = no save ran). */
    @Query("UPDATE logs SET savedFolderName = :savedFolderName, savedFileName = :savedFileName, saveFailureReason = :saveFailureReason WHERE taskId = :taskId")
    suspend fun setSaveOutcome(taskId: String, savedFolderName: String?, savedFileName: String?, saveFailureReason: String?)

    /** TASK-598 F2's stored-transcript read was superseded by
     *  [getResultMeta] + the parts seam in TASK-1122 (a bare result read
     *  hands a spilled row's consumer the prefix alone).
     *
     *  TASK-1132: the whole-row SELECT * named every heavy column, and its
     *  two consumers (the resume gate's existence check and the cancel
     *  close's status/result guard) read light fields only; the same lean
     *  list shape as [getById] replaces it. First-match LIMIT 1 semantics
     *  unchanged (the terminal writes' id subquery mirrors them). */
    @Query("SELECT id, timestamp, taskId, type, status, prompt, result, errorMessage, durationMs, " +
        "filePath, audioDurationSeconds, sourcePackageName, isPartial, failedChunkCount, " +
        "senderName, modelName, summary, summarySkipReason, speakerSkipReason, failureContext, processingContext, detectedLanguage, languagePin, savedFolderName, savedFileName, saveFailureReason, contentHash, switchedToSibling, engineFallbackFrom, originTimestampMs, originDayOnly, resultInParts, segmentsInParts FROM logs WHERE taskId = :taskId ORDER BY id LIMIT 1")
    suspend fun getByTaskId(taskId: String): LogEntity?

    /** TASK-1207: the reading hosts' refresh probe needs only the state
     *  columns (a marathon row's result prefix reaches ~900KB and a live
     *  poll must not drag it; length(result) is the text-change signal the
     *  preview landing writes, capped with the preview itself so it tracks
     *  exactly what the reading surface can render). First-match LIMIT 1
     *  semantics as [getByTaskId]; the status maps through
     *  [parseLogStatus]. */
    @Query("SELECT status, length(result) AS resultLength FROM logs WHERE taskId = :taskId ORDER BY id LIMIT 1")
    suspend fun probeRefreshStateByTaskId(taskId: String): RefreshProbe?

    /**
     * TASK-1339 AC#3: the sibling-switch stamp, ONE column, no payload
     * (getByTaskId drags a marathon row's ~900KB result for one flag).
     * First-match LIMIT 1 semantics as [getByTaskId]; null when no row
     * carries the id (the reader maps null to off, not to an error).
     */
    @Query("SELECT switchedToSibling FROM logs WHERE taskId = :taskId ORDER BY id LIMIT 1")
    suspend fun switchedToSiblingByTaskId(taskId: String): Boolean?

    /**
     * TASK-1409 B2-fix (rule 2, /simplify round): the fallback-stamp twin
     * of [switchedToSiblingByTaskId] (single column, both result surfaces
     * read it through [readEngineFallbackStamp]).
     */
    @Query("SELECT engineFallbackFrom FROM logs WHERE taskId = :taskId ORDER BY id LIMIT 1")
    suspend fun engineFallbackFromByTaskId(taskId: String): String?

    /** The fallback-row projection the duplicate guard's leg reads (TASK-390: no full-row SELECT on a hot path). */
    data class FallbackRowByHash(val taskId: String, val modelName: String?)

    /** TASK-1207: the refresh probe's two columns, no payload. */
    data class RefreshProbe(val status: String, val resultLength: Long)

    /**
     * TASK-1159: the SPI nav probe's existence check, MIRRORING getAll's
     * render window (ORDER BY timestamp DESC LIMIT 500; keep the two
     * literals in sync). The highlight channel the history:&lt;task id&gt;
     * token routes to consumes that capped list, so a row beyond the
     * window cannot be scrolled to or expanded: existence alone would let
     * a silent no-op through the validation that exists to catch it.
     */
    @Query("SELECT EXISTS(SELECT 1 FROM logs WHERE taskId = :taskId AND id IN " +
        "(SELECT id FROM logs ORDER BY timestamp DESC LIMIT 500))")
    suspend fun existsInRecentHistoryWindow(taskId: String): Boolean

    /** GH #211: the Markdown auto-save needs exactly one column of the row
     *  the completion just wrote; the entity projection above would drag the
     *  whole transcript along for it. */
    @Query("SELECT summary FROM logs WHERE taskId = :taskId LIMIT 1")
    suspend fun summaryByTaskId(taskId: String): String?

    /** GH #223 (TASK-1195): the auto-save's source-audio naming, the worker
     *  twin's lean read of the same row (the service twin reads the path off
     *  its in-memory request instead). */
    @Query("SELECT filePath FROM logs WHERE taskId = :taskId LIMIT 1")
    suspend fun filePathByTaskId(taskId: String): String?

    /**
     * TASK-1335: the deferred orphan sweep's ownership corpus, every row's
     * stored path. Only the path column (TASK-390 column-scoped rule); the
     * caller canonicalizes both sides before comparing, so a Tasker-forwarded
     * raw spelling and the app's stamped spelling of one file still match.
     */
    @Query("SELECT DISTINCT filePath FROM logs WHERE filePath IS NOT NULL")
    suspend fun distinctFilePaths(): List<String>

    /** TASK-912: the SPI log_read op reads one row without a run-as DB pull.
     *  Same lean projection as the list queries: the heavy segments,
     *  firstPassTranscript and rawTranscript blobs stay out of the row
     *  (Room reads them as their null defaults; the partial-entity column
     *  list is compile-checked; heavy payloads go through
     *  [TranscriptTextStore]'s sliced reads since TASK-1132). */
    @Query("SELECT id, timestamp, taskId, type, status, prompt, result, errorMessage, durationMs, " +
        "filePath, audioDurationSeconds, sourcePackageName, isPartial, failedChunkCount, " +
        "senderName, modelName, summary, summarySkipReason, speakerSkipReason, failureContext, processingContext, detectedLanguage, languagePin, savedFolderName, savedFileName, saveFailureReason, contentHash, switchedToSibling, engineFallbackFrom, originTimestampMs, originDayOnly, resultInParts, segmentsInParts FROM logs WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): LogEntity?

    /** TASK-912: the SPI log_delete sweep (marker parameterized; the SPI owns the literal). */
    @Query("DELETE FROM logs WHERE modelName = :modelName")
    suspend fun deleteByModelName(modelName: String): Int

    /** Records which model handled a task (GH #45); written as soon as the backend is loaded. */
    @Query("UPDATE logs SET modelName = :modelName WHERE taskId = :taskId")
    suspend fun setModelName(taskId: String, modelName: String)

    /** TASK-909/904: the load retried on a sibling variant and succeeded; the
     *  row carries the note so the variant switch is visible in-app. */
    @Query("UPDATE logs SET switchedToSibling = 1 WHERE taskId = :taskId")
    suspend fun setSwitchedToSibling(taskId: String)

    /**
     * TASK-1409 B2 (criterion 3): the engine-fallback provenance on the
     * SUCCESS row (which backend could not serve the note; the row's own
     * model name names the engine that decoded).
     */
    @Query("UPDATE logs SET engineFallbackFrom = :backendId WHERE taskId = :taskId")
    suspend fun setEngineFallbackFrom(taskId: String, backendId: String)

    // ---- GH #51 status transitions ----
    // The SQL IN-lists below are the single source for the non-terminal set,
    // including the legacy "PENDING" spelling written before the QUEUED/PROCESSING
    // split; Kotlin callers must not keep their own copy.

    /**
     * Promotes a row to PROCESSING when work starts; terminal rows (and
     * absent rows) are untouched. TASK-1037: PAUSED is in the list because a
     * session resume re-enters PROCESSING through the same promotion the
     * fresh run used (the state machine's "QUEUED then PROCESSING" row);
     * every CLOSE below still deliberately excludes it (a parked row is
     * live work, not lost work).
     */
    @Query("UPDATE logs SET status = 'PROCESSING' WHERE taskId = :taskId AND status IN ('QUEUED', 'PROCESSING', 'PENDING', 'PAUSED')")
    suspend fun promoteToProcessing(taskId: String)

    /**
     * TASK-1037 (GH #190): parks a PROCESSING row as PAUSED when a session
     * stint ends without completing (a cooperative pause honored at a chunk
     * boundary, or the cold-start recovery finding an ACTIVE session row
     * after a process death). Column-scoped (the TASK-390 rule): it cannot
     * resurrect a row another path just closed.
     */
    @Query("UPDATE logs SET status = 'PAUSED', errorMessage = :errorMessage WHERE taskId = :taskId AND status = 'PROCESSING'")
    suspend fun parkProcessingAsPaused(taskId: String, errorMessage: String?)

    /**
     * TASK-1037 (GH #190): the state machine's close-as-partial arm for a
     * parked row (resume refused on a fingerprint/model mismatch, or the
     * user cancelling a paused run): ERROR with the assembled text kept and
     * isPartial forced, so the History row says what happened and what
     * survived. Guarded to PAUSED: every other close keeps its own arms.
     */
    @Query("UPDATE logs SET status = 'ERROR', errorMessage = :errorMessage, isPartial = 1 WHERE taskId = :taskId AND status = 'PAUSED'")
    suspend fun closePausedAsError(taskId: String, errorMessage: String)

    /** Fails a single non-terminal row (cancellation / interruption paths). */
    @Query("UPDATE logs SET status = 'ERROR', errorMessage = :errorMessage, durationMs = :durationMs WHERE taskId = :taskId AND status IN ('QUEUED', 'PROCESSING', 'PENDING')")
    suspend fun failNonTerminal(taskId: String, errorMessage: String, durationMs: Long)

    /** Fails the non-terminal rows of the given tasks in one round trip (batch cancel). */
    @Query("UPDATE logs SET status = 'ERROR', errorMessage = :errorMessage WHERE taskId IN (:taskIds) AND status IN ('QUEUED', 'PROCESSING', 'PENDING')")
    suspend fun failNonTerminalForTaskIds(taskIds: List<String>, errorMessage: String)

    /**
     * Fails every non-terminal row at once (cold-start sweep): rows left QUEUED or
     * PROCESSING (or the legacy "PENDING") by a process death can never complete.
     * Safe to run only at process start, before the transcription service can be
     * running in this same process. Returns the closed-row count (Room
     * rowcount): the caller reports it as the generic interrupted batch size.
     */
    @Query("UPDATE logs SET status = 'ERROR', errorMessage = :reason WHERE status IN ('QUEUED', 'PROCESSING', 'PENDING')")
    suspend fun failAllNonTerminal(reason: String): Int

    /**
     * TASK-684: the orphaned rows the cold-start pass classifies. Same
     * non-terminal set as [failAllNonTerminal]; read BEFORE any close so the
     * classifier sees the rows exactly as the process death left them.
     *
     * TASK-1132: the same lean projection as the list queries. The
     * classifier reads identity and filePath only, and a row-scanning
     * SELECT must not name the heavy payload columns even though
     * non-terminal rows never carry them today (the query shape is the
     * contract; the projection test pins the list twins).
     */
    @Query("SELECT id, timestamp, taskId, type, status, prompt, result, errorMessage, durationMs, " +
        "filePath, audioDurationSeconds, sourcePackageName, isPartial, failedChunkCount, " +
        "senderName, modelName, summary, summarySkipReason, speakerSkipReason, failureContext, processingContext, detectedLanguage, languagePin, savedFolderName, savedFileName, saveFailureReason, contentHash, switchedToSibling, engineFallbackFrom, originTimestampMs, originDayOnly, resultInParts, segmentsInParts FROM logs WHERE status IN ('QUEUED', 'PROCESSING', 'PENDING')")
    suspend fun getNonTerminal(): List<LogEntity>

    /**
     * TASK-684 (GH #109): closes one row as the OEM-freezer suspension the
     * classifier proved (ERROR status + the typed failureContext marker, so
     * consumers need no locale-dependent string match). Guarded to
     * non-terminal rows like every other close; runs BEFORE
     * [failAllNonTerminal], which then skips the already-terminal row.
     */
    @Query("UPDATE logs SET status = 'ERROR', errorMessage = :errorMessage, failureContext = :failureContext " +
        "WHERE taskId = :taskId AND status IN ('QUEUED', 'PROCESSING', 'PENDING')")
    suspend fun markSuspendedBySystem(taskId: String, errorMessage: String, failureContext: String?)


    /**
     * TASK-390: column-scoped interim write. The previous read-modify-write
     * (getByTaskId + whole-row update) could copy a stale status back over a row
     * that a concurrent failNonTerminal/failAllNonTerminal had just closed,
     * resurrecting it as a ghost in-flight row with the error message wiped.
     * Scoping the UPDATE to these columns makes status resurrection impossible.
     *
     * TASK-1122 increment 3: the interim landing's write, the twin of
     * [updateRunTerminalRaw]'s shape (the id subquery pins the write to ONE
     * row, getByTaskId's first-match semantics; a bare taskId match would
     * clobber every row sharing the taskId). [TranscriptTextStore] runs it
     * INSIDE its spill transaction with pre-decided columns. isPartial is
     * baked to 1 because every caller is a partial write (the throttled
     * preview and the one-shot full-text landings); returns the affected-row
     * count, 0 means the row is gone and stays gone.
     */
    @Query("UPDATE logs SET result = :result, isPartial = 1, resultInParts = :resultInParts " +
        "WHERE taskId = :taskId AND id = (SELECT id FROM logs WHERE taskId = :taskId ORDER BY id LIMIT 1)")
    suspend fun updateInterimResultFlagged(taskId: String, result: String, resultInParts: Boolean): Int

    /**
     * TASK-1136: the interim write's companion promotion. InferenceService
     * inserts the QUEUED entry in a launched coroutine and calls
     * processQueue() synchronously right after; with an empty queue
     * markProcessing's promotion races AHEAD of the insert (0 rows touched)
     * and the row then sits QUEUED for the whole run (observed on the 4.59h
     * gauntlet: chunks and previews landing on a QUEUED row). The first
     * interim write proves work is running, so its landing carries this
     * taskId-wide promotion: scoped to QUEUED and the legacy PENDING
     * spelling only, so PAUSED (a parked stint is live work) and every
     * terminal row keep their TASK-390 immunity. TaskId-wide on purpose:
     * the text columns pin to the first-match row (the id-subquery contract
     * above) but every status reader reads the NEWEST row, so a first-match
     * promotion would miss the fresh QUEUED sibling on a legacy dup-row id.
     */
    @Query("UPDATE logs SET status = 'PROCESSING' WHERE taskId = :taskId AND status IN ('QUEUED', 'PENDING')")
    suspend fun promoteQueuedByTaskId(taskId: String)

    /**
     * TASK-568: decoded audio seconds at the failure point, column-scoped
     * like [updateInterimResultFlagged]. Written by the streaming catches when a
     * run dies mid-stream, so the ERROR row can say decoded-of-total; the
     * success path keeps durationMs as processing time and never calls this.
     */
    @Query("UPDATE logs SET durationMs = :durationMs WHERE taskId = :taskId")
    suspend fun updateFailureDecodedMs(taskId: String, durationMs: Long)

    /** TASK-570: structured failure diagnostics, column-scoped (JSON from
     *  [FailureContextJson]); written once at failure time. */
    @Query("UPDATE logs SET failureContext = :json WHERE taskId = :taskId")
    suspend fun updateFailureContext(taskId: String, json: String?)

    /** Same TASK-390 contract as [updateInterimResultFlagged], for the duration column. */
    @Query("UPDATE logs SET audioDurationSeconds = :seconds WHERE taskId = :taskId")
    suspend fun updateAudioDuration(taskId: String, seconds: Double)

    /**
     * TASK-1122 (GH #190): the success landing, column-scoped (the
     * TASK-390 rule extended to the terminal close). The previous
     * read-modify-write (getByTaskId SELECT * + whole-row update) read the
     * row's full payload back through the window, which is the first wall
     * a marathon run hits; this writes exactly the terminal columns the
     * orchestrator's logSuccess owns. Returns the affected-row count: 0
     * means the row is gone and stays gone (deleted-stays-deleted, no
     * resurrect; the pre-1122 `?: return` read guarded the same thing).
     * The result column and flag arrive pre-decided by
     * [TranscriptTextStore.withLanded], which runs this INSIDE its
     * spill transaction. The id subquery pins the write to ONE row
     * (getByTaskId's first-match semantics): a bare taskId match would
     * clobber every row sharing the taskId.
     */
    @Query("UPDATE logs SET status = :status, result = :result, resultInParts = :resultInParts, " +
        "durationMs = :durationMs, errorMessage = :errorMessage, isPartial = :isPartial, " +
        "failedChunkCount = :failedChunkCount, rawTranscript = :rawTranscript, summary = :summary, " +
        "summarySkipReason = :summarySkipReason, speakerSkipReason = :speakerSkipReason, segments = :segments, " +
        "segmentsInParts = :segmentsInParts, " +
        "processingContext = :processingContext, firstPassTranscript = :firstPassTranscript, " +
        "detectedLanguage = :detectedLanguage, languagePin = :languagePin " +
        "WHERE taskId = :taskId AND id = (SELECT id FROM logs WHERE taskId = :taskId ORDER BY id LIMIT 1)")
    suspend fun updateRunTerminalRaw(
        taskId: String,
        status: String,
        result: String,
        resultInParts: Boolean,
        durationMs: Long,
        errorMessage: String?,
        isPartial: Boolean,
        failedChunkCount: Int,
        rawTranscript: String?,
        summary: String?,
        summarySkipReason: String?,
        speakerSkipReason: String?,
        segments: String?,
        segmentsInParts: Boolean,
        processingContext: String?,
        firstPassTranscript: String?,
        detectedLanguage: String?,
        languagePin: String?,
    ): Int

    /** [updateRunTerminalRaw]'s POJO arm (Room @Query strings cannot bind
     *  parameter fields, so the columns flatten here; the raw method is the
     *  generated binding, this is the caller surface). */
    suspend fun updateRunTerminal(taskId: String, t: RunTerminalColumns): Int =
        updateRunTerminalRaw(
            taskId = taskId,
            status = t.status,
            result = t.result,
            resultInParts = t.resultInParts,
            durationMs = t.durationMs,
            errorMessage = t.errorMessage,
            isPartial = t.isPartial,
            failedChunkCount = t.failedChunkCount,
            rawTranscript = t.rawTranscript,
            summary = t.summary,
            summarySkipReason = t.summarySkipReason,
            speakerSkipReason = t.speakerSkipReason,
            segments = t.segments,
            segmentsInParts = t.segmentsInParts,
            processingContext = t.processingContext,
            firstPassTranscript = t.firstPassTranscript,
            detectedLanguage = t.detectedLanguage,
            languagePin = t.languagePin,
        )

    /**
     * TASK-1122: the error close, column-scoped like [updateRunTerminal]
     * (logError's whole-row rewrite read the row back for the durationMs
     * fallback alone; the fallback now rides [durationMsByTaskId]).
     */
    @Query("UPDATE logs SET status = 'ERROR', errorMessage = :errorMessage, durationMs = :durationMs " +
        "WHERE taskId = :taskId")
    suspend fun closeAsError(taskId: String, errorMessage: String, durationMs: Long): Int

    /** TASK-1122: logError's durationMs fallback source (the decoded-at-
     *  failure figure updateFailureDecodedMs wrote); null when the row is
     *  gone (deleted stays deleted). */
    @Query("SELECT durationMs FROM logs WHERE taskId = :taskId LIMIT 1")
    suspend fun durationMsByTaskId(taskId: String): Long?

    /** TASK-1122: the reader law's inputs, by taskId (suspend arm). */
    @Query("SELECT taskId, result, resultInParts FROM logs WHERE taskId = :taskId LIMIT 1")
    suspend fun getResultMetaByTaskId(taskId: String): StoredResultMeta?

    /** TASK-1122: the reader law's inputs, observed by row id (the detail
     *  view's flow arm; Room tracks `logs` for invalidation). */
    @Query("SELECT taskId, result, resultInParts FROM logs WHERE id = :id LIMIT 1")
    fun getResultMeta(id: String): Flow<StoredResultMeta?>

    /**
     * TASK-1122: the backup export's paged read. Deliberately NOT the
     * full-row [pageBefore] shape: a SELECT * sums every length-scaling
     * TEXT column of a marathon row into one window read, which is the
     * 2MB wall. This drops result (the archive writes the assembled full
     * text through [TranscriptTextStore.fullTextOf]) plus the heavy
     * columns the export fetches per row instead
     * ([TranscriptTextStore.fullRawTranscriptOf]/[fullCuesOf]/
     * [fullFirstPassOf], the sliced reads since TASK-1132; the former
     * one-column point reads died on a marathon row's multi-MB payload).
     */
    @Query("SELECT id, timestamp, taskId, type, status, prompt, '' AS result, errorMessage, durationMs, " +
        "filePath, audioDurationSeconds, sourcePackageName, isPartial, failedChunkCount, " +
        "senderName, modelName, summary, summarySkipReason, speakerSkipReason, failureContext, processingContext, " +
        "detectedLanguage, languagePin, savedFolderName, savedFileName, saveFailureReason, " +
        "contentHash, switchedToSibling, engineFallbackFrom, originTimestampMs, originDayOnly, resultInParts, segmentsInParts FROM logs " +
        "WHERE timestamp < :beforeTimestamp ORDER BY timestamp DESC LIMIT :limit")
    suspend fun pageExportLean(beforeTimestamp: Long, limit: Int): List<LogEntity>

    // ---- TASK-1122: row deletes cascade to their spill parts ----
    // The reader law makes orphan parts invisible, so a torn delete window
    // never corrupts a read; the cascade keeps the storage reclaimed. The
    // @Transaction default methods pair the two statements atomically.

    @Query("DELETE FROM transcript_parts WHERE taskId IN (SELECT taskId FROM logs WHERE id = :id)")
    suspend fun deletePartsOfLogId(id: String)

    @androidx.room.Transaction
    suspend fun deleteByIdWithParts(id: String): Int {
        deletePartsOfLogId(id)
        return deleteById(id)
    }

    @Query("DELETE FROM transcript_parts WHERE taskId IN (SELECT taskId FROM logs WHERE modelName = :modelName)")
    suspend fun deletePartsOfModelName(modelName: String)

    @androidx.room.Transaction
    suspend fun deleteByModelNameWithParts(modelName: String): Int {
        // Parts first: the subquery reads the taskIds off the logs rows
        // this same transaction is about to delete.
        deletePartsOfModelName(modelName)
        return deleteByModelName(modelName)
    }

    // TASK-1133 review: the history wipe spares the crash-recovery seed's
    // rows (kind-scoped): a clear-all during a live non-session run must
    // not disarm the one full-text copy a hard kill would need.
    @Query("DELETE FROM transcript_parts WHERE kind != '" + TranscriptPartEntity.KIND_SEED + "'")
    suspend fun deleteAllParts()

    @androidx.room.Transaction
    suspend fun deleteAllWithParts() {
        deleteAllParts()
        deleteAll()
    }

    /** TASK-336: rows closed by the cold-start sweep = the process died mid-transcription (OEM background kill).
     * TASK-684: suspension rows count too. The failureContext marker is the
     * locale-independent signal (the row's errorMessage is localized, so a
     * LIKE on it would miss every translated row); the literal token must
     * stay in sync with SuspendedRunRecovery.SUSPENDED_ERROR_CLASS, the way
     * the non-terminal set above stays in this file and not in Kotlin. */
    @Query("SELECT COUNT(*) FROM logs WHERE (errorMessage LIKE 'Interrupted by app restart%' " +
        "OR failureContext LIKE '%\"errorClass\":\"SystemSuspended\"%') AND timestamp > :since")
    suspend fun countInterruptedSince(since: Long): Int
}

/**
 * TASK-1339 AC#3: the ONE fail-open read of the sibling-switch stamp, the
 * fact both result-notification surfaces deliver (InferenceService and
 * TranscriptionNotificationListener). Fail-open keeps a diagnostics read
 * from taking the result post down; centralizing it here means the read
 * policy cannot drift between the callers the same way the render cannot
 * (both surfaces read [LogDao.switchedToSiblingByTaskId]'s single column).
 */
suspend fun LogDao.readSiblingStamp(taskId: String): Boolean =
    runCatching { switchedToSiblingByTaskId(taskId) == true }.getOrDefault(false)

/**
 * TASK-1409 B2-fix (rule 2, /simplify round): the fallback-stamp twin of
 * [readSiblingStamp]: one column, fail-open. Both result-notification
 * surfaces read this instead of materializing the row.
 */
suspend fun LogDao.readEngineFallbackStamp(taskId: String): Boolean =
    runCatching { engineFallbackFromByTaskId(taskId) != null }.getOrDefault(false)
