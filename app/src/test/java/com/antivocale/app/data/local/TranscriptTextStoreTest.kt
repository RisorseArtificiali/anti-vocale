package com.antivocale.app.data.local

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.antivocale.app.transcription.TimedSegment
import com.antivocale.app.transcription.TimedWord
import com.antivocale.app.transcription.TimedWords
import com.antivocale.app.ui.components.TranscriptWordTaps
import com.antivocale.app.util.SubtitleFormatter
import com.antivocale.app.data.BackupHistoryCodec
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * TASK-1122 (GH #190) increment 1's gate: the reader law (torn states
 * degrade, never crash, never double text), the landing (inline below the
 * byte cap, spill above, disk-full fallback), the deleted-stays-deleted
 * column-scoped close, and the backup codec's spill round-trip over the
 * seam. The cap is UTF-8 bytes (the CursorWindow walls bytes, not chars:
 * Cyrillic runs 2 bytes per char, CJK 3), so the boundary and non-Latin
 * fixtures pin the byte regime. The six-scenario matrix's a/b/e arms live
 * in [AppDatabaseMigrationTest] (schema fixtures) and the later
 * increments' device batteries.
 */
@RunWith(AndroidJUnit4::class)
class TranscriptTextStoreTest {

    private lateinit var db: AppDatabase
    private lateinit var logDao: LogDao
    private lateinit var partsDao: TranscriptPartDao
    private lateinit var store: TranscriptTextStore

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        logDao = db.logDao()
        partsDao = db.transcriptPartDao()
        store = TranscriptTextStore(db, logDao, partsDao)
    }

    @After
    fun tearDown() {
        try { db.close() } catch (_: Exception) {}
    }

    private fun insertRow(taskId: String, result: String = "", status: String = "PROCESSING") = runBlocking {
        logDao.insert(LogEntity(
            id = "id-$taskId", timestamp = System.currentTimeMillis(), taskId = taskId,
            type = "AUDIO", status = status, result = result))
    }

    private fun terminal(
        result: String,
        inParts: Boolean = false,
        segments: String? = null,
        segmentsInParts: Boolean = false,
    ) = RunTerminalColumns(
        status = "SUCCESS", result = result, resultInParts = inParts, durationMs = 1L,
        errorMessage = null, isPartial = false, failedChunkCount = 0, rawTranscript = null,
        summary = null, summarySkipReason = null, speakerSkipReason = null,
        segments = segments,
        segmentsInParts = segmentsInParts, processingContext = null,
        firstPassTranscript = null, detectedLanguage = null, languagePin = null)

    // ---- the landing ----

    @Test
    fun `a sub-cap landing writes no parts rows`() = runBlocking {
        insertRow("t-inline")
        store.withLanded("t-inline", "short transcript", null) { resultColumn, inParts, _, _ ->
            logDao.updateRunTerminal("t-inline", terminal(resultColumn, inParts)) > 0
        }
        assertEquals(0, partsDao.countByTaskId("t-inline"))
        val meta = logDao.getResultMetaByTaskId("t-inline")!!
        assertFalse(meta.resultInParts)
        assertEquals("short transcript", meta.result)
        assertEquals("short transcript", store.fullTextOf("t-inline"))
    }

    @Test
    fun `a spill landing keeps the prefix inline and the remainder in parts`() = runBlocking {
        insertRow("t-spill")
        val text = "P".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES + 25_000)
        store.withLanded("t-spill", text, null) { resultColumn, inParts, _, _ ->
            logDao.updateRunTerminal("t-spill", terminal(resultColumn, inParts)) > 0
        }
        val meta = logDao.getResultMetaByTaskId("t-spill")!!
        assertTrue("the flag lands last, inside the same transaction", meta.resultInParts)
        assertEquals(TranscriptTextStore.SPILL_MAX_INLINE_BYTES,
            utf8Bytes(meta.result))
        assertEquals("25k of remainder = one part", 1, partsDao.countByTaskId("t-spill"))
        assertEquals(text, store.fullTextOf("t-spill"))
    }

    @Test
    fun `a re-landing over a spilled row replaces its parts`() = runBlocking {
        insertRow("t-reland")
        val first = "A".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES + 150_000)
        store.withLanded("t-reland", first, null) { c, f, _, _ -> logDao.updateRunTerminal("t-reland", terminal(c, f)) > 0 }
        val second = "B".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES + 50_000)
        store.withLanded("t-reland", second, null) { c, f, _, _ -> logDao.updateRunTerminal("t-reland", terminal(c, f)) > 0 }
        assertEquals("the two old parts are replaced by the one the new text needs",
            1, partsDao.countByTaskId("t-reland"))
        assertEquals(second, store.fullTextOf("t-reland"))
    }

    @Test
    fun `a re-landing that stops spilling clears the parts it no longer needs`() = runBlocking {
        insertRow("t-shrink")
        val bigText = "A".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES + 10_000)
        val bigCues = "C".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES + 10_000)
        store.withLanded("t-shrink", bigText, bigCues) { c, cf, s, sf ->
            logDao.updateRunTerminal("t-shrink", terminal(c, cf, s, sf)) > 0
        }
        assertEquals("both payloads spilled", 2, partsDao.countByTaskId("t-shrink"))
        // The re-run lands short: nothing spills, so nothing may stay behind.
        store.withLanded("t-shrink", "short redo", "[1]") { c, cf, s, sf ->
            logDao.updateRunTerminal("t-shrink", terminal(c, cf, s, sf)) > 0
        }
        assertEquals("a flagged row's parts are exactly what the last landing wrote",
            0, partsDao.countByTaskId("t-shrink"))
        val meta = logDao.getResultMetaByTaskId("t-shrink")!!
        assertFalse(meta.resultInParts)
        assertEquals("short redo", store.fullTextOf("t-shrink"))
    }

    @Test
    fun `a spill landing on a deleted taskId writes zero parts rows`() = runBlocking {
        // The enqueued close racing a user delete: no row exists when the
        // landing runs. The just-written parts must not outlive the
        // transaction (review finding: no row, no parts).
        val text = "G".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES + 5_000)
        store.withLanded("t-deleted", text, null) { c, f, _, _ ->
            logDao.updateRunTerminal("t-deleted", terminal(c, f)) > 0
        }
        assertEquals("the spill transaction leaves no parts for a row that does not exist",
            0, partsDao.countByTaskId("t-deleted"))
        assertEquals("deleted stays deleted", null, logDao.getResultMetaByTaskId("t-deleted"))
    }

    // ---- the byte cap: the CursorWindow bounds bytes, not chars ----

    @Test
    fun `a payload of exactly cap ASCII bytes stays inline`() = runBlocking {
        // The boundary is strictly greater: exactly the cap does not spill.
        insertRow("t-cap-exact")
        val text = "E".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES)
        store.withLanded("t-cap-exact", text, null) { c, f, _, _ ->
            logDao.updateRunTerminal("t-cap-exact", terminal(c, f)) > 0
        }
        assertEquals(0, partsDao.countByTaskId("t-cap-exact"))
        val meta = logDao.getResultMetaByTaskId("t-cap-exact")!!
        assertFalse(meta.resultInParts)
        assertEquals(text, store.fullTextOf("t-cap-exact"))
    }

    @Test
    fun `one ASCII byte over the cap spills`() = runBlocking {
        insertRow("t-cap-over")
        val text = "E".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES + 1)
        store.withLanded("t-cap-over", text, null) { c, f, _, _ ->
            logDao.updateRunTerminal("t-cap-over", terminal(c, f)) > 0
        }
        val meta = logDao.getResultMetaByTaskId("t-cap-over")!!
        assertTrue("one byte over the cap is already the spill shape", meta.resultInParts)
        assertEquals(TranscriptTextStore.SPILL_MAX_INLINE_BYTES,
            utf8Bytes(meta.result))
        assertEquals(text, store.fullTextOf("t-cap-over"))
    }

    @Test
    fun `a Cyrillic payload under the old char wall but over the byte cap spills`() = runBlocking {
        // 500k Cyrillic chars are 1M UTF-8 bytes: under the old 1M-char
        // threshold, over the byte cap. The char regime left exactly these
        // marathon rows walled.
        insertRow("t-cyr")
        val text = "ж".repeat(500_000)
        assertEquals("the fixture is the 2-bytes-per-char shape", 1_000_000,
            utf8Bytes(text))
        store.withLanded("t-cyr", text, null) { c, f, _, _ ->
            logDao.updateRunTerminal("t-cyr", terminal(c, f)) > 0
        }
        val meta = logDao.getResultMetaByTaskId("t-cyr")!!
        assertTrue("the byte cap decides, not the char count", meta.resultInParts)
        assertTrue("the prefix is capped in bytes",
            utf8Bytes(meta.result) <= TranscriptTextStore.SPILL_MAX_INLINE_BYTES)
        assertEquals("byte-identical round trip", text, store.fullTextOf("t-cyr"))
    }

    @Test
    fun `a CJK payload spills with a byte-capped prefix`() = runBlocking {
        // 3 bytes per char: 300,001 chars are 900,003 bytes.
        insertRow("t-cjk")
        val text = "漢".repeat(300_001)
        store.withLanded("t-cjk", text, null) { c, f, _, _ ->
            logDao.updateRunTerminal("t-cjk", terminal(c, f)) > 0
        }
        val meta = logDao.getResultMetaByTaskId("t-cjk")!!
        assertTrue(meta.resultInParts)
        assertEquals(TranscriptTextStore.SPILL_MAX_INLINE_BYTES,
            utf8Bytes(meta.result))
        assertEquals(text, store.fullTextOf("t-cjk"))
    }

    @Test
    fun `a surrogate pair straddling the byte cut survives whole`() = runBlocking {
        // 899,998 ASCII bytes then a 4-byte emoji: the cap cut lands inside
        // the emoji's sequence, so the cut backs out of it whole. The
        // prefix never ends on an unpaired surrogate (a pair is one 4-byte
        // sequence) and the assembly is byte-identical.
        insertRow("t-sur")
        val text = "a".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES - 2) + "😀"
        store.withLanded("t-sur", text, null) { c, f, _, _ ->
            logDao.updateRunTerminal("t-sur", terminal(c, f)) > 0
        }
        val meta = logDao.getResultMetaByTaskId("t-sur")!!
        assertTrue(meta.resultInParts)
        assertFalse("the cut backed out of the emoji: no unpaired high surrogate",
            Character.isHighSurrogate(meta.result.last()))
        assertTrue(utf8Bytes(meta.result) <= TranscriptTextStore.SPILL_MAX_INLINE_BYTES)
        assertEquals("the emoji rides the parts, whole", text, store.fullTextOf("t-sur"))
    }

    @Test
    fun `a non-maximal prefix with valid parts degrades to the prefix`() = runBlocking {
        // The writer only ever stores the maximal capped prefix; a shorter
        // one whose head code point would still fit under the cap is a torn
        // state (the byte-side restatement of the old exact-length check).
        val prefix = "P".repeat(100)
        tornRow("t-torn-5", prefix, flag = true, parts = listOf(
            TranscriptPartEntity("t-torn-5", TranscriptPartEntity.KIND_TEXT, 0,
                "x".repeat(TranscriptTextStore.PART_CHARS))))
        assertEquals(prefix, store.fullTextOf("t-torn-5"))
    }

    // ---- the surrogate pair at the part boundary (review F3) ----

    @Test
    fun `splitParts never ends a non-last part on a high surrogate`() {
        // A pair straddling the PART_CHARS char boundary: the chunked
        // writer left the high half closing part 0, and each half mangled
        // through UTF-8 storage on its way back out.
        val remainder = "b".repeat(TranscriptTextStore.PART_CHARS - 1) + "😀" + "c".repeat(10)
        val parts = TranscriptTextStore.splitParts(
            "t-split", TranscriptPartEntity.KIND_TEXT, remainder)
        assertEquals("two parts", 2, parts.size)
        assertEquals(TranscriptTextStore.PART_CHARS - 1, parts[0].text.length)
        assertEquals("the pair moved whole into the next part", "😀" + "c".repeat(10), parts[1].text)
        parts.dropLast(1).forEachIndexed { i, part ->
            assertFalse("non-last part $i ends on a high surrogate",
                part.text.isNotEmpty() && Character.isHighSurrogate(part.text.last()))
        }
        assertEquals("slicing is lossless", remainder, parts.joinToString("") { it.text })
    }

    @Test
    fun `an emoji straddling the part boundary lands and reassembles byte-identical`() = runBlocking {
        insertRow("t-partboundary")
        val text = "a".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES) +
            "b".repeat(TranscriptTextStore.PART_CHARS - 1) + "😀" + "c".repeat(10)
        store.withLanded("t-partboundary", text, null) { c, f, _, _ ->
            logDao.updateRunTerminal("t-partboundary", terminal(c, f)) > 0
        }
        val parts = partsDao.byTaskId("t-partboundary", TranscriptPartEntity.KIND_TEXT)
            .sortedBy { it.partIndex }
        parts.dropLast(1).forEach { part ->
            assertFalse("no stored non-last part ends on a high surrogate",
                Character.isHighSurrogate(part.text.last()))
        }
        assertEquals("byte-identical round trip through the spill", text, store.fullTextOf("t-partboundary"))
    }

    @Test
    fun `the reader accepts a pair-moved short non-last part`() = runBlocking {
        // The PART_CHARS - 1 shape is the writer's legal pair-move, not a
        // torn state: it assembles, it does not degrade.
        val prefix = "P".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES)
        val pairMoved = "x".repeat(TranscriptTextStore.PART_CHARS - 1)
        tornRow("t-pairshort", prefix, flag = true, parts = listOf(
            TranscriptPartEntity("t-pairshort", TranscriptPartEntity.KIND_TEXT, 0, pairMoved),
            TranscriptPartEntity("t-pairshort", TranscriptPartEntity.KIND_TEXT, 1, "y".repeat(10))))
        assertEquals("no degradation: the pair-moved shape assembles whole",
            prefix + pairMoved + "y".repeat(10), store.fullTextOf("t-pairshort"))
    }

    @Test
    fun `a genuinely short non-last part still degrades`() = runBlocking {
        val prefix = "P".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES)
        tornRow("t-torn-6", prefix, flag = true, parts = listOf(
            TranscriptPartEntity("t-torn-6", TranscriptPartEntity.KIND_TEXT, 0,
                "x".repeat(TranscriptTextStore.PART_CHARS - 5)),
            TranscriptPartEntity("t-torn-6", TranscriptPartEntity.KIND_TEXT, 1, "y".repeat(10))))
        assertEquals(prefix, store.fullTextOf("t-torn-6"))
    }

    // ---- the verbatim prefix (review F4: no encoding round trip) ----

    @Test
    fun `a lone high surrogate in the prefix region survives the spill verbatim`() = runBlocking {
        // Malformed-model-output shape: the payload carries an unpaired
        // surrogate early in the prefix region. The old byte rebuild
        // silently replaced it; the substring prefix preserves it.
        insertRow("t-lonesur")
        val sb = StringBuilder("a".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES + 10))
        sb.setCharAt(5, '\uD83D')
        val text = sb.toString()
        val plan = TranscriptTextStore.spillPlan(text)!!
        assertEquals("the cut is unchanged by the lone surrogate",
            TranscriptTextStore.SPILL_MAX_INLINE_BYTES, plan.prefix.length)
        assertEquals("the lone surrogate is preserved, not substituted",
            '\uD83D', plan.prefix[5])
        assertFalse("no '?' substitution in the prefix", plan.prefix.contains('?'))
        assertEquals(text, plan.prefix + text.substring(plan.cut))
        // The seam's verbatim guarantee ends at the split: through the real
        // SQLite binding an unpaired surrogate substitutes to '?' anyway,
        // a storage-layer conversion that predates the spill and mangles
        // inline text the same way, so the landed row is not pinned here.
    }

    // ---- scenario (d): disk-full at the parts insert ----

    /** The failing wrapper the scenario prescribes: everything delegates,
     *  the parts insert throws (the SQLITE_FULL injection point). */
    private class FailingPartsDao(private val real: TranscriptPartDao) : TranscriptPartDao by real {
        var insertCalls = 0
        override suspend fun insertAll(parts: List<TranscriptPartEntity>) {
            insertCalls++
            throw android.database.sqlite.SQLiteFullException("simulated SQLITE_FULL")
        }
    }

    @Test
    fun `a failing parts insert falls back to the full text inline, flag 0, no orphans`() = runBlocking {
        insertRow("t-full")
        val failing = FailingPartsDao(partsDao)
        val storeWithFailure = TranscriptTextStore(db, logDao, failing)
        val text = "F".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES + 10_000)
        storeWithFailure.withLanded("t-full", text, null) { resultColumn, inParts, _, _ ->
            logDao.updateRunTerminal("t-full", terminal(resultColumn, inParts)) > 0
        }
        assertTrue("the failure was injected at the parts insert", failing.insertCalls > 0)
        val meta = logDao.getResultMetaByTaskId("t-full")!!
        assertFalse("the fallback is the legacy inline shape", meta.resultInParts)
        assertEquals("the FULL text lands inline: the honest pre-parts outcome, never a truncated row",
            text, meta.result)
        assertEquals("the rolled-back transaction leaves no orphan parts", 0, partsDao.countByTaskId("t-full"))
        assertEquals(text, store.fullTextOf("t-full"))
    }

    @Test
    fun `a failing spill over a previously spilled row clears its committed parts too`() = runBlocking {
        // The rollback restores the FIRST landing's parts; the inline
        // fallback must clear them or the row sits at flag 0 with a stale
        // tail (invisible by the reader law, but a standing disk leak and
        // a search-guard away from surfacing).
        insertRow("t-refull")
        val first = "A".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES + 10_000)
        store.withLanded("t-refull", first, null) { c, f, _, _ ->
            logDao.updateRunTerminal("t-refull", terminal(c, f)) > 0
        }
        assertEquals(1, partsDao.countByTaskId("t-refull"))
        val failing = FailingPartsDao(partsDao)
        val storeWithFailure = TranscriptTextStore(db, logDao, failing)
        val second = "B".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES + 5_000)
        storeWithFailure.withLanded("t-refull", second, null) { resultColumn, inParts, _, _ ->
            logDao.updateRunTerminal("t-refull", terminal(resultColumn, inParts)) > 0
        }
        val meta = logDao.getResultMetaByTaskId("t-refull")!!
        assertFalse(meta.resultInParts)
        assertEquals("the restored parts from the first landing are cleared by the fallback",
            0, partsDao.countByTaskId("t-refull"))
        assertEquals(second, store.fullTextOf("t-refull"))
    }

    @Test
    fun `a re-import that stops spilling clears the row's old parts`() = runBlocking {
        // ONE invariant with withLanded: importRows must clear both kinds
        // too, or re-importing a taskId whose payload shrank below the
        // cap leaves flag-0 stale parts behind the REPLACE insert.
        val spilled = LogEntity(
            id = "i-reimp", timestamp = 1L, taskId = "t-reimp", type = "AUDIO", status = "SUCCESS",
            result = "R".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES + 10_000))
        store.importRows(listOf(spilled))
        assertEquals(1, partsDao.countByTaskId("t-reimp"))
        store.importRows(listOf(spilled.copy(result = "small now")))
        assertEquals("the shrunk re-import leaves no stale parts", 0, partsDao.countByTaskId("t-reimp"))
        val meta = logDao.getResultMetaByTaskId("t-reimp")!!
        assertFalse(meta.resultInParts)
        assertEquals("small now", store.fullTextOf("t-reimp"))
    }

    // ---- scenario (c): torn states, the reader law ----

    private fun tornRow(taskId: String, prefix: String, flag: Boolean, parts: List<TranscriptPartEntity>) = runBlocking {
        insertRow(taskId)
        logDao.updateRunTerminal(taskId, terminal(prefix, flag))
        if (parts.isNotEmpty()) partsDao.insertAll(parts)
    }

    @Test
    fun `parts without the flag are invisible`() = runBlocking {
        tornRow("t-torn-1", "inline whole text", flag = false, parts = listOf(
            TranscriptPartEntity("t-torn-1", TranscriptPartEntity.KIND_TEXT, 0, "ghost slice")))
        assertEquals("inline whole text", store.fullTextOf("t-torn-1"))
        assertEquals("and lazily deleted", 0, partsDao.countByTaskId("t-torn-1"))
    }

    @Test
    fun `the flag without parts degrades to the prefix, surfaced`() = runBlocking {
        val prefix = "P".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES)
        tornRow("t-torn-2", prefix, flag = true, parts = emptyList())
        assertEquals("no crash, no doubled text: exactly the prefix",
            prefix, store.fullTextOf("t-torn-2"))
    }

    @Test
    fun `a short middle part degrades to the prefix`() = runBlocking {
        val prefix = "P".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES)
        tornRow("t-torn-3", prefix, flag = true, parts = listOf(
            TranscriptPartEntity("t-torn-3", TranscriptPartEntity.KIND_TEXT, 0, "x".repeat(TranscriptTextStore.PART_CHARS)),
            TranscriptPartEntity("t-torn-3", TranscriptPartEntity.KIND_TEXT, 1, "torn short"),
            TranscriptPartEntity("t-torn-3", TranscriptPartEntity.KIND_TEXT, 2, "y".repeat(10))))
        assertEquals(prefix, store.fullTextOf("t-torn-3"))
    }

    @Test
    fun `an index gap degrades to the prefix`() = runBlocking {
        val prefix = "P".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES)
        tornRow("t-torn-4", prefix, flag = true, parts = listOf(
            TranscriptPartEntity("t-torn-4", TranscriptPartEntity.KIND_TEXT, 0, "x".repeat(TranscriptTextStore.PART_CHARS)),
            TranscriptPartEntity("t-torn-4", TranscriptPartEntity.KIND_TEXT, 2, "the writer never skips an index")))
        assertEquals(prefix, store.fullTextOf("t-torn-4"))
    }

    @Test
    fun `the observed flow reassembles a spilled row`() = runBlocking {
        insertRow("t-flow")
        val text = "W".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES + 5_000)
        store.withLanded("t-flow", text, null) { c, f, _, _ -> logDao.updateRunTerminal("t-flow", terminal(c, f)) > 0 }
        assertEquals(text, store.fullTextFlow("id-t-flow").first())
    }

    // ---- the column-scoped close ----

    @Test
    fun `updateRunTerminal on an absent row affects nothing (deleted stays deleted)`() = runBlocking {
        assertEquals(0, logDao.updateRunTerminal("t-gone", terminal("late landing")))
        assertEquals(null, logDao.getResultMetaByTaskId("t-gone"))
    }

    @Test
    fun `updateRunTerminal touches exactly one row when two share a taskId`() = runBlocking {
        // Review finding: a bare taskId WHERE clause would clobber every
        // same-taskId row; the id subquery pins the landing to one
        // (getByTaskId's first-match semantics).
        insertRow("t-dup")
        logDao.insert(LogEntity(
            id = "id-t-dup-second", timestamp = System.currentTimeMillis() + 1, taskId = "t-dup",
            type = "AUDIO", status = "PROCESSING", result = "interim"))
        assertEquals(1, logDao.updateRunTerminal("t-dup", terminal("final text")))
        val touched = logDao.getAll().first().filter { it.status == "SUCCESS" }
        assertEquals("the landing rewrites exactly one of the two rows",
            1, touched.size)
        assertEquals("final text", touched.single().result)
    }

    @Test
    fun `updateRunTerminal leaves the interim columns it does not own untouched`() = runBlocking {
        insertRow("t-cols")
        logDao.setModelName("t-cols", "Parakeet TDT")
        logDao.updateAudioDuration("t-cols", 123.0)
        logDao.updateRunTerminal("t-cols", terminal("done", inParts = false))
        val row = logDao.getByTaskId("t-cols")!!
        assertEquals("Parakeet TDT", row.modelName)
        assertEquals(123.0, row.audioDurationSeconds, 0.0)
        assertEquals("SUCCESS", row.status)
    }

    @Test
    fun `logError's close keeps the stored durationMs when the caller passes zero`() = runBlocking {
        insertRow("t-err")
        logDao.updateFailureDecodedMs("t-err", 777L)
        logDao.closeAsError("t-err", "boom", logDao.durationMsByTaskId("t-err") ?: 0L)
        val row = logDao.getByTaskId("t-err")!!
        assertEquals("ERROR", row.status)
        assertEquals(777L, row.durationMs)
    }

    @Test
    fun `deleting a spilled row cascades to its parts`() = runBlocking {
        insertRow("t-del")
        store.withLanded("t-del", "K".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES + 5_000), null) { c, f, _, _ ->
            logDao.updateRunTerminal("t-del", terminal(c, f)) > 0
        }
        assertEquals(1, partsDao.countByTaskId("t-del"))
        assertEquals(1, logDao.deleteByIdWithParts("id-t-del"))
        assertEquals("the row's parts do not outlive it", 0, partsDao.countByTaskId("t-del"))
        assertEquals(null, logDao.getResultMetaByTaskId("t-del"))
    }

    // ---- TASK-1132: the sliced point reads of the inline heavy payloads ----

    @Test
    fun `a multi-MB raw column reads whole through the sliced point read`() = runBlocking {
        // The probe's throwing size (a lone 2.2M-char column dies on a
        // whole-column read); the SUBSTR walk must defeat the window.
        insertRow("t-raw")
        val raw = "W".repeat(2_200_000)
        logDao.updateRunTerminal("t-raw", terminal("done").copy(rawTranscript = raw))
        assertEquals(raw, store.fullRawTranscriptOf("id-t-raw"))
        assertEquals("a null column passes null through",
            null, store.fullRawTranscriptOf("id-absent"))
    }

    @Test
    fun `a multi-MB first pass reads whole and its flow observes it`() = runBlocking {
        insertRow("t-fp")
        val firstPass = "F".repeat(2_200_000)
        logDao.updateRunTerminal("t-fp", terminal("done").copy(firstPassTranscript = firstPass))
        assertEquals(firstPass, store.fullFirstPassOf("id-t-fp"))
        assertEquals(firstPass, store.fullFirstPassFlow("id-t-fp").first())
        // A row without the payload: null, never an empty string.
        insertRow("t-fp-null")
        assertEquals(null, store.fullFirstPassOf("id-t-fp-null"))
        assertEquals(null, store.fullFirstPassFlow("id-t-fp-null").first())
    }

    @Test
    fun `the export carries whole multi-MB raw and first pass through the sliced reads`() = runBlocking {
        insertRow("t-exp-fat")
        val raw = "W".repeat(2_200_000)
        val firstPass = "F".repeat(2_100_000)
        logDao.updateRunTerminal("t-exp-fat", terminal("delivered text")
            .copy(rawTranscript = raw, firstPassTranscript = firstPass))
        val exported = store.pageExportRows(Long.MAX_VALUE, 10).single()
        assertEquals("the raw payload is lossless (the backup contract)",
            raw, exported.rawTranscript)
        assertEquals(firstPass, exported.firstPassTranscript)
    }

    /** The torn-slice wrapper: delegates every read, but DELETES the row
     *  right before the walk's second slice, so the mid-walk SUBSTR finds
     *  a vanished row (null) where the first slice read real text. */
    private class VanishingRowLogDao(private val real: LogDao) : LogDao by real {
        var sliceCalls = 0
        override suspend fun rawTranscriptSlice(id: String, start: Int, chars: Int): String? {
            if (++sliceCalls == 2) real.deleteByIdWithParts(id)
            return real.rawTranscriptSlice(id, start, chars)
        }
    }

    @Test
    fun `a row vanishing mid-walk truncates the sliced read to the prefix read`() = runBlocking {
        insertRow("t-torn")
        val raw = "W".repeat(TranscriptTextStore.SLICE_CHARS + 50_000)
        logDao.updateRunTerminal("t-torn", terminal("done").copy(rawTranscript = raw))
        val vanishingStore = TranscriptTextStore(db, VanishingRowLogDao(logDao), partsDao)
        val read = vanishingStore.fullRawTranscriptOf("id-t-torn")
        // Not null, not an exception: the honest residue is the FIRST
        // slice (the second read found the row gone and logged the tear).
        assertEquals(
            "the truncated prefix, exactly the first slice",
            raw.take(TranscriptTextStore.SLICE_CHARS),
            read)
        assertEquals(TranscriptTextStore.SLICE_CHARS, read?.length)
    }

    // ---- the codec: export through the seam, import with the spill ----

    @Test
    fun `the archive carries the assembled full text and never the storage flag`() = runBlocking {
        insertRow("t-codec")
        val text = "C".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES + 5_000)
        store.withLanded("t-codec", text, null) { c, f, _, _ -> logDao.updateRunTerminal("t-codec", terminal(c, f)) > 0 }
        val lean = logDao.pageExportLean(Long.MAX_VALUE, 10).single()
        val json = BackupHistoryCodec.rowToJson(lean, store.fullTextOf("t-codec"), store.fullCuesOf("t-codec"))
        assertEquals("the assembled text, byte-for-byte", text, json.getString("result"))
        assertFalse("the storage-shape flag is not archive data", json.has("resultInParts"))
    }

    @Test
    fun `a 40-part row round-trips byte-for-byte through archive import`() = runBlocking {
        // Cap-sized prefix + 40 full parts + a short tail: 41 parts
        // stored, the TASK-913 rule generalized to the spill shape.
        val text = "R".repeat(
            TranscriptTextStore.SPILL_MAX_INLINE_BYTES +
                40 * TranscriptTextStore.PART_CHARS + 1_234)
        val exported = BackupHistoryCodec.rowToJson(
            LogEntity(id = "x", timestamp = 1L, taskId = "t-import", type = "AUDIO",
                status = "SUCCESS", result = text),
            text, null)
        val decoded = BackupHistoryCodec.rowFromJson(exported)
        store.importRows(listOf(decoded))
        val meta = logDao.getResultMetaByTaskId("t-import")!!
        assertTrue(meta.resultInParts)
        assertEquals(41, partsDao.countByTaskId("t-import"))
        assertEquals("import equals fullTextOf byte-for-byte",
            text, store.fullTextOf("t-import"))
        // Idempotent on re-import (REPLACE semantics): same text, no drift.
        store.importRows(listOf(decoded))
        assertEquals(41, partsDao.countByTaskId("t-import"))
        assertEquals(text, store.fullTextOf("t-import"))
    }

    @Test
    fun `a duplicate-taskId archive line is dropped at import, not torn`() = runBlocking {
        // TASK-1131: taskId is the parts namespace key ((taskId, kind,
        // partIndex)), so two archive lines sharing one taskId would tear
        // each other: the second line's deleteAllByTaskId wipes the
        // first's parts while the first row keeps its flag-1 shape. The
        // bijection guard keeps the FIRST line per taskId and drops the
        // rest of the batch wholesale (no row insert, no parts churn).
        val textA = "A".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES + 5_000)
        val textB = "B".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES + 7_000)
        val lineA = LogEntity(id = "dup-a", timestamp = 1L, taskId = "t-dup",
            type = "AUDIO", status = "SUCCESS", result = textA)
        val lineB = LogEntity(id = "dup-b", timestamp = 2L, taskId = "t-dup",
            type = "AUDIO", status = "SUCCESS", result = textB)
        store.importRows(listOf(lineA, lineB))
        assertEquals("only the first line's row exists",
            "dup-a", logDao.getById("dup-a")?.id)
        assertEquals("the duplicate line inserted nothing",
            null, logDao.getById("dup-b"))
        assertEquals("the parts namespace holds line A's spill only",
            1, partsDao.countByTaskId("t-dup", TranscriptPartEntity.KIND_TEXT))
        assertEquals(textA, store.fullTextOf("t-dup"))
    }

    @Test
    fun `blank-taskId archive lines mint their own namespaces and never drop`() = runBlocking {
        // rowFromJson defaults a missing taskId key to "", so legacy or
        // foreign archive lines lacking the key all share the empty-string
        // namespace: keying the dedup on the raw id would drop all but the
        // first blank line per batch. The store mints each blank row a
        // unique namespace BEFORE the seen-set check and lets the minted
        // id flow into the inserted row, so both import whole (no torn
        // parts) while a real duplicate still drops.
        val textB1 = "C".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES + 3_000)
        val textB2 = "D".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES + 4_000)
        val blank1 = LogEntity(id = "blank-a", timestamp = 1L, taskId = "",
            type = "AUDIO", status = "SUCCESS", result = textB1)
        val blank2 = LogEntity(id = "blank-b", timestamp = 2L, taskId = "",
            type = "AUDIO", status = "SUCCESS", result = textB2)
        val realDup = LogEntity(id = "dup-a", timestamp = 3L, taskId = "t-blank-dup",
            type = "AUDIO", status = "SUCCESS", result = "x")
        val realDupTwin = realDup.copy(id = "dup-b", timestamp = 4L)
        store.importRows(listOf(blank1, realDup, blank2, realDupTwin))
        val mintedA = logDao.getById("blank-a")!!.taskId
        val mintedB = logDao.getById("blank-b")!!.taskId
        assertTrue(mintedA.startsWith("import-"))
        assertTrue(mintedB.startsWith("import-"))
        assertTrue("distinct minted namespaces", mintedA != mintedB)
        assertEquals("each blank row keeps its own spill under the minted id",
            1, partsDao.countByTaskId(mintedA, TranscriptPartEntity.KIND_TEXT))
        assertEquals(1, partsDao.countByTaskId(mintedB, TranscriptPartEntity.KIND_TEXT))
        assertTrue(logDao.getById("blank-a")!!.resultInParts)
        assertTrue(logDao.getById("blank-b")!!.resultInParts)
        assertEquals("the real duplicate still drops", "dup-a", logDao.getById("dup-a")?.id)
        assertEquals(null, logDao.getById("dup-b"))
        assertEquals(textB1, store.fullTextOf(mintedA))
        assertEquals(textB2, store.fullTextOf(mintedB))
    }

    @Test
    fun `re-importing the same blank-row archive is idempotent, no orphaned spill`() = runBlocking {
        // The mint is DETERMINISTIC from row content, so the second
        // import lands in the SAME namespace: the row REPLACEs itself and
        // deleteAllByTaskId clears the first pass's parts (the UUID mint
        // minted a fresh namespace per pass and leaked the old spill).
        val text = "E".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES + 6_000)
        val blank = LogEntity(id = "blank-again", timestamp = 5L, taskId = "",
            type = "AUDIO", status = "SUCCESS", result = text)
        store.importRows(listOf(blank))
        val mintedFirst = logDao.getById("blank-again")!!.taskId
        val partsFirst = partsDao.countByTaskId(mintedFirst, TranscriptPartEntity.KIND_TEXT)
        assertTrue(partsFirst > 0)

        store.importRows(listOf(blank))
        val mintedSecond = logDao.getById("blank-again")!!.taskId
        assertEquals("the same archive mints the same namespace",
            mintedFirst, mintedSecond)
        assertEquals("the spill count is unchanged, no orphaned copy",
            partsFirst, partsDao.countByTaskId(mintedSecond, TranscriptPartEntity.KIND_TEXT))
        assertEquals("the row still reads whole", text, store.fullTextOf(mintedSecond))
    }

    // ---- scenario (f): a torn backup's import lands and obeys the law ----

    @Test
    fun `an archive built from a torn state imports to a row that obeys the reader law`() = runBlocking {
        // Torn on the SOURCE device: flag set, and a short NON-LAST part
        // (a single short part alone is the writer's legal last-part
        // shape; the torn signature is a short part with more after it).
        // The export's fullTextOf degrades to the prefix, and that honest
        // text is what the archive carries; the import lands it as a
        // plain inline row.
        val prefix = "D".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES)
        tornRow("t-f", prefix, flag = true, parts = listOf(
            TranscriptPartEntity("t-f", TranscriptPartEntity.KIND_TEXT, 0, "torn slice"),
            TranscriptPartEntity("t-f", TranscriptPartEntity.KIND_TEXT, 1, "x".repeat(TranscriptTextStore.PART_CHARS))))
        val json = BackupHistoryCodec.rowToJson(
            logDao.getResultMetaByTaskId("t-f").let {
                LogEntity(id = "id-t-f", timestamp = 1L, taskId = "t-f", type = "AUDIO",
                    status = "SUCCESS", result = it!!.result)
            },
            store.fullTextOf("t-f"), null)
        assertEquals("the torn export carries the degraded prefix", prefix, json.getString("result"))
        store.importRows(listOf(BackupHistoryCodec.rowFromJson(json)))
        val landed = logDao.getResultMetaByTaskId("t-f")!!
        assertFalse(landed.resultInParts)
        assertEquals("the row still lands and reads whole", prefix, store.fullTextOf("t-f"))
    }

    // ---- increment 2: the cues spill ----

    /**
     * The increment gate's diarized-marathon fixture: the cues JSON
     * crosses the byte cap and carries 300k+ of cue payload beyond it
     * (the measured 3.9KB/min basis includes the segment timings, so
     * the cues grow at the same rate as the text). Both
     * payloads spill, and the word-tap chain (annotatedWithTaps over the
     * seam's full cues and full text, TranscriptWordTaps positional
     * pairing) round-trips onto a word living in the CUE TAIL, the one a
     * prefix-only cue source would lose.
     */
    @Test
    fun `a diarized marathon cues payload spills and the word-tap chain round-trips`() = runBlocking {
        insertRow("t-mono")
        val cues = (0 until 12_000).map { i ->
            TimedSegment(
                startMs = i * 1_000L, endMs = i * 1_000L + 1_000,
                text = (0 until 10).joinToString(" ") { w -> "parola${i}parola$w" },
                words = (0 until 10).map { w ->
                    TimedWord(i * 1_000L + w * 100L, i * 1_000L + w * 100L + 90L)
                })
        }
        val cuesJson = TimedSegmentsConverter.toJson(cues)!!
        assertTrue("the fixture is the marathon shape: the cues JSON crosses the byte cap and carries 300k of cue payload beyond it",
            utf8Bytes(cuesJson) >= TranscriptTextStore.SPILL_MAX_INLINE_BYTES + 300_000)
        val text = cues.joinToString(" ") { it.text }
        assertTrue("the fixture's text crosses the byte cap too (both payloads spill)",
            utf8Bytes(text) > TranscriptTextStore.SPILL_MAX_INLINE_BYTES)
        store.withLanded("t-mono", text, cuesJson) { c, f, cu, cf ->
            logDao.updateRunTerminal("t-mono", terminal(c, f, cu, cf)) > 0
        }
        val meta = logDao.getResultMetaByTaskId("t-mono")!!
        val cuesMeta = logDao.getSegmentsMetaByTaskId("t-mono")!!
        assertTrue("both flags land", meta.resultInParts && cuesMeta.segmentsInParts)
        assertEquals("both columns carry only the byte-capped prefix", TranscriptTextStore.SPILL_MAX_INLINE_BYTES,
            utf8Bytes(meta.result))
        assertEquals(TranscriptTextStore.SPILL_MAX_INLINE_BYTES,
            utf8Bytes(cuesMeta.segments!!))
        assertEquals("the assembled cues come back byte-for-byte, never doubled", cuesJson, store.fullCuesOf("t-mono"))
        // The word-tap chain, on the seam's cue source: a token from the
        // LAST cue (the cue tail a prefix-only source loses) resolves to
        // that cue's own start.
        val fullCues = TimedSegmentsConverter.fromJson(store.fullCuesOf("t-mono"))
        val fullText = store.fullTextOf("t-mono")
        val annotated = SubtitleFormatter.annotatedWithTaps(fullText, fullCues)
        val (rendered, startsMs) = if (annotated != null) annotated.text to annotated.startsMs
        else {
            val aligned = SubtitleFormatter.alignPolishedText(fullText, fullCues)
                ?: throw AssertionError("the tail cues do not align to the full text")
            fullText to aligned.flatMap { cue ->
                (cue.words.ifEmpty {
                    TimedWords.proportionalEstimate(cue.text, cue.startMs, cue.endMs).orEmpty()
                }).map { it.startMs }
            }
        }
        val taps = TranscriptWordTaps.of(rendered, startsMs)
        assertTrue("the word-tap chain builds taps over the full rendering", taps != null)
        val lastCue = cues.last()
        val tailWordOffset = rendered.lastIndexOf("parola11999parola0")
        assertTrue("the tail cue's first word renders", tailWordOffset >= 0)
        assertEquals("the tail word seeks to its own cue's start",
            lastCue.startMs, taps!!.startMsAt(tailWordOffset))
    }

    @Test
    fun `a cues sub-cap landing writes no cue parts even when the text spills`() = runBlocking {
        insertRow("t-mixed")
        val text = "T".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES + 10_000)
        store.withLanded("t-mixed", text, """[{"startMs":0,"endMs":9,"text":"c"}]""") { c, f, cu, cf ->
            logDao.updateRunTerminal("t-mixed", terminal(c, f, cu, cf)) > 0
        }
        val meta = logDao.getResultMetaByTaskId("t-mixed")!!
        assertTrue("the text spills", meta.resultInParts)
        assertFalse("the cues stay inline", logDao.getSegmentsMetaByTaskId("t-mixed")!!.segmentsInParts)
        assertEquals(1, partsDao.countByTaskId("t-mixed", TranscriptPartEntity.KIND_TEXT))
        assertEquals("no cue parts exist", 0, partsDao.countByTaskId("t-mixed", TranscriptPartEntity.KIND_CUES))
        assertEquals("""[{"startMs":0,"endMs":9,"text":"c"}]""", store.fullCuesOf("t-mixed"))
    }

    @Test
    fun `null cues stay null through the landing and the read`() = runBlocking {
        insertRow("t-nullcues")
        val text = "N".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES + 5_000)
        store.withLanded("t-nullcues", text, null) { c, f, cu, cf ->
            logDao.updateRunTerminal("t-nullcues", terminal(c, f, cu, cf)) > 0
        }
        assertEquals("null means no cues, not an empty payload", null, store.fullCuesOf("t-nullcues"))
        assertEquals(null, store.fullCuesFlow("id-t-nullcues").first())
    }

    @Test
    fun `a torn cues state degrades to the prefix, surfaced, never doubled`() = runBlocking {
        // Flag set, no cue parts: exactly the prefix.
        insertRow("t-torncues-1")
        val prefix = "C".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES)
        logDao.updateRunTerminal("t-torncues-1", terminal(prefix, segments = prefix, segmentsInParts = true))
        assertEquals(prefix, store.fullCuesOf("t-torncues-1"))
        // Flag set on a null column: null, surfaced, no crash.
        insertRow("t-torncues-2")
        logDao.updateRunTerminal("t-torncues-2", terminal("inline", segments = null, segmentsInParts = true))
        assertEquals(null, store.fullCuesOf("t-torncues-2"))
        // Orphan cue parts under a flag-0 row: invisible and lazily deleted.
        insertRow("t-torncues-3")
        logDao.updateRunTerminal("t-torncues-3", terminal("inline whole text", segments = "inline cues"))
        partsDao.insertAll(listOf(
            TranscriptPartEntity("t-torncues-3", TranscriptPartEntity.KIND_CUES, 0, "ghost cue slice")))
        assertEquals("inline cues", store.fullCuesOf("t-torncues-3"))
        assertEquals("the cue orphans are lazily deleted",
            0, partsDao.countByTaskId("t-torncues-3", TranscriptPartEntity.KIND_CUES))
    }

    @Test
    fun `a short middle cue part degrades to the prefix`() = runBlocking {
        insertRow("t-torncues-4")
        val prefix = "C".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES)
        logDao.updateRunTerminal("t-torncues-4", terminal(prefix, segments = prefix, segmentsInParts = true))
        partsDao.insertAll(listOf(
            TranscriptPartEntity("t-torncues-4", TranscriptPartEntity.KIND_CUES, 0, "x".repeat(TranscriptTextStore.PART_CHARS)),
            TranscriptPartEntity("t-torncues-4", TranscriptPartEntity.KIND_CUES, 1, "torn short"),
            TranscriptPartEntity("t-torncues-4", TranscriptPartEntity.KIND_CUES, 2, "y".repeat(10))))
        assertEquals(prefix, store.fullCuesOf("t-torncues-4"))
    }

    @Test
    fun `a disk-full at the cue parts insert lands both payloads inline, flags 0, no orphans`() = runBlocking {
        insertRow("t-fullcues")
        val failing = FailingPartsDao(partsDao)
        val storeWithFailure = TranscriptTextStore(db, logDao, failing)
        val text = "F".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES + 10_000)
        val cuesJson = "C".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES + 20_000)
        storeWithFailure.withLanded("t-fullcues", text, cuesJson) { c, f, cu, cf ->
            logDao.updateRunTerminal("t-fullcues", terminal(c, f, cu, cf)) > 0
        }
        assertTrue(failing.insertCalls > 0)
        val meta = logDao.getResultMetaByTaskId("t-fullcues")!!
        val cuesMeta = logDao.getSegmentsMetaByTaskId("t-fullcues")!!
        assertFalse("the text falls back inline", meta.resultInParts)
        assertFalse("the cues fall back inline", cuesMeta.segmentsInParts)
        assertEquals("the FULL text lands", text, meta.result)
        assertEquals("the FULL cues land", cuesJson, cuesMeta.segments)
        assertEquals("the rolled-back transaction leaves no orphan parts of either kind",
            0, partsDao.countByTaskId("t-fullcues"))
        assertEquals(text, store.fullTextOf("t-fullcues"))
        assertEquals(cuesJson, store.fullCuesOf("t-fullcues"))
    }

    @Test
    fun `the observed cues flow reassembles a cues-spilled row`() = runBlocking {
        insertRow("t-cuesflow")
        val text = "W".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES + 5_000)
        val cuesJson = "J".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES + 5_000)
        store.withLanded("t-cuesflow", text, cuesJson) { c, f, cu, cf ->
            logDao.updateRunTerminal("t-cuesflow", terminal(c, f, cu, cf)) > 0
        }
        assertEquals(text, store.fullTextFlow("id-t-cuesflow").first())
        assertEquals(cuesJson, store.fullCuesFlow("id-t-cuesflow").first())
    }

    @Test
    fun `a cues-spilled row still searches through the text tail and imports idempotently`() = runBlocking {
        insertRow("t-cuesimport")
        val text = TranscriptTextStore.SPILL_MAX_INLINE_BYTES.let { "S".repeat(it) } + " the tail hides kappa omega"
        val cuesJson = "J".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES) + " tail cue json"
        // The archive carries the ASSEMBLED payloads; the flags are not
        // archive data (the import re-derives them).
        val exported = BackupHistoryCodec.rowToJson(
            LogEntity(id = "id-t-cuesimport", timestamp = 1L, taskId = "t-cuesimport", type = "AUDIO",
                status = "SUCCESS", result = text, segments = cuesJson),
            text, cuesJson)
        assertEquals("the assembled cues ride the archive", cuesJson, exported.getString("segments"))
        assertFalse(exported.has("resultInParts"))
        assertFalse(exported.has("segmentsInParts"))
        store.importRows(listOf(BackupHistoryCodec.rowFromJson(exported)))
        val meta = logDao.getResultMetaByTaskId("t-cuesimport")!!
        val cuesMeta = logDao.getSegmentsMetaByTaskId("t-cuesimport")!!
        assertTrue(meta.resultInParts && cuesMeta.segmentsInParts)
        assertEquals("the tail phrase is found through the text-parts arm; the cues spill does not blind the search",
            listOf("id-t-cuesimport"), logDao.searchAll("hides kappa omega").first().map { it.id })
        assertEquals("the imported cues reassemble byte-for-byte", cuesJson, store.fullCuesOf("t-cuesimport"))
        // Idempotent on re-import: both payloads' parts replace, no drift.
        store.importRows(listOf(BackupHistoryCodec.rowFromJson(exported)))
        assertEquals(1, partsDao.countByTaskId("t-cuesimport", TranscriptPartEntity.KIND_TEXT))
        assertEquals(1, partsDao.countByTaskId("t-cuesimport", TranscriptPartEntity.KIND_CUES))
        assertEquals(cuesJson, store.fullCuesOf("t-cuesimport"))
        assertEquals(text, store.fullTextOf("t-cuesimport"))
    }

    /** The byte measure every cap assertion keys on. */
    private fun utf8Bytes(s: String): Int = s.toByteArray(Charsets.UTF_8).size

    // ---- increment 3: the interim landings ----

    @Test
    fun `a landPreview never splits a surrogate pair at the preview cut`() = runBlocking {
        // The prefix contract, see previewHead's KDoc.
        insertRow("t-prev-sur")
        val text = "a".repeat(TranscriptTextStore.PREVIEW_CHARS - 1) + "😀" + "b".repeat(50)
        store.landPreview("t-prev-sur", text)
        val meta = logDao.getResultMetaByTaskId("t-prev-sur")!!
        assertFalse(meta.resultInParts)
        assertEquals(TranscriptTextStore.PREVIEW_CHARS - 1, meta.result.length)
        assertFalse("no lone high surrogate at the cut", Character.isHighSurrogate(meta.result.last()))
        assertTrue("the verbatim head is still a prefix of the full text",
            text.startsWith(meta.result))
    }

    @Test
    fun `the first interim write promotes a QUEUED row to PROCESSING and never a terminal one`() = runBlocking {
        // TASK-1136: see promoteQueuedByTaskId's KDoc.
        insertRow("t-promote", status = "QUEUED")
        store.landPreview("t-promote", "work is happening")
        assertEquals("PROCESSING", logDao.findLatestStatusByTaskId("t-promote"))
        insertRow("t-terminal", status = "ERROR")
        store.landPreview("t-terminal", "late interim on a closed row")
        assertEquals("ERROR", logDao.findLatestStatusByTaskId("t-terminal"))
        insertRow("t-done", status = "SUCCESS")
        store.landPreview("t-done", "late interim on a completed row")
        assertEquals("SUCCESS", logDao.findLatestStatusByTaskId("t-done"))
    }

    @Test
    fun `the promotion is taskId-wide so a fresh QUEUED sibling is not left behind`() = runBlocking {
        // TASK-1136: see promoteQueuedByTaskId's KDoc.
        insertRow("t-dup", status = "ERROR")
        logDao.insert(LogEntity(
            id = "id-t-dup-fresh", timestamp = System.currentTimeMillis() + 1, taskId = "t-dup",
            type = "AUDIO", status = "QUEUED", result = ""))
        store.landPreview("t-dup", "work lands on the first-match row")
        assertEquals("the fresh QUEUED sibling was promoted",
            "PROCESSING", logDao.findLatestStatusByTaskId("t-dup"))
    }

    @Test
    fun `a landPreview trims an over-bound accumulated text to the head inline`() = runBlocking {
        // The throttled interim write used to rewrite the GROWING full text
        // every 5s; the preview landing bounds the row instead, and 30k
        // chars never cross the byte cap on any script, so it never spills.
        insertRow("t-prev")
        val text = "a".repeat(50_000)
        store.landPreview("t-prev", text)
        assertEquals(0, partsDao.countByTaskId("t-prev"))
        val meta = logDao.getResultMetaByTaskId("t-prev")!!
        assertFalse(meta.resultInParts)
        assertTrue("the write is a partial write", logDao.getByTaskId("t-prev")!!.isPartial)
        assertEquals(text.take(TranscriptTextStore.PREVIEW_CHARS), meta.result)
        assertEquals(text.take(TranscriptTextStore.PREVIEW_CHARS), store.fullTextOf("t-prev"))
    }

    @Test
    fun `a landFullInterim spills past the byte cap like the success landing`() = runBlocking {
        insertRow("t-fullint")
        val text = "P".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES + 25_000)
        store.landFullInterim("t-fullint", text)
        val meta = logDao.getResultMetaByTaskId("t-fullint")!!
        assertTrue(meta.resultInParts)
        assertTrue("the write is a partial write", logDao.getByTaskId("t-fullint")!!.isPartial)
        assertEquals("the row meta stays under the read window",
            TranscriptTextStore.SPILL_MAX_INLINE_BYTES, utf8Bytes(meta.result))
        assertEquals(1, partsDao.countByTaskId("t-fullint", TranscriptPartEntity.KIND_TEXT))
        assertEquals("byte-identical round trip", text, store.fullTextOf("t-fullint"))
    }

    @Test
    fun `the seed round-trips whole across the part split`() = runBlocking {
        // TASK-1133: the seed splits at the standard part size (each row
        // read stays far under the CursorWindow) and reassembles byte-identical.
        val text = buildString {
            repeat(3) { i -> append(("w$i-").repeat(TranscriptTextStore.PART_CHARS / 4 + 100)) }
        }
        assertTrue("fixture spans several parts", text.length > 2 * TranscriptTextStore.PART_CHARS)
        store.saveSeed(text)
        assertEquals(text, store.seedText())
        // Replace-in-place: a shorter seed leaves no stale tail.
        store.saveSeed("tiny")
        assertEquals("tiny", store.seedText())
        store.clearSeed()
        assertNull(store.seedText())
    }

    @Test
    fun `an empty seed save clears instead of storing`() = runBlocking {
        store.saveSeed("armed")
        store.saveSeed("")
        assertNull("an empty seed is no seed", store.seedText())
    }

    @Test
    fun `the seed is invisible to the search parts arms`() = runBlocking {
        // Kind-scoped by construction; pinned so a future arm-widening
        // fails here instead of leaking recovery text into History search.
        insertRow("t-searchseed", result = "nothing to see")
        store.saveSeed("the quick brownfox straddle bait")
        assertTrue(logDao.searchAll("brownfox").first().isEmpty())
        assertTrue(
            logDao.searchAnyRaw(logDao.searchAnySql(listOf("brownfox"))).isEmpty())
    }

    @Test
    fun `a landPreview over a spilled row clears the parts and flips flag 0`() = runBlocking {
        // A resumed stint's preview overwrites a spilled parked row: the
        // invariant "a stored row's parts are exactly what its last landing
        // spilled" holds on the interim arm too.
        insertRow("t-prevshrink")
        store.landFullInterim("t-prevshrink",
            "S".repeat(TranscriptTextStore.SPILL_MAX_INLINE_BYTES + 10_000))
        assertEquals(1, partsDao.countByTaskId("t-prevshrink"))
        store.landPreview("t-prevshrink", "short redo")
        assertEquals(0, partsDao.countByTaskId("t-prevshrink"))
        val meta = logDao.getResultMetaByTaskId("t-prevshrink")!!
        assertFalse(meta.resultInParts)
        assertEquals("short redo", store.fullTextOf("t-prevshrink"))
    }

}
