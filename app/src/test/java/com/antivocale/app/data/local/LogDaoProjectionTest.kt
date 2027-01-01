package com.antivocale.app.data.local

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * GH #43 device trial (2026-09-20): the list queries project explicit
 * columns, and a column added to LogEntity without touching both
 * projections silently reads back as null (the row HAD the first pass;
 * the expanded card never rendered it). Pins every projected column
 * against the entity so the next added column fails this test, not a
 * device trial.
 */
@RunWith(AndroidJUnit4::class)
class LogDaoProjectionTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: LogDao

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.logDao()
    }

    @After
    fun tearDown() {
        try { db.close() } catch (_: Exception) {}
    }

    /**
     * TASK-595 F4: the old fixture left nullable fields at their null
     * defaults, so a column missing from BOTH projections read as null on
     * both sides of the data-class equality and the pin stayed green with a
     * real gap (segments was exactly that). Every nullable field is now
     * populated non-null, and the columns the list projections deliberately
     * EXCLUDE are an explicit allowlist asserted null, not an accident:
     * adding a LogEntity column without touching this test or the lists
     * fails HERE first.
     */
    private val leanAllowlist = setOf("segments", "firstPassTranscript", "rawTranscript")

    @Test
    fun `both list projections return every entity column`() = runBlocking {
        val full = LogEntity(
            id = "id",
            timestamp = 1_000_000L,
            taskId = "task",
            type = "AUDIO",
            status = "SUCCESS",
            prompt = "p",
            result = "r",
            errorMessage = "e",
            durationMs = 16_000L,
            filePath = "/f",
            audioDurationSeconds = 2.0,
            sourcePackageName = "pkg",
            isPartial = false,
            failedChunkCount = 1,
            modelName = "m",
            senderName = "Chiara",
            rawTranscript = "raw",
            // The lean columns too: a null here would hide a projection gap.
            segments = """[{"startMs":0,"endMs":9,"text":"c"}]""",
            summary = "s",
            summarySkipReason = "skip",
            // TASK-1058: the fixture's own contract (non-null, so a column
            // missing from a projection fails here).
            speakerSkipReason = "no_timeline",
            failureContext = "fx",
            processingContext = "{}",
            firstPassTranscript = "first",
            detectedLanguage = "de",
            languagePin = "it",
            // TASK-820: the projection fixture must exercise the new
            // save-outcome columns non-null (the test's own contract).
            savedFolderName = "Download", savedFileName = "note.srt",
            saveFailureReason = "fixture",
            // TASK-842: the guard's column rides the same non-null rule.
            contentHash = "abc123",
            // TASK-1409 B2: same rule for the engine-fallback provenance
            // (the tripwire the fixture's own contract demands).
            engineFallbackFrom = "tinyasr",
            // TASK-1040: same rule for the original-message moment.
            originTimestampMs = 1_789_999_000_000L,
            // TASK-1316: same rule for the day-only flag, set TRUE so a
            // projection that silently defaults it to false fails here.
            originDayOnly = true,
            // TASK-1122: same rule for the storage-shape flag, set TRUE so
            // a projection that silently defaults it to false fails here
            // (false would read false-with-or-without the column).
            resultInParts = true,
            // TASK-1122 increment 2: the cues spill flag rides the same
            // non-null rule, set TRUE so a projection that silently
            // defaults it fails here.
            segmentsInParts = true,
        )
        dao.insert(full)

        val fromGetAll = dao.getAll().first().single()
        val fromSearch = dao.searchAll("r").first().single()

        // Per-field assertions against the allowlist, not bare data-class
        // equality: equality alone cannot distinguish "excluded" from
        // "coincidentally null".
        fun checkProjection(source: String, read: Any?, written: Any?, name: String) {
            if (name in leanAllowlist) {
                assertNull(
                    "$name is in the lean allowlist but the $source projection " +
                        "carried it: either the allowlist is stale or the " +
                        "projection grew a heavy column",
                    read)
            } else {
                assertEquals(
                    "$name lost or altered by the $source projection " +
                        "(add it to BOTH list queries or remove the column)",
                    written, read)
            }
        }
        for (field in LogEntity::class.java.declaredFields) {
            if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
            field.isAccessible = true
            val name = field.name
            val written = field.get(full)
            if (name !in leanAllowlist) {
                // Mechanically enforce the fixture rule: a nullable field
                // left null in the fixture re-opens the F4 hole (null
                // equals null, pin green with a real projection gap).
                assertNotNull("fixture left $name null: populate it non-null", written)
            }
            checkProjection("getAll", field.get(fromGetAll), written, name)
            checkProjection("searchAll", field.get(fromSearch), written, name)
        }
    }
    @Test
    fun `the duplicate guard matches SUCCESS rows only, newest first`() = runBlocking {
        // TASK-842: the interactive dialog's lookup. ERROR rows must NOT
        // match (their re-share retries naturally), PROCESSING rows must
        // NOT match (an in-flight duplicate queues, no false dialog), and
        // among SUCCESS rows the newest wins. TASK-1130: the hit is the
        // taskId alone (the dialog's "open this row" field), so distinct
        // taskIds are what the assertion reads.
        val base = LogEntity(
            id = "base", timestamp = 0L,
            taskId = "dup", type = "AUDIO", status = "SUCCESS",
            contentHash = "hash-x", modelName = "Parakeet TDT")
        dao.insert(base.copy(id = "err", timestamp = 1L, status = "ERROR", taskId = "dup-err"))
        dao.insert(base.copy(id = "old", timestamp = 2L, taskId = "dup-old"))
        dao.insert(base.copy(id = "new", timestamp = 3L, taskId = "dup-new"))
        dao.insert(base.copy(id = "proc", timestamp = 4L, status = "PROCESSING", taskId = "dup-proc"))
        val hit = dao.findTaskIdByContentHashAndModel("hash-x", "Parakeet TDT")
        assertEquals("newest SUCCESS row wins", "dup-new", hit)
        assertNull("null-hash rows never match",
            dao.findTaskIdByContentHashAndModel("absent", "Parakeet TDT"))
    }

    /**
     * TASK-1130: a marathon two-pass row's rawTranscript and
     * firstPassTranscript stay multi-MB inline (only `result`/`segments`
     * spill through the parts seam). Robolectric runs real SQLite with the
     * Android CursorWindow default, so a SELECT * over this row throws
     * SQLiteBlobTooBigException; each test below is red against the
     * pre-1130 whole-row queries and proves the surviving query moves no
     * payload column through the window. The probe on the CURRENT tree
     * (2026-12-05) threw android.database.sqlite.SQLiteBlobTooBigException,
     * so these are behavioral, not column-list pins.
     */
    private fun fatRow(
        id: String, taskId: String, timestamp: Long,
        result: String = "the needle in the haystack",
        status: String = "SUCCESS",
    ) = LogEntity(
        id = id, timestamp = timestamp, taskId = taskId, type = "AUDIO",
        status = status, prompt = "p", result = result,
        errorMessage = "e", durationMs = 16_000L, filePath = "/f",
        audioDurationSeconds = 2.0, sourcePackageName = "pkg", isPartial = false,
        failedChunkCount = 0, modelName = "m", senderName = "Chiara",
        rawTranscript = "r".repeat(1_200_000),
        summary = "s", summarySkipReason = "skip",
        processingContext = "{}", firstPassTranscript = "f".repeat(1_200_000),
        contentHash = "hash-fat",
    )

    @Test
    fun `the Ask term scan survives a fat row`() = runBlocking {
        dao.insert(fatRow("fat", "task-fat", 1L))
        dao.insert(LogEntity(id = "lean", timestamp = 2L, taskId = "task-lean",
            type = "AUDIO", status = "SUCCESS", prompt = "p", result = "the needle here too"))
        val hits = dao.searchAnyRaw(dao.searchAnySql(listOf("needle")))
        assertEquals(listOf("task-lean", "task-fat"), hits.map { it.taskId })
        // The columns the Ask consumer actually reads arrive intact.
        assertEquals("the needle in the haystack", hits.last().result)
        assertEquals("Chiara", hits.last().senderName)
    }

    @Test
    fun `the Ask term scan reaches a term living only past a spilled row's prefix`() = runBlocking {
        // TASK-1130: searchAnySql's OR-of-LIKEs matched only `result`,
        // which on a flag-1 row holds the preview prefix, so a term living
        // solely in the spilled tail never matched even though
        // searchAllRaw's EXISTS arm already covered exactly that case.
        // Red first: against the pre-fix SQL this returns nothing.
        dao.insert(LogEntity(
            id = "ask-spilled", timestamp = 6_000_000L, taskId = "t-ask-spill",
            type = "AUDIO", status = "SUCCESS", result = "the inline prefix mentions alpha",
            resultInParts = true))
        db.transcriptPartDao().insertAll(listOf(
            TranscriptPartEntity("t-ask-spill", TranscriptPartEntity.KIND_TEXT, 0, "while the tail hides the word kappa")))
        val hits = dao.searchAnyRaw(dao.searchAnySql(listOf("hides the word kappa")))
        assertEquals(listOf("t-ask-spill"), hits.map { it.taskId })
        // The prefix phrase still matches through the inline arm.
        assertEquals(
            listOf("t-ask-spill"),
            dao.searchAnyRaw(dao.searchAnySql(listOf("mentions alpha"))).map { it.taskId })
        // A phrase in neither shape matches nothing.
        assertTrue(dao.searchAnyRaw(dao.searchAnySql(listOf("omega"))).isEmpty())
    }

    /** TASK-1134: the boundary-window pins' shared fixture: a flagged (or
     *  explicitly unflagged) row plus its text/cue parts, in one call. */
    private suspend fun flaggedRowWithPart(
        taskId: String, timestamp: Long, result: String,
        vararg parts: TranscriptPartEntity, resultInParts: Boolean = true,
    ) {
        dao.insert(LogEntity(
            id = taskId, timestamp = timestamp, taskId = taskId,
            type = "AUDIO", status = "SUCCESS", result = result,
            resultInParts = resultInParts))
        db.transcriptPartDao().insertAll(parts.toList())
    }

    @Test
    fun `the literal search finds a term straddling the prefix-part0 seam`() = runBlocking {
        // TASK-1134: "brownfox" lives in neither side alone; the boundary
        // window (prefix tail + part0 head) holds it whole. Red first:
        // against the per-side LIKEs alone this returns nothing.
        flaggedRowWithPart("t-straddle", 7_000_000L, "the quick brown",
            TranscriptPartEntity("t-straddle", TranscriptPartEntity.KIND_TEXT, 0, "fox jumps over"))
        assertEquals(listOf("t-straddle"), dao.searchAll("brownfox").first().map { it.taskId })
        // The per-side terms still match through their own arms.
        assertEquals(listOf("t-straddle"), dao.searchAll("quick").first().map { it.taskId })
        assertEquals(listOf("t-straddle"), dao.searchAll("jumps").first().map { it.taskId })
        assertTrue(dao.searchAll("slept").first().isEmpty())
    }

    @Test
    fun `the Ask term scan finds a term straddling a seam, prefix or part boundary`() = runBlocking {
        // TASK-1134: the any-arm's positional twins cover both seam kinds.
        flaggedRowWithPart("t-straddle-a", 8_000_000L, "count to seven",
            TranscriptPartEntity("t-straddle-a", TranscriptPartEntity.KIND_TEXT, 0, " eight then part"),
            TranscriptPartEntity("t-straddle-a", TranscriptPartEntity.KIND_TEXT, 1, " nine done"))
        // prefix|part0 seam
        assertEquals(listOf("t-straddle-a"),
            dao.searchAnyRaw(dao.searchAnySql(listOf("seven eight"))).map { it.taskId })
        // part0|part1 seam
        assertEquals(listOf("t-straddle-a"),
            dao.searchAnyRaw(dao.searchAnySql(listOf("part nine"))).map { it.taskId })
        // A LIKE metacharacter straddling the seam pins the binding order:
        // the window only matches when the RAW term feeds the length()
        // reads and the ESCAPED pattern feeds the LIKE (a swapped bind
        // mis-sizes the window on the % and misses).
        flaggedRowWithPart("t-straddle-mc", 8_500_000L, "deal ends at 50",
            TranscriptPartEntity("t-straddle-mc", TranscriptPartEntity.KIND_TEXT, 0, "% off today"),
            TranscriptPartEntity("t-straddle-mc", TranscriptPartEntity.KIND_TEXT, 1, " only"))
        assertEquals(listOf("t-straddle-mc"),
            dao.searchAnyRaw(dao.searchAnySql(listOf("50% off"))).map { it.taskId })
        // A term in no window matches nothing.
        assertTrue(dao.searchAnyRaw(dao.searchAnySql(listOf("omega"))).isEmpty())
        // The empty-terms hole the TASK-1134 review closed: this used to
        // build "WHERE ( OR ...)" and die as a SQLite parse error.
        assertTrue(dao.searchAnyRaw(dao.searchAnySql(emptyList())).isEmpty())
    }

    @Test
    fun `boundary windows obey the reader-law guards`() = runBlocking {
        // TASK-1134: a flag-0 row never consults parts (even though its
        // stored parts would straddle-match), and cue-kind parts never
        // surface through the text windows.
        flaggedRowWithPart("t-inline-straddle", 9_000_000L, "the quick brown",
            TranscriptPartEntity("t-inline-straddle", TranscriptPartEntity.KIND_TEXT, 0, "fox jumps over"),
            resultInParts = false)
        assertTrue("a flag-0 row is inline-only by the reader law",
            dao.searchAll("brownfox").first().isEmpty())

        flaggedRowWithPart("t-cue-straddle", 9_500_000L, "the quick brown",
            TranscriptPartEntity("t-cue-straddle", TranscriptPartEntity.KIND_CUES, 0, "fox jumps over"))
        assertTrue("cue parts never match the text windows",
            dao.searchAll("brownfox").first().isEmpty())
        // The builder's window arms carry the same guards through the
        // shared consts; both rows stay invisible through searchAnySql.
        assertTrue("flag-0 stays inline-only through the builder",
            dao.searchAnyRaw(dao.searchAnySql(listOf("brownfox"))).isEmpty())
        assertTrue("cue parts stay invisible through the builder",
            dao.searchAnyRaw(dao.searchAnySql(listOf("brownfox"))).isEmpty())
    }

    @Test
    fun `the duplicate guard's hash lookup survives a fat row`() = runBlocking {
        dao.insert(fatRow("fat", "task-fat", 1L))
        assertEquals("task-fat",
            dao.findTaskIdByContentHashAndModel("hash-fat", "m"))
        assertNull(dao.findTaskIdByContentHashAndModel("absent", "m"))
    }

    @Test
    fun `the voice-note dedup status read survives a fat row`() = runBlocking {
        dao.insert(fatRow("fat", "task-fat", 1L))
        assertEquals("SUCCESS", dao.findLatestStatusByTaskId("task-fat"))
        dao.insert(fatRow("fat-err", "task-err", 2L, status = "ERROR"))
        assertEquals("ERROR", dao.findLatestStatusByTaskId("task-err"))
        assertNull(dao.findLatestStatusByTaskId("absent"))
    }

    /**
     * TASK-1132: the wall Fable's probe proved (2026-12-05): a marathon row's
     * rawTranscript lands inline and UNBOUNDED (logSuccess writes it whole;
     * only result/segments spill), while the list/search/by-id projections
     * still SELECT it. result at the spill cap (900k) + a 1.2M raw crosses
     * the 2MB CursorWindow and getAll() throws SQLiteBlobTooBigException:
     * at the measured 2.8MB/12h rate the History list dies from ~4.7h of
     * audio. The fix drops the column from every row-listing projection;
     * full-payload consumers read it through the store's sliced point read.
     */
    @Test
    fun `the History list survives a marathon row's cap-sized result plus multi-MB raw`() = runBlocking {
        val capResult = "K".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES)
        dao.insert(fatRow("fat-list", "task-fat-list", 1L, result = capResult))

        val listed = dao.getAll().first().single()

        assertEquals("the capped result still rides the list", capResult, listed.result)
        assertNull("rawTranscript left the list projection (point reads own it)",
            listed.rawTranscript)
        assertNull("firstPassTranscript stays out of the list projection",
            listed.firstPassTranscript)
    }

    @Test
    fun `the literal search survives a hit on a marathon row's multi-MB raw`() = runBlocking {
        val capResult = "K".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES) + " needle tail"
        dao.insert(fatRow("fat-search", "task-fat-search", 1L, result = capResult))

        val hit = dao.searchAll("needle").first().single()

        assertEquals("fat-search", hit.id)
        assertEquals("the hit's result arrives whole", capResult, hit.result)
        assertNull("rawTranscript left the search projection", hit.rawTranscript)
    }

    @Test
    fun `the by-id lean read survives a marathon row's multi-MB raw`() = runBlocking {
        dao.insert(fatRow("fat-id", "task-fat-id", 1L))
        val byId = dao.getById("fat-id")
        assertEquals("task-fat-id", byId?.taskId)
        assertNull("rawTranscript left the by-id projection", byId?.rawTranscript)
    }

    @Test
    fun `the by-taskId read survives a marathon row's multi-MB payloads`() = runBlocking {
        dao.insert(fatRow("fat-task", "task-fat-bytask", 1L))
        val byTask = dao.getByTaskId("task-fat-bytask")
        assertEquals("SUCCESS", byTask?.status)
        assertEquals("the needle in the haystack", byTask?.result)
    }

    @Test
    fun `the cold-start classifier scan survives a row with multi-MB payloads`() = runBlocking {
        // The query shape's contract, not a production row: non-terminal rows
        // never carry the heavy columns today, but a SELECT * names them, and
        // the TASK-1132 rule leans every row-scanning SELECT alike.
        dao.insert(fatRow("fat-nt", "task-fat-nt", 1L, status = "PROCESSING"))
        val ids = dao.getNonTerminal().map { it.taskId }
        assertEquals(listOf("task-fat-nt"), ids)
    }

    @Test
    fun `like wildcards in the user query match literally`() = runBlocking {
        val full = LogEntity(
            id = "id", timestamp = 1_000_000L, taskId = "task", type = "AUDIO",
            status = "SUCCESS", prompt = "p", result = "has % literal",
            errorMessage = "e", durationMs = 16_000L, filePath = "/f",
            audioDurationSeconds = 2.0, sourcePackageName = "pkg", isPartial = false,
            failedChunkCount = 1, modelName = "m", senderName = "Chiara", rawTranscript = "raw",
            summary = "s", summarySkipReason = "skip", failureContext = "fx",
            processingContext = "{}", firstPassTranscript = "first",
            detectedLanguage = "de", languagePin = "it",
        )
        dao.insert(full)
        dao.insert(LogEntity(id = "id2", timestamp = 2_000_000L, taskId = "t2", type = "AUDIO",
            status = "SUCCESS", prompt = "p", result = "plain text row",
            errorMessage = "e", durationMs = 1L, filePath = "/f2", audioDurationSeconds = 1.0,
            sourcePackageName = "pkg", isPartial = false, failedChunkCount = 0, modelName = "m",
            senderName = "Chiara",
            rawTranscript = "raw", summary = "s", summarySkipReason = "skip",
            failureContext = "fx", processingContext = "{}", firstPassTranscript = null,
            detectedLanguage = null, languagePin = null))
        // A bare % is not "match everything": only rows literally containing it.
        // Raw text goes in: the DAO owns the escape now (review round), so the
        // caller-facing searchAll is what must survive a wildcard query.
        val pct = dao.searchAll("%").first()
        assertEquals(listOf("id"), pct.map { it.id })
        // An underscore is a literal, not a single-char wildcard: the fixture
        // result "r" must not match "_".
        val und = dao.searchAll("_").first()
        assertTrue(und.isEmpty())
        // Normal queries still work through the escape path.
        assertEquals(listOf("id2"), dao.searchAll("plain").first().map { it.id })
    }

    @Test
    fun `a phrase living only in a spilled part is found by the literal search`() = runBlocking {
        // TASK-1122 (GH #190): a flag-1 row's `result` column holds only
        // the inline prefix; the EXISTS arm over transcript_parts must
        // cover the spilled tail or the History literal search would go
        // blind on exactly the marathon rows the spill exists for.
        dao.insert(LogEntity(
            id = "spilled", timestamp = 3_000_000L, taskId = "t-spill-search",
            type = "AUDIO", status = "SUCCESS", result = "the inline prefix mentions alpha",
            resultInParts = true))
        db.transcriptPartDao().insertAll(listOf(
            TranscriptPartEntity("t-spill-search", TranscriptPartEntity.KIND_TEXT, 0, "while the tail hides the word kappa"),
            TranscriptPartEntity("t-spill-search", TranscriptPartEntity.KIND_TEXT, 1, "and a last slice")))
        // The tail-only phrase finds the row through the parts arm.
        assertEquals(listOf("spilled"),
            dao.searchAll("hides the word kappa").first().map { it.id })
        // The prefix phrase still matches through the inline arm.
        assertEquals(listOf("spilled"),
            dao.searchAll("mentions alpha").first().map { it.id })
        // A phrase in neither shape matches nothing.
        assertTrue(dao.searchAll("omega").first().isEmpty())
    }

    @Test
    fun `the parts search arm reads only text parts of a flagged row`() = runBlocking {
        // TASK-1122 review: the inline arm searches only `result`, so the
        // spilled arm must not widen the net: cue parts are segment JSON an
        // inline row never exposes, and parts under an unflagged row are
        // stale by the reader law, invisible everywhere including search.
        dao.insert(LogEntity(
            id = "cue-only", timestamp = 4_000_000L, taskId = "t-cues-flag",
            type = "AUDIO", status = "SUCCESS", result = "plain inline prefix",
            resultInParts = true, segmentsInParts = true))
        db.transcriptPartDao().insertAll(listOf(
            TranscriptPartEntity("t-cues-flag", TranscriptPartEntity.KIND_CUES, 0, "the cue tail hides lambda")))
        dao.insert(LogEntity(
            id = "stale", timestamp = 5_000_000L, taskId = "t-unflagged",
            type = "AUDIO", status = "SUCCESS", result = "re-landed inline, flag cleared",
            resultInParts = false))
        db.transcriptPartDao().insertAll(listOf(
            TranscriptPartEntity("t-unflagged", TranscriptPartEntity.KIND_TEXT, 0, "a stale text part hides mu")))
        // Cue parts never surface through the text search.
        assertTrue(dao.searchAll("hides lambda").first().isEmpty())
        // Stale parts under a flag-0 row are invisible to search as to readers.
        assertTrue(dao.searchAll("hides mu").first().isEmpty())
        // The row bodies themselves stay reachable through the inline arm.
        assertEquals(listOf("cue-only"), dao.searchAll("plain inline prefix").first().map { it.id })
        assertEquals(listOf("stale"), dao.searchAll("flag cleared").first().map { it.id })
    }
}
